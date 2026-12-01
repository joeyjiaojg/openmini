package com.openmini.host;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 安装前静态扫描：只读包内文本资源，不做任何执行。
 *
 * 目标不是「杀毒」，而是把明显危险的能力（动态代码、上传到外部地址、抓取账号密码、
 * 申请摄像头/定位、代码混淆）摆到用户面前，让用户在安装前有机会拒绝。
 *
 * v2 起报告额外提供：
 *  - findings[].level  : 每条发现自带的等级（high/medium/low），不再用全局等级一刀切
 *  - caps.declared     : 包在 manifest 里声明的能力（如 CSP）
 *  - caps.detected     : 从代码里检测到的能力，按类别聚合
 *  - trust / trusted   : 来源信任分级（builtin/vault 可信，url/picker/lan 需谨慎）
 *
 * v3 修正「报告像一堆风险」的观感问题：
 *  - findings 按 code 全局聚合（带 count/files），不再按文件重复堆叠同一条
 *  - 正常行为（本地存储、外联网址、解压库的 fromCharCode）只进能力清单，不进风险列表/评分
 *  - 评分按聚合后的条目数计算，不再按命中次数放大
 *
 * 扫描结果随包一起保存，之后可随时回看。
 */
final class PkgScanner {

    private static final int MAX_SCAN_FILES = 400;
    private static final int MAX_TEXT_LEN = 512 * 1024;
    private static final int MAX_HITS_PER_FILE = 50;

    private static final class Rule {
        final Pattern re;
        final String zh, en, code, level, category;
        final boolean risk;   // false = 仅能力提示，不进 findings、不计分
        Rule(String regex, int flags, String zh, String en, String code,
             String level, String category) {
            this(regex, flags, zh, en, code, level, category, true);
        }
        Rule(String regex, int flags, String zh, String en, String code,
             String level, String category, boolean risk) {
            re = Pattern.compile(regex, flags);
            this.zh = zh; this.en = en; this.code = code;
            this.level = level; this.category = category;
            this.risk = risk;
        }
    }

    private static final int I = Pattern.CASE_INSENSITIVE;

    /** 命中即认为高危 */
    private static final Rule[] HIGH = {
            new Rule("\\beval\\s*\\(", I, "动态代码执行", "eval()", "dynamic_code", "high", "code"),
            new Rule("\\bnew\\s+Function\\s*\\(", I, "动态代码执行", "new Function()", "dynamic_code", "high", "code"),
            new Rule("\\bdocument\\.write\\s*\\(", I, "动态写入页面", "document.write()", "dynamic_html", "high", "code"),
            new Rule("\\batob\\s*\\(", I, "编码/解码数据（常见于隐藏载荷）", "atob()", "obfuscation", "high", "code"),
            new Rule("coinhive|cryptonight|webminer|miner\\.js", I, "疑似挖矿代码", "crypto mining", "mining", "high", "code"),
            new Rule("type\\s*=\\s*[\"']password[\"'][^>]*name\\s*=|name\\s*=\\s*[\"'](pass|pwd|password|token)[\"']", I,
                    "收集账号/密码输入", "password/token input", "credential", "high", "privacy"),
    };

    /** 中等风险：能力请求 / 外联 */
    private static final Rule[] MEDIUM = {
            new Rule("\\bfetch\\s*\\(", I, "网络请求 fetch()", "fetch()", "network", "medium", "network"),
            new Rule("\\bXMLHttpRequest\\b", I, "网络请求 XMLHttpRequest", "XMLHttpRequest", "network", "medium", "network"),
            new Rule("\\bWebSocket\\b", 0, "长连接 WebSocket", "WebSocket", "network", "medium", "network"),
            new Rule("\\bnavigator\\.sendBeacon\\s*\\(", I, "后台上报数据", "sendBeacon()", "network", "medium", "network"),
            new Rule("\\bgeolocation\\b", I, "请求地理位置", "geolocation", "privacy", "medium", "privacy"),
            new Rule("\\bgetUserMedia\\b|mediaDevices\\s*\\.", I, "请求摄像头/麦克风", "getUserMedia", "privacy", "medium", "privacy"),
            new Rule("\\bNotification\\s*\\.\\s*requestPermission", 0, "请求通知权限", "Notification", "privacy", "medium", "privacy"),
            new Rule("\\bclipboard\\b", I, "访问剪贴板", "clipboard", "privacy", "medium", "privacy"),
            new Rule("<iframe[^>]+src\\s*=\\s*[\"']https?:", I, "嵌入外部页面", "remote iframe", "network", "medium", "network"),
            new Rule("<form[^>]+action\\s*=\\s*[\"']https?:", I, "表单提交到外部地址", "remote form action", "exfil", "medium", "network")
    };

    /** 低风险：提示性信息；risk=false 的只进能力清单，不制造风险条目 */
    private static final Rule[] LOW = {
            new Rule("<script[^>]+src\\s*=\\s*[\"']https?:", I, "加载外部脚本", "remote script", "network", "low", "network"),
            new Rule("https?://[A-Za-z0-9._-]+", I, "包含外部网址", "external URL", "url", "low", "network", false),
            new Rule("window\\.open\\s*\\(|location\\.href\\s*=", 0, "跳转/打开新窗口", "navigation", "navigation", "low", "navigation"),
            new Rule("[A-Za-z0-9+/]{300,}={0,2}", 0, "超长编码字符串（可能隐藏代码）", "long encoded blob", "obfuscation", "low", "code"),
            // pako 等解压库普遍用 String.fromCharCode 拼字节，原本的 HIGH 规则误伤合法应用
            new Rule("\\bString\\.fromCharCode\\s*\\(", I, "字符编码（常见于解压/解码库）", "char code (often decoders)", "charcode", "low", "code", false),
            new Rule("localStorage\\s*\\.|sessionStorage\\s*\\.|indexedDB\\s*\\.", I,
                    "本地存储访问（存档用，属正常行为）", "local storage access", "storage", "low", "storage", false)
    };

    private static final Pattern URL_HOST = Pattern.compile("https?://([A-Za-z0-9._-]+)");

    /** 同一 code 的命中聚合为一条：count 为命中次数，files 去重 */
    private static final class Aggregate {
        final LinkedHashMap<String, JSONObject> items = new LinkedHashMap<String, JSONObject>();

        void add(Rule r, String file) {
            JSONObject o = items.get(r.code);
            if (o == null) {
                o = new JSONObject();
                try {
                    o.put("code", r.code);
                    o.put("zh", r.zh);
                    o.put("en", r.en);
                    o.put("level", r.level);
                    o.put("category", r.category);
                    o.put("risk", r.risk);
                    o.put("count", 0);
                    o.put("files", new JSONArray());
                } catch (Exception ignored) { }
                items.put(r.code, o);
            }
            try {
                o.put("count", o.optInt("count") + 1);
                JSONArray files = o.optJSONArray("files");
                boolean seen = false;
                for (int i = 0; i < files.length(); i++) {
                    if (file.equals(files.optString(i))) { seen = true; break; }
                }
                if (!seen) files.put(file);
            } catch (Exception ignored) { }
        }
    }

    /** 扫描结果；level = low / medium / high */
    static JSONObject scan(File src) { return scan(src, ""); }

    /** hint 用于来源信任分级：builtin/vault 可信；url/picker/lan 需谨慎 */
    static JSONObject scan(File src, String hint) {
        JSONObject out = new JSONObject();
        Aggregate agg = new Aggregate();
        Set<String> hosts = new HashSet<String>();
        int files = 0, bytes = 0;
        try {
            List<File> queue = new ArrayList<File>();
            queue.add(src);
            while (!queue.isEmpty() && files < MAX_SCAN_FILES) {
                File f = queue.remove(0);
                if (f == null || !f.exists()) continue;
                if (f.isDirectory()) {
                    File[] kids = f.listFiles();
                    if (kids != null) for (File k : kids) queue.add(k);
                    continue;
                }
                String name = f.getName().toLowerCase(Locale.US);
                boolean text = name.endsWith(".html") || name.endsWith(".htm") || name.endsWith(".js")
                        || name.endsWith(".css") || name.endsWith(".json") || name.endsWith(".svg")
                        || name.endsWith(".txt") || name.endsWith(".xml");
                if (!text || f.length() > MAX_TEXT_LEN) continue;
                String body = AppStore.readText(f);
                files++;
                bytes += body.length();
                String rel = relPath(src, f);
                match(body, rel, HIGH, agg);
                match(body, rel, MEDIUM, agg);
                match(body, rel, LOW, agg);
                Matcher hm = URL_HOST.matcher(body);
                while (hm.find()) {
                    String h = hm.group(1).toLowerCase(Locale.US);
                    if (!h.endsWith(".apps.local")) hosts.add(h);
                    if (hosts.size() > 60) break;
                }
            }
        } catch (Exception ignored) {
        }

        // findings 只收真正需要用户注意的项；所有命中（含正常行为）都进能力清单
        JSONArray findings = new JSONArray();
        JSONArray detected = new JSONArray();
        int high = 0, medium = 0, low = 0;
        try {
            for (JSONObject item : agg.items.values()) {
                JSONObject cap = new JSONObject();
                cap.put("category", item.optString("category"));
                cap.put("code", item.optString("code"));
                cap.put("zh", item.optString("zh"));
                cap.put("en", item.optString("en"));
                cap.put("level", item.optString("level"));
                cap.put("count", item.optInt("count"));
                detected.put(cap);

                if (!item.optBoolean("risk", true)) continue;
                findings.put(item);
                String lv = item.optString("level");
                if ("high".equals(lv)) high++;
                else if ("medium".equals(lv)) medium++;
                else low++;
            }
        } catch (Exception ignored) { }

        String level = high > 0 ? "high" : (medium > 0 ? "medium" : "low");
        // 按聚合条目计分，不按命中次数：fetch 命中 20 次仍是一条中等能力
        int score = Math.min(100, high * 25 + medium * 8 + low * 2);
        try {
            out.put("level", level);
            out.put("score", score);
            out.put("high", high);
            out.put("medium", medium);
            out.put("low", low);
            out.put("filesScanned", files);
            out.put("bytesScanned", bytes);
            out.put("findings", findings);
            JSONArray ha = new JSONArray();
            List<String> sorted = new ArrayList<String>(hosts);
            Collections.sort(sorted);
            for (String h : sorted) ha.put(h);
            out.put("hosts", ha);
            out.put("caps", buildCaps(src, detected));

            String trust = "external";
            boolean trusted = false;
            if (hint != null) {
                if (hint.startsWith("builtin")) { trust = "builtin"; trusted = true; }
                else if (hint.startsWith("vault")) { trust = "vault"; trusted = true; }
                else if (hint.startsWith("url:")) trust = "market";
                else if (hint.startsWith("picker")) trust = "external";
                else if (hint.startsWith("lan")) trust = "external";
            }
            out.put("trust", trust);
            out.put("trusted", trusted);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 把聚合好的检测能力 + manifest 声明合成能力清单 */
    private static JSONObject buildCaps(File src, JSONArray detected) {
        JSONObject caps = new JSONObject();
        JSONArray declared = new JSONArray();
        try {
            File mf = new File(src, "manifest.json");
            if (mf.isFile()) {
                JSONObject man = new JSONObject(AppStore.readText(mf));
                String csp = man.optString("csp", "");
                if (csp.length() > 0) {
                    JSONObject d = new JSONObject();
                    d.put("category", "network");
                    d.put("code", "manifest_csp");
                    d.put("zh", "包声明了内容安全策略（限制外部脚本/连接）");
                    d.put("en", "Declares a Content Security Policy");
                    d.put("level", "low");
                    d.put("count", 1);
                    d.put("detail", csp.length() > 120 ? csp.substring(0, 120) + "…" : csp);
                    declared.put(d);
                }
                String orient = man.optString("orientation", "");
                if (orient.length() > 0) {
                    JSONObject d = new JSONObject();
                    d.put("category", "display");
                    d.put("code", "manifest_orientation");
                    d.put("zh", "声明屏幕方向：" + orient);
                    d.put("en", "Declares orientation: " + orient);
                    d.put("level", "low");
                    d.put("count", 1);
                    declared.put(d);
                }
            }
        } catch (Exception ignored) { }

        try {
            caps.put("declared", declared);
            caps.put("detected", detected);
        } catch (Exception ignored) { }
        return caps;
    }

    private static String relPath(File root, File f) {
        try {
            String r = root.getCanonicalPath();
            String p = f.getCanonicalPath();
            if (p.startsWith(r)) return p.substring(r.length()).replace(File.separatorChar, '/').replaceFirst("^/", "");
        } catch (Exception ignored) { }
        return f.getName();
    }

    /** 每个规则在单个文件里最多计入 MAX_HITS_PER_FILE 次，防止异常膨胀 */
    private static void match(String body, String file, Rule[] rules, Aggregate agg) {
        for (int i = 0; i < rules.length; i++) {
            Matcher m = rules[i].re.matcher(body);
            int n = 0;
            while (m.find() && n < MAX_HITS_PER_FILE) {
                agg.add(rules[i], file);
                n++;
            }
        }
    }

    private PkgScanner() { }
}
