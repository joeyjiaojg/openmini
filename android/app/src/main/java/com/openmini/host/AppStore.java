package com.openmini.host;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 应用包仓库：包存在 files/apps/&lt;id&gt;/ 下，每个包必须带 manifest.json。
 * 升级安装只替换目录，不动 WebView 的 localStorage —— 存档自然保留。
 *
 * 所有来自包 manifest 的字段都当作不可信输入处理：
 *  - id / entry / icon 必须过白名单正则，且路径不得逃出包目录
 *  - name 去掉控制字符并截断
 *  - zip 条目数、解压总量都有上限
 *  - 记录每个包的 sha256 与安装来源，便于事后审计
 */
public class AppStore {

    private static final String TAG = "box";
    private static final long MAX_UNZIP = 40L * 1024 * 1024;
    private static final int MAX_ENTRIES = 2000;
    private static final int MAX_PATH = 200;
    static final String ID_RE = "[a-z0-9][a-z0-9_-]{0,39}";
    /** host 是启动器的虚拟域名，包不能占用 */
    private static final String RESERVED_ID = "host";
    private static final String PATH_RE = "[A-Za-z0-9._/-]{1,180}";

    final Context ctx;
    final File root;
    private final File stageRoot;

    public AppStore(Context c) {
        ctx = c;
        root = new File(c.getFilesDir(), "apps");
        if (!root.exists()) root.mkdirs();
        stageRoot = new File(c.getCacheDir(), "stage");
        if (!stageRoot.exists()) stageRoot.mkdirs();
        File[] stale = stageRoot.listFiles();
        if (stale != null) for (File f : stale) deleteRec(f); // 上次崩溃遗留的暂存包
    }

    public boolean validId(String id) {
        return id != null && id.matches(ID_RE) && !RESERVED_ID.equals(id);
    }

    public File dir(String id) {
        if (!validId(id)) throw new IllegalArgumentException("bad id");
        return new File(root, id);
    }

    /** 首次启动把打包进 APK 的 .zip 装到内部存储；只做一次，删掉不会自动复活 */
    public void seedBuiltins() {
        SharedPreferences sp = ctx.getSharedPreferences("box", Context.MODE_PRIVATE);
        if (sp.getBoolean("seeded", false)) return;
        try {
            String[] names = ctx.getAssets().list("apps");
            if (names != null) {
                for (String n : names) {
                    if (!n.endsWith(".zip")) continue;
                    InputStream in = ctx.getAssets().open("apps/" + n);
                    try {
                        Result r = install(in, "builtin");
                        Log.i(TAG, "seed " + n + " -> " + r.msg);
                    } catch (Exception e) {
                        Log.w(TAG, "seed " + n + " failed", e);
                    } finally {
                        closeQuietly(in);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "seed failed", e);
        }
        sp.edit().putBoolean("seeded", true).apply();
    }

    public static class Result {
        public boolean ok;
        public String msg;
        public JSONObject app;
        /** 扫描发现风险：包暂存在 stage，等用户确认/取消 */
        public boolean needConfirm;
        public JSONObject scan;
        /** 升级时的变更说明（版本/体积/文件增减） */
        public JSONObject changes;
        public String token;

        public String toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", ok);
                o.put("msg", msg == null ? "" : msg);
                if (app != null) o.put("app", app);
                if (changes != null) o.put("changes", changes);
                if (needConfirm) {
                    o.put("needConfirm", true);
                    o.put("token", token == null ? "" : token);
                    if (scan != null) o.put("scan", scan);
                }
                if (scan != null && !needConfirm) o.put("scan", scan);
            } catch (Exception ignored) {
            }
            return o.toString();
        }
    }

    /** 等待用户确认的安装：token -> stage 目录 + 元数据 */
    private final java.util.HashMap<String, JSONObject> pending = new java.util.HashMap<String, JSONObject>();

    private Result askConfirm(File stage, File src, JSONObject m, String sha, String hint,
                              JSONObject scan, JSONObject changes) {
        Result r = new Result();
        r.needConfirm = true;
        r.scan = scan;
        r.changes = changes;
        r.token = "p" + System.nanoTime() + (int) (Math.random() * 1000);
        JSONObject p = new JSONObject();
        try {
            p.put("stage", stage.getAbsolutePath());
            p.put("src", src.getAbsolutePath());
            p.put("manifest", m);
            p.put("sha", sha);
            p.put("hint", hint == null ? "" : hint);
            p.put("at", System.currentTimeMillis());
            if (changes != null) p.put("changes", changes);
        } catch (Exception ignored) { }
        synchronized (pending) { pending.put(r.token, p); }
        r.msg = "scan_risk";
        return r;
    }

    /** 用户确认后提交暂存的安装 */
    public Result confirmInstall(String token) {
        JSONObject p;
        synchronized (pending) { p = pending.remove(token); }
        if (p == null) return fail("安装已过期，请重新选择文件");
        File stage = new File(p.optString("stage", ""));
        try {
            JSONObject m = new JSONObject(p.optString("manifest", "{}"));
            String sha = p.optString("sha", "");
            String hint = p.optString("hint", "");
            File src = new File(p.optString("src", ""));
            if (!new File(src, "manifest.json").isFile()) return fail("暂存文件丢失，请重新安装");
            JSONObject scan = PkgScanner.scan(src, hint);
            JSONObject changes = p.has("changes") ? p.optJSONObject("changes") : null;
            return commitStage(stage, src, m, sha, hint, scan, changes);
        } catch (Exception e) {
            deleteRec(stage);
            return fail("安装失败: " + e.getClass().getSimpleName());
        }
    }

    public void cancelInstall(String token) {
        JSONObject p;
        synchronized (pending) { p = pending.remove(token); }
        if (p != null) deleteRec(new File(p.optString("stage", "")));
    }

    /** 丢弃超过 10 分钟的暂存包，避免缓存无限增长 */
    void expirePending() {
        long now = System.currentTimeMillis();
        synchronized (pending) {
            java.util.Iterator<java.util.Map.Entry<String, JSONObject>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                JSONObject p = it.next().getValue();
                if (now - p.optLong("at") > 10L * 60 * 1000) {
                    deleteRec(new File(p.optString("stage", "")));
                    it.remove();
                }
            }
        }
    }

    private static Result fail(String msg) {
        Result r = new Result();
        r.ok = false;
        r.msg = msg;
        return r;
    }

    /** 从 zip 流安装或升级一个包 */
    public Result install(InputStream in, String hint) { return install(in, hint, null); }

    /**
     * 从 zip 流安装或升级一个包。
     * expectedSha 非空时先校验整包 sha256（市场清单下发），不一致直接拒绝，避免下载被篡改。
     */
    public Result install(InputStream in, String hint, String expectedSha) {
        File stage = new File(stageRoot, "s" + System.nanoTime());
        try {
            deleteRec(stage);
            if (!stage.mkdirs()) return fail("无法创建临时目录");

            // 先按原始字节算整包 sha256，再解压。
            // 不能边解压边算：ZipInputStream 不保证读完整个 zip（中央目录等），
            // 对某些打包工具产出的包会得到与整包不同的摘要，误报 sha256 不匹配。
            File raw = new File(stageRoot, "raw" + System.nanoTime() + ".zip");
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            DigestInputStream dis = new DigestInputStream(in, md);
            FileOutputStream fos = new FileOutputStream(raw);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = dis.read(buf)) > 0) fos.write(buf, 0, n);
            } finally {
                closeQuietly(fos);
                closeQuietly(dis);
            }
            String sha = hex(md.digest());
            if (expectedSha != null && expectedSha.length() > 0
                    && !expectedSha.trim().equalsIgnoreCase(sha)) {
                deleteRec(stage);
                raw.delete();
                return fail("校验失败：下载内容与清单不一致（sha256 不匹配），已拒绝安装");
            }

            FileInputStream rawIn = new FileInputStream(raw);
            try {
                unzip(rawIn, stage);
            } finally {
                closeQuietly(rawIn);
                raw.delete();
            }

            File src = stage;
            if (!new File(src, "manifest.json").isFile()) {
                File[] kids = src.listFiles();
                if (kids != null && kids.length == 1 && kids[0].isDirectory()
                        && new File(kids[0], "manifest.json").isFile()) {
                    src = kids[0];
                } else {
                    return fail("包里没有 manifest.json");
                }
            }

            JSONObject m;
            try {
                m = new JSONObject(readText(new File(src, "manifest.json")));
            } catch (Exception e) {
                return fail("manifest.json 解析失败");
            }

            String id = m.optString("id", "").trim().toLowerCase(Locale.US);
            if (!validId(id)) {
                return fail("manifest 的 id 只能用 0-9、a-z、- 和 _（最长 40，host 保留）");
            }

            String name = cleanName(m.optString("name", ""), id);
            String entry = safeRelPath(m.optString("entry", "index.html"));
            if (entry == null) return fail("入口路径非法");
            if (!new File(src, entry).isFile()) return fail("入口文件不存在: " + entry);

            String icon = null;
            if (m.has("icon")) {
                String ic = safeRelPath(m.optString("icon", ""));
                if (ic != null && new File(src, ic).isFile()) icon = ic;
            }

            m.put("id", id);
            m.put("name", name);
            m.put("entry", entry);
            if (icon == null) m.remove("icon");
            else m.put("icon", icon);
            m.put("sha256", sha);
            m.put("source", hint == null ? "" : hint);

            JSONObject changes = buildChanges(id, m, dirSize(src));

            // 安装前静态扫描：不执行包内代码，只读文本资源。hint 参与信任分级。
            JSONObject scan = PkgScanner.scan(src, hint);
            String level = scan.optString("level", "low");
            boolean trusted = scan.optBoolean("trusted", false);
            boolean skipLow = ctx.getSharedPreferences("omprefs", Context.MODE_PRIVATE)
                    .getBoolean("skip_lowrisk_confirm", false);
            // 非可信来源一律先给用户看扫描报告：中高风险必弹；低风险默认也弹，
            // 除非用户在报告里勾了「低风险不再提示」。
            boolean needConfirm = !trusted && ("high".equals(level) || "medium".equals(level)
                    || ("low".equals(level) && !skipLow));
            if (needConfirm) {
                return askConfirm(stage, src, m, sha, hint, scan, changes);
            }
            return commitStage(stage, src, m, sha, hint, scan, changes);
        } catch (Exception e) {
            deleteRec(stage);
            String msg = e.getMessage();
            if (msg == null || msg.length() == 0) msg = e.getClass().getSimpleName();
            return fail("安装失败: " + msg);
        }
    }

    /** 升级时的变更说明：版本、体积、文件增减 */
    private JSONObject buildChanges(String id, JSONObject newM, long newBytes) {
        JSONObject c = new JSONObject();
        try {
            JSONObject oldM = get(id);
            boolean upgrade = oldM != null;
            c.put("upgrade", upgrade);
            c.put("fromVersion", upgrade ? oldM.optString("version", "") : "");
            c.put("toVersion", newM.optString("version", ""));
            long oldBytes = upgrade ? optLongSafe(oldM.opt("bytes"), dirSize(dir(id))) : 0;
            c.put("fromBytes", oldBytes);
            c.put("toBytes", newBytes);
            c.put("deltaBytes", newBytes - oldBytes);
        } catch (Exception ignored) { }
        return c;
    }

    private static long optLongSafe(Object o, long fallback) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) {
            try { return Long.parseLong((String) o); } catch (Exception ignored) { }
        }
        return fallback;
    }

    /**
     * 把已校验（且用户已确认风险）的暂存目录真正装进 apps/。
     * 升级时先把旧目录挪到回滚位；只有新目录完整落盘并通过校验后才删回滚位，
     * 中途任何一步失败都把旧版还原，避免「更新到一半应用没了」。
     */
    private Result commitStage(File stage, File src, JSONObject m, String sha, String hint,
                               JSONObject scan, JSONObject changes) throws Exception {
        String id = m.optString("id", "");
        String name = m.optString("name", id);
        File dest = dir(id);
        File old = new File(root, "." + id + ".old");
        deleteRec(old);
        boolean upgrade = dest.exists();
        boolean oldMoved = false;
        if (upgrade) {
            oldMoved = dest.renameTo(old);
            if (!oldMoved) {
                // 目录被占用无法整体改名时，退回复制方式保留一份回滚副本
                try {
                    copyDir(dest, old);
                    oldMoved = new File(old, "manifest.json").isFile();
                } catch (Exception ignored) { }
                if (!oldMoved) deleteRec(old);
            }
        }

        try {
            if (!src.renameTo(dest)) {
                copyDir(src, dest);
                deleteRec(src);
            }
            // 落盘自检：入口必须存在，否则视为失败并回滚
            String entry = m.optString("entry", "index.html");
            if (!new File(dest, entry).isFile()) throw new IOException("落盘校验失败：入口文件丢失");
        } catch (Exception e) {
            deleteRec(dest);
            if (oldMoved && old.exists()) {
                if (!old.renameTo(dest)) {
                    try { copyDir(old, dest); } catch (Exception ignored) { }
                }
            }
            deleteRec(old);
            deleteRec(stage);
            throw e;
        }

        deleteRec(old);
        deleteRec(stage);

        m.put("scan", scan);
        rememberMeta(id, sha, hint, dirSize(dest), scan, changes);
        cspCache.remove(id);

        Result r = new Result();
        r.ok = true;
        r.msg = (upgrade ? "已更新 " : "已安装 ") + name;
        r.app = m;
        r.scan = scan;
        r.changes = changes;
        return r;
    }

    /** manifest.csp 缓存：拦截器每个请求都会查，避免反复读盘解析 */
    private final HashMap<String, String> cspCache = new HashMap<String, String>();

    /**
     * 包可选声明自己的 CSP（manifest "csp" 字段）。装进来的代码再想引第三方
     * 脚本/外发数据会被这层头挡住。只放行安全字符，杜绝响应头注入；没有声明
     * 或内容非法时返回 null（不加头，兼容旧包）。
     */
    public String cspOf(String id) {
        String cached = cspCache.get(id);
        if (cached != null) return cached.length() == 0 ? null : cached;
        JSONObject m = get(id);
        String c = m == null ? "" : m.optString("csp", "");
        if (c.length() > 600 || !c.matches("[A-Za-z0-9 ;:'\"=/,._!*-]{0,600}")) c = "";
        cspCache.put(id, c);
        return c.length() == 0 ? null : c;
    }

    /** 包名只用于展示：去控制字符、限长 */
    private static String cleanName(String raw, String fallback) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 40; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        String s = sb.toString().trim();
        return s.length() == 0 ? fallback : s;
    }

    /** 相对路径白名单：不许绝对路径、不许 ..、不许反斜杠 */
    static String safeRelPath(String raw) {
        if (raw == null) return null;
        String p = raw.trim().replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        if (p.length() == 0 || p.length() > MAX_PATH) return null;
        if (!p.matches(PATH_RE)) return null;
        if (p.contains("..")) return null;
        for (String seg : p.split("/")) {
            if (seg.length() == 0 || seg.startsWith(".")) return null;
        }
        return p;
    }

    private void rememberMeta(String id, String sha, String source, long bytes, JSONObject scan) {
        rememberMeta(id, sha, source, bytes, scan, null);
    }

    private void rememberMeta(String id, String sha, String source, long bytes,
                              JSONObject scan, JSONObject changes) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("pkgmeta", Context.MODE_PRIVATE);
            JSONObject o = new JSONObject();
            o.put("sha256", sha);
            o.put("source", source == null ? "" : source);
            o.put("bytes", bytes);
            o.put("at", System.currentTimeMillis());
            if (scan != null) o.put("scan", scan);
            if (changes != null) o.put("changes", changes);
            sp.edit().putString(id, o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 列出每个已装应用的存储占用（供设置页统计） */
    public String storageJson() {
        JSONArray arr = new JSONArray();
        File[] kids = root.listFiles();
        if (kids != null) {
            for (File d : kids) {
                if (!d.isDirectory() || d.getName().startsWith(".") || !validId(d.getName())) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", d.getName());
                    o.put("bytes", dirSize(d));
                    o.put("files", countFiles(d));
                    arr.put(o);
                } catch (Exception ignored) { }
            }
        }
        JSONObject out = new JSONObject();
        try {
            out.put("apps", arr);
            out.put("appBytes", dirSize(root));
            // 音乐盒自动缓存目录（不动存档，只统计体积）
            File musicCache = new File(android.os.Environment.getExternalStorageDirectory(), "Music/OpenMini");
            out.put("musicCacheBytes", dirSize(musicCache));
        } catch (Exception ignored) { }
        return out.toString();
    }

    private static int countFiles(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return 1;
        int n = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) n += countFiles(k);
        return n;
    }

    /** 清理音乐盒缓存的 mp3（只删 audio 文件，保留其他存档/配置） */
    public int clearMusicCache() {
        File dir = new File(android.os.Environment.getExternalStorageDirectory(), "Music/OpenMini");
        final int[] n = {0};
        clearAudioOnly(dir, n);
        return n[0];
    }

    private static void clearAudioOnly(File f, int[] counter) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) clearAudioOnly(k, counter);
            // 空目录顺手删掉（不影响非空的存档目录）
            File[] rest = f.listFiles();
            if (rest != null && rest.length == 0) f.delete();
            return;
        }
        String nm = f.getName().toLowerCase(Locale.US);
        if (nm.endsWith(".mp3") || nm.endsWith(".m4a") || nm.endsWith(".flac") || nm.endsWith(".wav")
                || nm.endsWith(".part") || nm.endsWith(".download")) {
            if (f.delete()) counter[0]++;
        }
    }

    /** 供界面/审计用：某包的 sha256 与来源 */
    public JSONObject meta(String id) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("pkgmeta", Context.MODE_PRIVATE);
            String s = sp.getString(id, null);
            return s == null ? null : new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    public String listJson() {
        JSONArray arr = new JSONArray();
        File[] kids = root.listFiles();
        List<File> dirs = new ArrayList<File>();
        if (kids != null) {
            for (File f : kids) {
                if (f.isDirectory() && !f.getName().startsWith(".") && validId(f.getName())) dirs.add(f);
            }
        }
        Collections.sort(dirs, new Comparator<File>() {
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (File d : dirs) {
            try {
                JSONObject m = new JSONObject(readText(new File(d, "manifest.json")));
                m.put("id", d.getName());
                m.put("bytes", dirSize(d));
                m.put("name", cleanName(m.optString("name", ""), d.getName()));
                arr.put(m);
            } catch (Exception ignored) {
                // 缺 manifest 的目录直接跳过，不阻塞列表
            }
        }
        return arr.toString();
    }

    public JSONObject get(String id) {
        try {
            JSONObject m = new JSONObject(readText(new File(dir(id), "manifest.json")));
            m.put("id", id);
            m.put("name", cleanName(m.optString("name", ""), id));
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    public String entryOf(String id) {
        JSONObject m = get(id);
        String e = m == null ? null : safeRelPath(m.optString("entry", "index.html"));
        return e == null ? "index.html" : e;
    }

    public boolean remove(String id) {
        if (!validId(id)) return false;
        try {
            cspCache.remove(id);
            ctx.getSharedPreferences("pkgmeta", Context.MODE_PRIVATE).edit().remove(id).apply();
            return deleteRec(dir(id));
        } catch (Exception e) {
            return false;
        }
    }

    private void unzip(InputStream in, File dest) throws IOException {
        String rootPath = dest.getCanonicalPath() + File.separator;
        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(in));
        byte[] buf = new byte[16384];
        long total = 0;
        int count = 0;
        ZipEntry e;
        while ((e = zis.getNextEntry()) != null) {
            if (++count > MAX_ENTRIES) throw new IOException("包内文件过多");
            String nm = e.getName().replace('\\', '/');
            if (nm.length() == 0 || nm.startsWith("__MACOSX/") || nm.equals("__MACOSX")) continue;
            if (nm.length() > MAX_PATH || nm.indexOf('\0') >= 0) throw new IOException("包内路径非法: " + nm);
            File out = new File(dest, nm);
            String cp = out.getCanonicalPath();
            if (!cp.startsWith(rootPath)) throw new IOException("包内路径非法: " + nm);
            if (e.isDirectory()) {
                out.mkdirs();
                continue;
            }
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fo = new FileOutputStream(out);
            try {
                int n;
                while ((n = zis.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_UNZIP) throw new IOException("包解压后超过 40MB");
                    fo.write(buf, 0, n);
                }
            } finally {
                closeQuietly(fo);
            }
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            String h = Integer.toHexString(x & 0xff);
            if (h.length() == 1) sb.append('0');
            sb.append(h);
        }
        return sb.toString();
    }

    static String readText(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            closeQuietly(in);
        }
    }

    static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) sum += dirSize(k);
        return sum;
    }

    static void copyDir(File from, File to) throws IOException {
        if (from.isDirectory()) {
            if (!to.exists() && !to.mkdirs()) throw new IOException("无法创建 " + to);
            File[] kids = from.listFiles();
            if (kids != null) for (File k : kids) copyDir(k, new File(to, k.getName()));
        } else {
            File parent = to.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileInputStream in = new FileInputStream(from);
            try {
                FileOutputStream out = new FileOutputStream(to);
                try {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally {
                    closeQuietly(out);
                }
            } finally {
                closeQuietly(in);
            }
        }
    }

    /**
     * 把已装应用各自重新打成一个 zip，放进一个总备份包。
     * 返回备份文件路径；恢复时逐个把子 zip 喂给 install() 即可，
     * 这样扫描/确认/回滚/版本比较全部复用现有链路。
     */
    public File exportBackup() throws IOException {
        File out = new File(ctx.getCacheDir(), "backup.zip");
        File tmp = new File(ctx.getCacheDir(), "backup.tmp");
        if (tmp.exists()) tmp.delete();
        java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                new FileOutputStream(tmp));
        try {
            JSONArray list = new JSONArray();
            File[] kids = root.listFiles();
            if (kids != null) {
                for (File d : kids) {
                    if (!d.isDirectory() || d.getName().startsWith(".") || !validId(d.getName())) continue;
                    if (!new File(d, "manifest.json").isFile()) continue;
                    list.put(d.getName() + ".zip");
                    zos.putNextEntry(new java.util.zip.ZipEntry(d.getName() + ".zip"));
                    writeZipOfDir(d, zos);
                    zos.closeEntry();
                }
            }
            // index.json 仅作说明，恢复逻辑实际遍历 *.zip，不依赖它
            String idx;
            try {
                JSONObject o = new JSONObject();
                o.put("v", 1);
                o.put("apps", list);
                o.put("at", System.currentTimeMillis());
                idx = o.toString();
            } catch (Exception ignored) {
                idx = "{\"v\":1}";
            }
            zos.putNextEntry(new java.util.zip.ZipEntry("index.json"));
            zos.write(idx.getBytes("UTF-8"));
            zos.closeEntry();
        } finally {
            AppStore.closeQuietly(zos);
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) throw new IOException("备份文件写入失败");
        return out;
    }

    /** 把一个目录的文件（相对路径）写进已打开的 ZipOutputStream */
    private static void writeZipOfDir(File dir, java.util.zip.ZipOutputStream zos) throws IOException {
        java.util.Deque<File> stack = new java.util.ArrayDeque<File>();
        stack.push(dir);
        while (!stack.isEmpty()) {
            File f = stack.pop();
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) stack.push(k);
            } else if (f.isFile()) {
                String rel = relOf(dir, f);
                if (rel.length() == 0) continue;
                zos.putNextEntry(new java.util.zip.ZipEntry(rel));
                FileInputStream in = new FileInputStream(f);
                try {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                } finally {
                    AppStore.closeQuietly(in);
                }
                zos.closeEntry();
            }
        }
    }

    private static String relOf(File root, File f) {
        String r = root.getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.startsWith(r)) return p.substring(r.length()).replace(File.separatorChar, '/').replaceFirst("^/", "");
        return f.getName();
    }

    static boolean deleteRec(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        return f.delete();
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }
}
