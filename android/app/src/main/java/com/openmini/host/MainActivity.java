package com.openmini.host;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;

/**
 * 单 Activity 宿主：内置 WebView 只认 *.apps.local 这一组虚拟域名。
 * 启动器（host.apps.local）负责列表和装包，每个游戏跑在 <id>.apps.local，
 * 因为域名不同 = origin 不同，localStorage 天然隔离，存档互不干扰。
 *
 * 会话模型（v1.6.4 起）：
 *  - 启动器一个 WebView 常驻；每个打开的应用各有一个 WebView，切换 = 切可见性，
 *    不销毁页面 —— 音乐盒这类应用因此能在应用间、甚至整个 app 退到后台时继续放歌。
 *  - 应用最多同时开 4 个，超出时关掉最久没看的那个。
 *  - 关闭只能由用户显式触发：主页「已装应用」卡片上的 ✕（任务管理）。
 *
 * 安全模型：
 *  - 不给任何页面注入 JS 接口。JS→Java 走 prompt() 通道，且只接受来自
 *    https://host.apps.local 这个 origin 的调用 —— 装进来的应用页面即使
 *    主动调 prompt 也只会拿到 forbidden。
 *  - WebView 只在 *.apps.local 内部导航；外部链接交给系统浏览器（不带宿主能力）。
 *  - 启动器响应带 CSP，禁止内联脚本与 iframe，配合启动器渲染全部走
 *    createElement（无 innerHTML 拼接），挡住包 manifest 的注入。
 */
public class MainActivity extends Activity {

    static final String DOMAIN = ".apps.local";
    static final String HOST = "host";
    static final String ID_RE = "[a-z0-9][a-z0-9_-]{0,39}";
    /** 同时打开的应用 WebView 上限：超出时关最久未看的 */
    private static final int MAX_OPEN_APPS = 4;
    /** 应用向宿主索取赋能配置的虚拟路径（同源，只能取到自己那份） */
    static final String PART_VAULT = "__om__/vault.json";
    /** 应用侧的同源代理：给没有 CORS 头的公开接口兜底（只放行私有配置里的域名） */
    static final String PART_PROXY = "__om__/proxy";
    private static final String PROMPT_PREFIX = "__om__";
    /** 桌面快捷方式带这个 extra 进来，值为应用 id，宿主直接 openApp */
    static final String EXTRA_SHORTCUT_APP = "om_shortcut_app";
    private static final int REQ_PICK = 1001;
    private static final int REQ_INSTALL_UNKNOWN = 1002;
    /** 应用里的 <input type="file"> / capture=environment 走这个请求码 */
    /** 诊断日志环形缓冲（只留内存，不上传）：崩溃/桥失败/WebView 错误 */
    private final java.util.ArrayDeque<String> diagLog = new java.util.ArrayDeque<String>();
    private static final int DIAG_MAX = 200;

    private synchronized void logDiag(String s) {
        if (diagLog.size() >= DIAG_MAX) diagLog.pollFirst();
        diagLog.addLast(new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + s);
    }

    private synchronized String diagnosticsJson() {
        JSONObject o = new JSONObject();
        try {
            StringBuilder sb = new StringBuilder();
            for (String s : diagLog) sb.append(s).append('\n');
            o.put("ok", true);
            o.put("text", sb.toString());
            o.put("version", localVersion());
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("apps", store.listJson());
        } catch (Exception ignored) { }
        return o.toString();
    }

    private static final int REQ_FILE_CHOOSER = 1003;
    /** 从备份 zip 批量恢复 */
    private static final int REQ_RESTORE = 1004;
    /** WebView file chooser 的回调：一次只处理一个，来自哪个 WebView 由回调本身绑定 */
    private android.webkit.ValueCallback<Uri[]> filePathCallback = null;
    private Uri pendingCaptureUri = null;

    /* 宿主自升级：检查 openmini 仓库 latest Release，从 APK 资产名解析版本。
     * tag（v1.5.0）是发布流水号，与 APK 版本（1.2.1）不同，不能拿来比较。 */
    private static final String SELF_UPDATE_API =
            "https://gh-proxy.org/https://api.github.com/repos/joeyjiaojg/openmini/releases/latest";
    static final String UPDATE_APK = "openmini-update.apk";
    private static final Pattern APK_VER = Pattern.compile("OpenMini-v(\\d+(?:\\.\\d+)*)\\.apk", Pattern.CASE_INSENSITIVE);

    /* 默认应用市场：小盒子启动后从这里拉最新 Release 的 zip 资产。
     * 走 gh-proxy 前缀，国内可直连；API 拿到的 browser_download_url 会再套一层前缀。 */
    private static final String MARKET_API =
            "https://gh-proxy.org/https://api.github.com/repos/joeyjiaojg/openmini-market/releases/latest";
    /* 市场应用补充元数据（名称/描述/分类/图标），拉取失败时降级为文件名解析，不影响安装。 */
    private static final String MARKET_CATALOG_API =
            "https://gh-proxy.org/https://raw.githubusercontent.com/joeyjiaojg/openmini-market/main/catalog.json";
    private static final String GH_PROXY = "https://gh-proxy.org/";

    private static final String CSP_LAUNCHER =
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' https: data:; connect-src 'self'; frame-src 'none'; "
            + "object-src 'none'; base-uri 'none'; form-action 'none'";

    private String langOverride = null; // 可选：启动参数 omlang=zh|en 强制界面语言
    private WebView webView;          // 启动器（host.apps.local），常驻不重载
    private FrameLayout root;
    private TextView homeFab;         // 应用内的「主页」悬浮钮（最小化，不退出应用）
    private final ArrayMap<String, WebView> appViews = new ArrayMap<String, WebView>();
    private final ArrayMap<String, Long> lastShown = new ArrayMap<String, Long>();
    private AppStore store;
    private Vault vault;
    private MiniServer server;
    private String currentAppId = null;   // 当前正在显示的应用（null = 启动器）
    /* 运行时外联日志：记录每个应用实际访问过的外部域名（按 appId 存 SharedPreferences）。
     * 与安装前的静态扫描互补：静态看「包里写了什么」，这里看「运行时真连了谁」。 */
    private java.util.concurrent.ConcurrentHashMap<String, java.util.LinkedHashSet<String>> netLog =
            new java.util.concurrent.ConcurrentHashMap<String, java.util.LinkedHashSet<String>>();
    /* 扫描宝分享：分片接收 PDF/JPEG，落 cacheDir/share/ 后经 ShareProvider 只读授权 */
    private ByteArrayOutputStream shareFileBuf = null;
    private String shareFileName = null;
    private String shareFileMime = null;
    private int shareFileIndex = 0;

    private long lastBackAt = 0;
    private volatile boolean overlayOpen = false;

    /* 车载/耳机媒体键（蓝牙 AVRCP 的上一曲/下一曲/播放暂停）：
     * 系统把按键发给「当前活跃的 MediaSession」，WebView 里的 <audio> 自己收不到。
     * 宿主注册一个会话替音乐应用接管按键，再翻译成 JS 调用打到那个应用的 WebView。 */
    private MediaSession mediaSession;
    private String mediaOwnerId = null;   // 当前占用媒体会话的应用 id（音乐盒上报）
    private long mediaKeyAt = 0;          // 车机容易重复发键，做 250ms 去抖
    private static final String MEDIA_APP = "music";
    /** 允许用 shareFile 桥的应用：扫描宝（导出 PDF/JPEG 到微信） */
    private static final String SCAN_APP = "scan";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        logDiag("启动 OpenMini " + localVersion() + " SDK" + Build.VERSION.SDK_INT);
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                logDiag("崩溃: " + t.getName() + " " + e);
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // 用户显式选过的语言优先；否则跟随系统。启动参数 omlang 可再覆盖（自动化测试用）。
        SharedPreferences langSp = getSharedPreferences("omlang", MODE_PRIVATE);
        String savedLang = langSp.getString("lang", "");
        if ("zh".equals(savedLang) || "en".equals(savedLang)) {
            langOverride = savedLang;
            applyNativeLang(savedLang);
        } else {
            I18n.init(getResources().getConfiguration().locale);
        }
        store = new AppStore(this);
        store.seedBuiltins();
        vault = new Vault(this, store);
        vault.restore();   // 记住登录的话，后台静默恢复会话
        server = new MiniServer(store, 8089);
        server.setListener(new MiniServer.Listener() {
            public void onInstalled(String json) {
                // 局域网上传也要走同一套扫描确认；其余结果只刷新界面
                try {
                    JSONObject o = new JSONObject(json);
                    if (o.optBoolean("needConfirm", false)) {
                        js("window.BoxUI&&BoxUI.onScan(" + json + ")");
                        return;
                    }
                } catch (Exception ignored) { }
                js("window.BoxUI&&BoxUI.onPickRefresh&&BoxUI.onPickRefresh()");
            }
        });

        webView = new WebView(this);
        configureWebView(webView);
        // WebView 远程调试口：端到端自动化测试用（CDP），发布版也开着——
        // 需要 adb/USB 权限才能连上，风险面与 adb 本身一致
        WebView.setWebContentsDebuggingEnabled(true);
        initMediaSession();

        // 多 WebView 会话：启动器 + N 个应用 WebView 叠在同一个 FrameLayout 里，
        // 切换 = 切可见性，页面都不销毁（音乐盒后台放歌就靠这个）
        root = new FrameLayout(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        homeFab = new TextView(this);
        homeFab.setText("⌂");
        homeFab.setTextSize(16);
        homeFab.setTextColor(0xFFFFFFFF);
        homeFab.setGravity(Gravity.CENTER);
        homeFab.setContentDescription("回到小盒子主页（应用保持运行）");
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xB3221C14);
        homeFab.setBackground(bg);
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(dp(38), dp(38),
                Gravity.TOP | Gravity.END);
        fabLp.topMargin = dp(44);
        fabLp.rightMargin = dp(10);
        root.addView(homeFab, fabLp);
        homeFab.setVisibility(View.GONE);
        homeFab.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                goHome();
            }
        });

        // targetSdk 35+ 强制 edge-to-edge：显式声明内容不延伸到状态栏/导航栏下，
        // 保持既有布局（顶部 FAB 的 44dp margin）在 Android 15/16 上不变。
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().getDecorView().setFitsSystemWindows(true);
        }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setContentView(root);

        // 启动器页面只在这里加载一次，之后 goHome 只是切回它的可见性
        // 界面语言：默认跟随系统（zh* 中文，其余英文）。可用启动参数 omlang=zh|en 覆盖，
        // 便于在中文系统上预览英文版。
        String launcherUrl = url(HOST, "/index.html");
        String langArg = getIntent() == null ? null : getIntent().getStringExtra("omlang");
        if ("en".equalsIgnoreCase(langArg) || "zh".equalsIgnoreCase(langArg)) {
            langOverride = langArg.toLowerCase(Locale.US);
            launcherUrl += "?omlang=" + langOverride;
        }
        webView.loadUrl(launcherUrl);

        // 转屏会重建 Activity（manifest 未声明 configChanges）：
        // 把所有开着的应用 WebView 重建出来，正在看的那个直接显示
        String saved = b == null ? null : b.getString("omAppId");
        String openList = b == null ? null : b.getString("omOpenApps");
        boolean restoredActive = false;
        if (openList != null) {
            try {
                JSONArray arr = new JSONArray(openList);
                for (int i = 0; i < arr.length(); i++) {
                    String id = arr.optString(i);
                    if (id != null && !HOST.equals(id) && id.matches(ID_RE)
                            && store.get(id) != null && appViews.get(id) == null) {
                        newAppWebView(id);
                        if (id.equals(saved)) restoredActive = true;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (restoredActive) {
            currentAppId = saved;
            applyOrientation(store.get(saved));
            showAppView(saved);
        } else {
            currentAppId = null;
            applyOrientation(null);
        }

        handleViewIntent(getIntent());
        handleShortcutIntent(getIntent());
    }

    /** 桌面快捷方式点击进来：extra 带应用 id，直接打开对应应用 */
    private void handleShortcutIntent(Intent intent) {
        if (intent == null) return;
        String id = intent.getStringExtra(EXTRA_SHORTCUT_APP);
        if (id == null || !id.matches(ID_RE) || HOST.equals(id)) return;
        JSONObject m = store.get(id);
        if (m == null) return;
        intent.removeExtra(EXTRA_SHORTCUT_APP); // 防止旋转/重启重复触发
        if (!inLauncher()) goHome();
        openApp(id);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void configureWebView(WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setMediaPlaybackRequiresUserGesture(false);
        // 页面全部走虚拟域名，不需要任何本地文件访问能力
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setSavePassword(false);
        s.setSaveFormData(false);
        s.setGeolocationEnabled(false);
        s.setSupportZoom(false);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                s.setSafeBrowsingEnabled(true);
            } catch (Throwable ignored) {
            }
        }
        w.setBackgroundColor(0xFF14110E);
        w.setWebViewClient(new Client());
        w.setWebChromeClient(new Chrome());
        // 不注册 addJavascriptInterface：桥走 prompt 通道，按 origin 鉴权
        w.setDownloadListener(null);
    }

    private WebView newAppWebView(String id) {
        WebView w = new WebView(this);
        configureWebView(w);
        root.addView(w, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        w.setVisibility(View.INVISIBLE);
        w.loadUrl(url(id, "/" + store.entryOf(id)));
        appViews.put(id, w);
        lastShown.put(id, System.currentTimeMillis());
        return w;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (currentAppId != null) outState.putString("omAppId", currentAppId);
        if (appViews.size() > 0) {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < appViews.size(); i++) arr.put(appViews.keyAt(i));
            outState.putString("omOpenApps", arr.toString());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleViewIntent(intent);
        handleShortcutIntent(intent);
    }

    // ---------- 虚拟域名 ----------

    static String url(String sub, String path) {
        return "https://" + sub + DOMAIN + path;
    }

    private void goHome() {
        currentAppId = null;
        applyOrientation(null); // 回启动器一律恢复竖屏
        showAppView(null);
    }

    /** 切可见性：target=null 表示启动器。应用 WebView 隐藏但不销毁 —— 音乐继续放 */
    private void showAppView(String id) {
        WebView target = id == null ? null : appViews.get(id);
        webView.setVisibility(target == null ? View.VISIBLE : View.INVISIBLE);
        for (int i = 0; i < appViews.size(); i++) {
            WebView v = appViews.valueAt(i);
            boolean active = v == target;
            v.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
            if (active) v.onResume();
        }
        homeFab.setVisibility(target == null ? View.GONE : View.VISIBLE);
    }

    /** 运行中应用列表（给启动器做任务管理用） */
    private String runningJson() {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < appViews.size(); i++) {
            String id = appViews.keyAt(i);
            JSONObject o = new JSONObject();
            JSONObject m = store.get(id);
            try {
                o.put("id", id);
                o.put("name", m == null ? id : m.optString("name", id));
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr.toString();
    }

    private void notifyRunning() {
        js("window.BoxUI&&BoxUI.onRunning&&BoxUI.onRunning(" + runningJson() + ")");
    }

    /** 用户显式关闭一个应用（任务管理 ✕）。关掉正在看的那个 → 回主页 */
    private void closeApp(String id) {
        WebView w = id == null ? null : appViews.get(id);
        if (w == null) return;
        appViews.remove(id);
        lastShown.remove(id);
        root.removeView(w);
        try {
            w.loadUrl("about:blank");
        } catch (Exception ignored) {
        }
        w.onPause();
        w.destroy();
        // 这个 WebView 若正等着文件选择结果，先回 null，避免回调持有已销毁的 view
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
            pendingCaptureUri = null;
        }
        if (id.equals(currentAppId)) {
            currentAppId = null;
            goHome();
        }
        notifyRunning();
    }

    private void closeOldestExcept(String keepId) {
        String victim = null;
        long oldest = Long.MAX_VALUE;
        for (int i = 0; i < appViews.size(); i++) {
            String k = appViews.keyAt(i);
            if (k.equals(keepId)) continue;
            long t = lastShown.containsKey(k) ? lastShown.get(k) : 0L;
            if (t < oldest) {
                oldest = t;
                victim = k;
            }
        }
        if (victim != null) closeApp(victim);
    }

    /** 按包 manifest 的 orientation 字段转屏：landscape/sensor 可选，默认竖屏。
     *  landscape 用「强制横屏」而不是 SENSOR_LANDSCAPE：真机开「自动旋转锁定」时
     *  传感器方向会被系统忽略，导致麻将这类横屏包打开还是竖屏。 */
    private void applyOrientation(JSONObject manifest) {
        String o = manifest == null ? "" : manifest.optString("orientation", "");
        try {
            if ("landscape".equalsIgnoreCase(o)) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            } else if ("sensor".equalsIgnoreCase(o)) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
            } else {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            }
        } catch (Exception ignored) {
        }
    }

    private void openApp(String id) {
        if (id == null || !id.matches(ID_RE) || HOST.equals(id)) {
            toast("应用不存在");
            return;
        }
        JSONObject m = store.get(id);
        if (m == null) {
            toast("应用不存在");
            return;
        }
        /* 已开着 = 直接切回去（切换不退出）；没开 = 新建会话，超限先关最久没看的 */
        if (appViews.get(id) == null && appViews.size() >= MAX_OPEN_APPS) {
            closeOldestExcept(id);
        }
        if (appViews.get(id) == null) newAppWebView(id);
        lastShown.put(id, System.currentTimeMillis());
        currentAppId = id;
        applyOrientation(m);
        showAppView(id);
        notifyRunning();
    }

    /** 导出已装应用备份：打成 zip 交给系统分享（保存/发给别人都行） */
    private String doBackup() {
        final JSONObject o = new JSONObject();
        new Thread(new Runnable() {
            public void run() {
                File f = null;
                try {
                    f = store.exportBackup();
                    // 备份文件在 cacheDir，用 ApkProvider 的白名单路径暴露给系统分享
                    final Uri bu = Uri.parse("content://" + ApkProvider.AUTHORITY + "/backup.zip");
                    runOnUiThread(new Runnable() {
                        public void run() {
                            Intent i = new Intent(Intent.ACTION_SEND);
                            i.setType("application/zip");
                            i.putExtra(Intent.EXTRA_STREAM, bu);
                            i.putExtra(Intent.EXTRA_SUBJECT, "小盒子应用备份");
                            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            try {
                                startActivity(Intent.createChooser(i, "保存应用备份"));
                                toast("备份已生成，选「保存到文件」留存");
                            } catch (Exception e) {
                                toast("没有可用的分享目标");
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        public void run() { toast("备份失败：" + e.getMessage()); }
                    });
                }
            }
        }).start();
        try { o.put("ok", true); o.put("msg", "正在生成备份"); } catch (Exception ignored) { }
        return o.toString();
    }

    /** 从备份 zip 逐个恢复应用（复用 install 的扫描/确认/回滚链路） */
    private void restoreBackup(final Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                final int[] ok = {0}, fail = {0};
                try {
                    InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) throw new IOException("读不到备份文件");
                    java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(in);
                    try {
                        java.util.zip.ZipEntry e;
                        byte[] buf = new byte[32768];
                        while ((e = zis.getNextEntry()) != null) {
                            String name = e.getName();
                            if (e.isDirectory() || !name.toLowerCase(Locale.US).endsWith(".zip")) continue;
                            if (name.contains("..") || name.contains("/")) continue;
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            int n;
                            while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
                            byte[] zip = bos.toByteArray();
                            AppStore.Result r = store.install(new ByteArrayInputStream(zip), "backup");
                            if (r.ok) ok[0]++; else fail[0]++;
                        }
                    } finally {
                        AppStore.closeQuietly(zis);
                    }
                } catch (Exception e) {
                    fail[0]++;
                }
                runOnUiThread(new Runnable() {
                    public void run() {
                        toast("恢复完成：成功 " + ok[0] + " 个，失败 " + fail[0] + " 个");
                        js("window.BoxUI&&BoxUI.onApps&&BoxUI.onApps()");
                    }
                });
            }
        }).start();
    }

    /** 给已装应用创建桌面快捷方式：API 26+ 用 ShortcutManager 固定快捷方式，
     *  低版本退回 INSTALL_SHORTCUT 广播。点击时用 extra 带应用 id 直接打开。 */
    private String createShortcut(String id) {
        JSONObject o = new JSONObject();
        try {
            if (id == null || !id.matches(ID_RE) || HOST.equals(id)) throw new IOException("应用不存在");
            JSONObject m = store.get(id);
            if (m == null) throw new IOException("应用不存在");
            String name = m.optString("name", id);

            Intent launch = new Intent(this, MainActivity.class);
            launch.setAction(Intent.ACTION_MAIN);
            launch.addCategory(Intent.CATEGORY_LAUNCHER);
            launch.putExtra(EXTRA_SHORTCUT_APP, id);
            launch.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);

            // 图标：优先用应用自己的 icon.png，取不到就用宿主图标
            Bitmap bm = null;
            String ic = m.optString("icon", "");
            if (ic != null && ic.length() > 0) {
                try {
                    File f = new File(store.dir(id), ic);
                    if (f.isFile()) bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                } catch (Exception ignored) {
                }
            }
            final Bitmap iconBm = bm;

            if (Build.VERSION.SDK_INT >= 26) {
                ShortcutManager sm = (ShortcutManager) getSystemService(Context.SHORTCUT_SERVICE);
                if (sm == null || !sm.isRequestPinShortcutSupported()) {
                    throw new IOException("当前桌面不支持固定快捷方式");
                }
                ShortcutInfo.Builder b = new ShortcutInfo.Builder(this, "om_" + id)
                        .setShortLabel(name)
                        .setLongLabel(name)
                        .setIntent(launch);
                if (iconBm != null) b.setIcon(Icon.createWithBitmap(iconBm));
                else b.setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher));
                boolean ok = sm.requestPinShortcut(b.build(), null);
                o.put("ok", ok);
                o.put("msg", ok ? "请在桌面确认添加「" + name + "」" : "创建失败");
            } else {
                // Android 7.x 及以下：传统桌面快捷方式广播
                Intent add = new Intent("com.android.launcher.action.INSTALL_SHORTCUT");
                add.putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch);
                add.putExtra(Intent.EXTRA_SHORTCUT_NAME, name);
                if (iconBm != null) add.putExtra(Intent.EXTRA_SHORTCUT_ICON, iconBm);
                else add.putExtra(Intent.EXTRA_SHORTCUT_ICON_RESOURCE,
                        Intent.ShortcutIconResource.fromContext(this, R.mipmap.ic_launcher));
                sendBroadcast(add);
                o.put("ok", true);
                o.put("msg", "已发送创建请求，稍后看桌面");
            }
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("msg", e.getMessage() == null ? "创建失败" : e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return o.toString();
    }

    private boolean inLauncher() {
        return currentAppId == null;
    }

    /** 调用方 URL 是否就是启动器页面（不是某个应用、也不是某个 iframe） */
    private static boolean isLauncherUrl(String u) {
        if (u == null) return false;
        Uri p = Uri.parse(u);
        String scheme = p.getScheme();
        String host = p.getHost();
        return scheme != null && "https".equalsIgnoreCase(scheme)
                && host != null && (HOST + DOMAIN).equalsIgnoreCase(host);
    }

    /** 已安装应用的页面 origin（https://<id>.apps.local/...），用于媒体状态上报鉴权 */
    private boolean isAppUrl(String u) {
        String sub = appSub(u);
        return sub != null && store.get(sub) != null;
    }

    private static String appSub(String u) {
        if (u == null) return null;
        Uri p = Uri.parse(u);
        String scheme = p.getScheme();
        String host = p.getHost();
        if (scheme == null || !"https".equalsIgnoreCase(scheme) || host == null
                || !host.toLowerCase(Locale.US).endsWith(DOMAIN)) return null;
        String sub = host.substring(0, host.length() - DOMAIN.length());
        return sub.matches(ID_RE) && !HOST.equals(sub) ? sub : null;
    }

    // ---------- 网络与导航 ----------

    private class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
            String id = appIdOfView(v);
            Uri u = req.getUrl();
            if (id != null && isBlocked(id, u)) {
                logOutbound(v, u); // 仍记录，方便用户看到被拦了什么
                return blockedResponse();
            }
            logOutbound(v, u);
            return intercept(u);
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, android.webkit.WebResourceError err) {
            try {
                if (req.isForMainFrame() && err != null) {
                    logDiag("页面加载失败 " + req.getUrl() + " " + err.getErrorCode() + " " + err.getDescription());
                }
            } catch (Exception ignored) { }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
            return handleNavigation(req.getUrl(), req.isForMainFrame());
        }

        @Override
        @SuppressWarnings("deprecation")
        public boolean shouldOverrideUrlLoading(WebView v, String u) {
            return handleNavigation(Uri.parse(u), true);
        }
    }

    /**
     * 只有 *.apps.local 且包真实存在的页面可以在 WebView 里加载。
     * 其它 http/https 链接交给系统浏览器；javascript:、intent:、file: 一律拒绝。
     */
    private boolean handleNavigation(Uri u, boolean mainFrame) {
        if (u == null) return true;
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);

        if ("about".equals(scheme)) return false;

        if (("https".equals(scheme) || "http".equals(scheme)) && host.endsWith(DOMAIN)) {
            if (!"https".equals(scheme)) return true;
            String sub = host.substring(0, host.length() - DOMAIN.length());
            if (HOST.equals(sub)) return false;
            if (!sub.matches(ID_RE)) return true;
            return store.get(sub) == null; // 应用不存在 → 拦掉
        }

        if (mainFrame && ("http".equals(scheme) || "https".equals(scheme))) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, u);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                toast("已在浏览器打开外部链接");
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    /** 记录应用运行时访问的非本地域名（含代理路径的真实目标），限每应用 80 条 */
    private void logOutbound(WebView v, Uri u) {
        try {
            if (u == null || v == null) return;
            String url = u.toString();
            String host = u.getHost();
            String id = appIdOfView(v);
            if (id == null) return;
            String target = null;
            // __om__/proxy?u=... 同源代理：把真实目标记下来
            String path = u.getPath() == null ? "" : u.getPath();
            if (host != null && host.endsWith(DOMAIN) && path.endsWith(PART_PROXY)) {
                target = u.getQueryParameter("u");
            } else if (host != null && host.endsWith(DOMAIN)) {
                return; // 其余同源请求不算外联
            } else {
                target = host;
            }
            if (target != null && target.startsWith("http")) {
                try { target = new URL(target).getHost(); } catch (Exception ignored) { }
            }
            if (target == null || target.length() == 0) return;
            java.util.LinkedHashSet<String> set = netLog.get(id);
            if (set == null) {
                set = new java.util.LinkedHashSet<String>();
                netLog.put(id, set);
            }
            if (set.size() < 80) set.add(target.toLowerCase(Locale.US));
        } catch (Exception ignored) { }
    }

    /** 外联策略：SharedPreferences netpolicy 里每个 app 一条 "mode|host1,host2"。
     *  mode: allow（默认，全放行）/ whitelist（只放行名单内）/ block（全断网）。
     *  同源 *.apps.local 永远放行，策略只作用于真实外联域名。 */
    private String netPolicyMode(String id) {
        String raw = getSharedPreferences("netpolicy", MODE_PRIVATE).getString("np_" + id, "allow|");
        int i = raw.indexOf('|');
        return i < 0 ? "allow" : raw.substring(0, i);
    }

    private java.util.Set<String> netPolicyHosts(String id) {
        java.util.Set<String> out = new java.util.HashSet<String>();
        String raw = getSharedPreferences("netpolicy", MODE_PRIVATE).getString("np_" + id, "allow|");
        int i = raw.indexOf('|');
        if (i < 0) return out;
        String[] hs = raw.substring(i + 1).split(",");
        for (String h : hs) {
            h = h.trim().toLowerCase(Locale.US);
            if (h.length() > 0) out.add(h);
        }
        return out;
    }

    private boolean isBlocked(String id, Uri u) {
        if (u == null) return false;
        String host = u.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.US);
        if (host.endsWith(DOMAIN)) return false; // 同源与代理请求不拦
        String mode = netPolicyMode(id);
        if ("block".equals(mode)) return true;
        if ("whitelist".equals(mode)) {
            java.util.Set<String> allow = netPolicyHosts(id);
            for (String h : allow) {
                if (host.equals(h) || host.endsWith("." + h)) return false;
            }
            return true;
        }
        return false;
    }

    private WebResourceResponse blockedResponse() {
        return new WebResourceResponse("text/plain", "UTF-8",
                new ByteArrayInputStream("blocked by OpenMini network policy".getBytes()));
    }

    /** 找出某个 WebView 属于哪个应用 */
    private String appIdOfView(WebView v) {
        if (v == webView) return null;
        for (int i = 0; i < appViews.size(); i++) {
            if (appViews.valueAt(i) == v) return appViews.keyAt(i);
        }
        return null;
    }

    private WebResourceResponse intercept(Uri u) {
        String host = u.getHost();
        if (host == null || !host.endsWith(DOMAIN)) return null;
        String sub = host.substring(0, host.length() - DOMAIN.length());
        String path = u.getPath();
        if (path == null || path.length() == 0 || "/".equals(path)) path = "/index.html";
        if (path.indexOf('\0') >= 0 || path.contains("..") || path.contains("//")) return notFound();

        String rel = path.startsWith("/") ? path.substring(1) : path;

        /* i18n 运行时：保留路径，给启动器和所有应用注入同一份翻译层。
           默认英文，中文系统显示原文。 */
        if ("__om_i18n__.js".equals(rel)) {
            try {
                ByteArrayOutputStream ib = new ByteArrayOutputStream();
                if (langOverride != null) {
                    ib.write(("window.__omLang=" + JSONObject.quote(langOverride) + ";\n").getBytes("UTF-8"));
                }
                InputStream src = getAssets().open("host/om-i18n.js");
                byte[] buf = new byte[8192];
                int n;
                while ((n = src.read(buf)) > 0) ib.write(buf, 0, n);
                src.close();
                InputStream iin = new ByteArrayInputStream(ib.toByteArray());
                WebResourceResponse iv = new WebResourceResponse("text/javascript", "UTF-8", iin);
                HashMap<String, String> ih = new HashMap<String, String>();
                ih.put("Cache-Control", "no-store");
                iv.setResponseHeaders(ih);
                return iv;
            } catch (Exception e) {
                return notFound();
            }
        }

        /* 微信小游戏兼容层：宿主提供一份 wx.* + CommonJS 加载器，注入到所有应用页面。
           应用包无需自带兼容代码；路径保留，避免与包内资源重名。 */
        if ("__om_wx_compat__.js".equals(rel)) {
            try {
                InputStream src = getAssets().open("host/wx-compat.js");
                ByteArrayOutputStream cb = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = src.read(buf)) > 0) cb.write(buf, 0, n);
                src.close();
                WebResourceResponse cr = new WebResourceResponse("text/javascript", "UTF-8",
                        new ByteArrayInputStream(cb.toByteArray()));
                HashMap<String, String> ch = new HashMap<String, String>();
                ch.put("Cache-Control", "no-store");
                cr.setResponseHeaders(ch);
                return cr;
            } catch (Exception e) {
                return notFound();
            }
        }

        /* 私有市场赋能配置：只下发给清单里配置过、且宿主已解锁的那个应用自己。
           没解锁 / 没配过 → 403 内容，应用自然降级为纯本地模式。 */
        if (PART_VAULT.equals(rel)) {
            JSONObject o = new JSONObject();
            String cfg = HOST.equals(sub) ? null : vault.cfgFor(sub);
            try {
                if (cfg != null) {
                    o.put("ok", true);
                    o.put("app", sub);
                    o.put("cfg", new JSONObject(cfg));
                } else {
                    o.put("ok", false);
                    o.put("msg", vault.unlocked() ? "no-config" : "locked");
                }
            } catch (Exception ignored) {
            }
            byte[] body;
            try {
                body = o.toString().getBytes("UTF-8");
            } catch (Exception e) {
                body = new byte[0];
            }
            WebResourceResponse vr = new WebResourceResponse("application/json", "UTF-8",
                    new ByteArrayInputStream(body));
            HashMap<String, String> vh = new HashMap<String, String>();
            vh.put("Cache-Control", "no-store");
            vh.put("X-Content-Type-Options", "nosniff");
            vr.setResponseHeaders(vh);
            return vr;
        }
        /* 同源代理：只有解锁后、且目标域名写在该应用私有配置的 proxyHosts 里才放行。
           默认 GET https；带 m=POST&b=<表单体> 时转发为受限 POST（体积 ≤16KB），
           供歌曲宝这类「换播放链接必须 POST」的接口使用。
           不跟随跳转、响应限 2MB —— 它不是通用爬虫通道。 */
        if (PART_PROXY.equals(rel)) {
            byte[] body;
            int code = 200;
            String reason = "OK";
            try {
                String cfg = HOST.equals(sub) ? null : vault.cfgFor(sub);
                if (cfg == null) throw new IOException(vault.unlocked() ? "no-config" : "locked");
                String target = u.getQueryParameter("u");
                if (target == null || !target.toLowerCase(Locale.US).startsWith("https://")) {
                    throw new IOException("只允许 https");
                }
                String th = Uri.parse(target).getHost();
                JSONArray allow = new JSONObject(cfg).optJSONArray("proxyHosts");
                boolean okHost = false;
                if (th != null && allow != null) {
                    for (int i = 0; i < allow.length(); i++) {
                        if (th.equalsIgnoreCase(allow.optString(i))) {
                            okHost = true;
                            break;
                        }
                    }
                }
                if (!okHost) throw new IOException("域名未授权");
                if ("POST".equals(u.getQueryParameter("m"))) {
                    String b = u.getQueryParameter("b");
                    byte[] payload = b == null ? new byte[0] : b.getBytes("UTF-8");
                    if (payload.length > 16 * 1024) throw new IOException("请求体过大");
                    body = proxyPost(target, payload);
                } else {
                    body = proxyGet(target);
                }
            } catch (Exception e) {
                code = 403;
                reason = "Denied";
                try {
                    body = new JSONObject().put("ok", false)
                            .put("msg", e.getMessage() == null ? "拒绝" : e.getMessage())
                            .toString().getBytes("UTF-8");
                } catch (Exception x) {
                    body = new byte[0];
                }
            }
            WebResourceResponse vr = new WebResourceResponse("application/json", "UTF-8", code, reason,
                    new HashMap<String, String>(), new ByteArrayInputStream(body));
            HashMap<String, String> ph = new HashMap<String, String>();
            ph.put("Cache-Control", "no-store");
            ph.put("X-Content-Type-Options", "nosniff");
            vr.setResponseHeaders(ph);
            return vr;
        }

        // 不让包读取隐藏文件（如 .git）
        for (String seg : rel.split("/")) {
            if (seg.startsWith(".")) return notFound();
        }

        WebResourceResponse r;
        HashMap<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff");

        try {
            if (HOST.equals(sub)) {
                InputStream in = getAssets().open("host/" + rel);
                String mime = mimeOf(rel);
                r = new WebResourceResponse(mime, charsetOf(mime),
                        "text/html".equals(mime) ? injectI18n(in) : in);
                headers.put("Content-Security-Policy", CSP_LAUNCHER);
                headers.put("Referrer-Policy", "no-referrer");
            } else {
                if (!sub.matches(ID_RE) || HOST.equals(sub)) return notFound();
                File base = store.dir(sub);
                File f = new File(base, rel);
                String baseCanon = base.getCanonicalPath() + File.separator;
                if (!f.getCanonicalPath().startsWith(baseCanon) || !f.isFile()) return notFound();
                String mime = mimeOf(rel);
                InputStream in = new FileInputStream(f);
                r = new WebResourceResponse(mime, charsetOf(mime),
                        "text/html".equals(mime) ? injectI18n(in) : in);
                // 包可选声明自己的 CSP（manifest.csp），给装进来的代码再上一道枷锁
                String csp = store.cspOf(sub);
                if (csp != null && "text/html".equals(mime)) {
                    headers.put("Content-Security-Policy", csp);
                }
                headers.put("Referrer-Policy", "no-referrer");
            }
        } catch (Exception e) {
            return notFound();
        }

        r.setResponseHeaders(headers);
        return r;
    }

    /** 代理取数：GET、https、禁跳转、2MB 上限、伪装成普通浏览器（部分接口认 UA） */
    private static byte[] proxyGet(String urlStr) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(18000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/120.0.0.0 Mobile Safari/537.36");
            c.setRequestProperty("Accept", "application/json,text/plain,*/*");
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 2 * 1024 * 1024) throw new IOException("内容过大");
                out.write(buf, 0, n);
            }
            in.close();
            return out.toByteArray();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 受限 POST：仅当目标域名在 proxyHosts 白名单且请求体 ≤16KB 时由上面调用 */
    private static byte[] proxyPost(String urlStr, byte[] payload) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(18000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/120.0.0.0 Mobile Safari/537.36");
            c.setRequestProperty("Accept", "application/json,text/plain,*/*");
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
            OutputStream os = c.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 2 * 1024 * 1024) throw new IOException("内容过大");
                out.write(buf, 0, n);
            }
            in.close();
            return out.toByteArray();
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new HashMap<String, String>(),
                new ByteArrayInputStream("404".getBytes()));
    }

    /** 把 i18n 脚本注入 HTML 的 </head> 前；非 HTML 或注入失败时原样返回。
     *  用保留路径，避免和包内资源重名。 */
    private InputStream injectI18n(InputStream in) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            String html = bo.toString("UTF-8");
            if (html.indexOf("__om_i18n__.js") >= 0) {
                return new ByteArrayInputStream(html.getBytes("UTF-8"));
            }
            // 宿主级微信小游戏兼容层先于应用代码加载；wx-compat.js 惰性初始化，
            // 普通 H5 应用不调用 wx.* 就完全没有副作用。
            String tag = "<script src=\"/__om_wx_compat__.js\"></script>"
                    + "<script src=\"/__om_i18n__.js\"></script>";
            Matcher m = Pattern.compile("</head\\s*>", Pattern.CASE_INSENSITIVE).matcher(html);
            if (m.find()) {
                html = html.substring(0, m.start()) + tag + html.substring(m.start());
            } else {
                m = Pattern.compile("<html[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
                if (m.find()) {
                    int at = m.end();
                    html = html.substring(0, at) + tag + html.substring(at);
                } else {
                    html = tag + html;
                }
            }
            return new ByteArrayInputStream(html.getBytes("UTF-8"));
        } catch (Exception e) {
            try { in.close(); } catch (Exception ignored) { }
            return new ByteArrayInputStream(new byte[0]);
        }
    }

    private static String mimeOf(String p) {
        String s = p.toLowerCase(Locale.US);
        if (s.endsWith(".html") || s.endsWith(".htm")) return "text/html";
        if (s.endsWith(".css")) return "text/css";
        if (s.endsWith(".js") || s.endsWith(".mjs")) return "application/javascript";
        if (s.endsWith(".json") || s.endsWith(".webmanifest")) return "application/json";
        if (s.endsWith(".png")) return "image/png";
        if (s.endsWith(".jpg") || s.endsWith(".jpeg")) return "image/jpeg";
        if (s.endsWith(".webp")) return "image/webp";
        if (s.endsWith(".gif")) return "image/gif";
        if (s.endsWith(".svg")) return "image/svg+xml";
        if (s.endsWith(".ico")) return "image/x-icon";
        if (s.endsWith(".mp3")) return "audio/mpeg";
        if (s.endsWith(".ogg") || s.endsWith(".oga")) return "audio/ogg";
        if (s.endsWith(".wav")) return "audio/wav";
        if (s.endsWith(".m4a")) return "audio/mp4";
        if (s.endsWith(".mp4")) return "video/mp4";
        if (s.endsWith(".ttf")) return "font/ttf";
        if (s.endsWith(".woff")) return "font/woff";
        if (s.endsWith(".woff2")) return "font/woff2";
        if (s.endsWith(".wasm")) return "application/wasm";
        if (s.endsWith(".txt") || s.endsWith(".md")) return "text/plain";
        return "application/octet-stream";
    }

    private static String charsetOf(String mime) {
        if (mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript")
                || mime.contains("svg")) return "UTF-8";
        return null;
    }

    // ---------- 车载/耳机媒体键（MediaSession） ----------

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "openmini.music");
            mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            // 锁屏/通知栏点封面能回到宿主（不指定具体应用，交给启动器）
            Intent open = new Intent(this, MainActivity.class);
            int piFlag = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) piFlag |= PendingIntent.FLAG_IMMUTABLE;
            mediaSession.setSessionActivity(PendingIntent.getActivity(this, 0, open, piFlag));
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { mediaKey("play"); }
                @Override public void onPause() { mediaKey("pause"); }
                @Override public void onSkipToNext() { mediaKey("next"); }
                @Override public void onSkipToPrevious() { mediaKey("prev"); }
                @Override public void onStop() { mediaKey("stop"); }
                @Override public boolean onMediaButtonEvent(Intent intent) {
                    return handleMediaButton(intent) || super.onMediaButtonEvent(intent);
                }
            });
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_STOP | PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_STOPPED, 0, 1.0f).build());
            mediaSession.setActive(true);
        } catch (Exception e) {
            mediaSession = null;
        }
    }

    /** KEYCODE_MEDIA_* → 语义动作。返回 null 表示不是媒体键 */
    private static String mediaAction(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_NEXT: return "next";
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return "prev";
            case KeyEvent.KEYCODE_MEDIA_PLAY: return "play";
            case KeyEvent.KEYCODE_MEDIA_PAUSE: return "pause";
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK: return "toggle";
            case KeyEvent.KEYCODE_MEDIA_STOP: return "stop";
            default: return null;
        }
    }

    /** 从 MediaSession 回调 / 系统广播里取按键码 */
    private boolean handleMediaButton(Intent intent) {
        if (intent == null) return false;
        KeyEvent key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (key == null || key.getAction() != KeyEvent.ACTION_DOWN) return false;
        String a = mediaAction(key.getKeyCode());
        if (a == null) return false;
        mediaKey(a);
        return true;
    }

    /** 把媒体键翻译成 JS 调用打到音乐盒 WebView（没开音乐盒就忽略） */
    private void mediaKey(final String action) {
        long now = System.currentTimeMillis();
        if (now - mediaKeyAt < 250) return;   // 车机常连发两次
        mediaKeyAt = now;
        runOnUiThread(new Runnable() {
            public void run() {
                String id = mediaOwnerId != null ? mediaOwnerId : MEDIA_APP;
                WebView w = appViews.get(id);
                if (w == null) return;
                String code = "(function(){var m=window.__musicbox;if(!m||!m.mediaKey)return;"
                        + "m.mediaKey(" + JSONObject.quote(action) + ");})()";
                try {
                    w.evaluateJavascript(code, null);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 音乐盒上报播放状态：{playing,title,artist,position,duration} → 车机屏幕/进度条 */
    private void mediaState(JSONObject a) {
        if (mediaSession == null || a == null) return;
        try {
            boolean playing = a.optBoolean("playing", false);
            String title = a.optString("title", "");
            String artist = a.optString("artist", "");
            long pos = a.optLong("position", 0);
            long dur = a.optLong("duration", 0);
            MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, "小盒子音乐盒")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
            mediaSession.setMetadata(meta.build());
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_STOP | PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            pos, playing ? 1.0f : 0.0f).build());
        } catch (Exception ignored) {
        }
    }

    /** Activity 兜底：某些车机（尤其老款）把媒体键当普通按键发到前台 Activity。
     *  MediaSession 已处理时会返回 true 拦掉，走不到这里，不会重复切歌。 */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            String a = mediaAction(event.getKeyCode());
            if (a != null && appViews.get(mediaOwnerId != null ? mediaOwnerId : MEDIA_APP) != null) {
                mediaKey(a);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ---------- 与页面沟通 ----------

    private void js(final String code) {
        runOnUiThread(new Runnable() {
            public void run() {
                if (webView != null) {
                    try {
                        webView.evaluateJavascript(code, null);
                    } catch (Exception ignored) {
                    }
                }
            }
        });
    }

    private void result(AppStore.Result r) {
        android.util.Log.i("box", "install result ok=" + r.ok + " msg=" + r.msg);
        String json = r.toJson();
        if (r.needConfirm) js("window.BoxUI&&BoxUI.onScan(" + json + ")");
        else js("window.BoxUI&&BoxUI.onResult(" + json + ")");
    }

    /** 已装应用的扫描报告（从 pkgmeta 读，含 sha/来源/时间） */
    private String scanReportJson(String id) {
        JSONObject out = new JSONObject();
        try {
            if (id == null || !id.matches(ID_RE)) return "{\"ok\":false}";
            JSONObject meta = store.meta(id);
            if (meta == null) return "{\"ok\":false}";
            out.put("ok", true);
            out.put("id", id);
            out.put("sha256", meta.optString("sha256", ""));
            out.put("source", meta.optString("source", ""));
            out.put("at", meta.optLong("at", 0));
            JSONObject scan = meta.optJSONObject("scan");
            out.put("scan", scan == null ? new JSONObject() : scan);
            JSONObject changes = meta.optJSONObject("changes");
            if (changes != null) out.put("changes", changes);
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
        return out.toString();
    }

    /** 运行时外联日志：某个应用访问过的外部域名 */
    private String netLogJson(String id) {
        JSONObject out = new JSONObject();
        try {
            java.util.LinkedHashSet<String> set = id == null ? null : netLog.get(id);
            JSONArray arr = new JSONArray();
            if (set != null) {
                synchronized (set) {
                    for (String h : set) arr.put(h);
                }
            }
            out.put("ok", true);
            out.put("hosts", arr);
        } catch (Exception e) {
            return "{\"ok\":false,\"hosts\":[]}";
        }
        return out.toString();
    }

    /** 存储占用统计 */
    private String storageJson() { return store.storageJson(); }

    /** 清理音乐缓存（只删音频文件） */
    private String clearCacheJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("removed", store.clearMusicCache());
        } catch (Exception e) {
            try { o.put("ok", false); } catch (Exception ignored) { }
        }
        return o.toString();
    }

    private void progress(int pct) {
        js("window.BoxUI&&BoxUI.onProgress(" + pct + ")");
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            public void run() {
                try {
                    android.widget.Toast.makeText(MainActivity.this, I18n.tr(msg), android.widget.Toast.LENGTH_SHORT).show();
                } catch (Exception ignored) {
                }
            }
        });
    }

    /**
     * JS 桥。没有 addJavascriptInterface，改由 prompt() 触发；onJsPrompt 的 url 参数是
     * 发起调用的 frame 地址，因此可以做到「只有启动器能调用宿主能力」。
     */
    private class Chrome extends WebChromeClient {
        @Override
        public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                  JsPromptResult res) {
            if (message == null || !message.startsWith(PROMPT_PREFIX)) {
                // 应用页面想弹输入框？直接取消，避免它伪装成宿主向用户索要信息
                res.cancel();
                return true;
            }
            JSONObject req;
            try {
                req = new JSONObject(message.substring(PROMPT_PREFIX.length()));
            } catch (Exception e) {
                res.confirm("{\"ok\":false,\"msg\":\"bad request\"}");
                return true;
            }
            /* 应用页面（音乐盒）唯一可调用的桥：上报播放状态给车机 MediaSession。
             * 只收状态、不返回任何宿主能力，来源必须是已安装应用的 *.apps.local。 */
            if (!isLauncherUrl(url)) {
                String m = req.optString("m", "");
                if ("mediaState".equals(m) && isAppUrl(url)) {
                    mediaOwnerId = appSub(url);
                    mediaState(req.optJSONObject("a"));
                    res.confirm("{\"ok\":true}");
                } else if ("shareFile".equals(m) && isAppUrl(url)) {
                    /* 扫描宝导出 PDF/JPEG 到微信：只放行已安装应用页面，
                     * shareFileBridge 内再用 appId 限定只有 scan 能调。 */
                    res.confirm(shareFileBridge(appSub(url), req.optJSONObject("a")).toString());
                } else {
                    res.confirm("{\"ok\":false,\"msg\":\"forbidden\"}");
                }
                return true;
            }
            String out;
            try {
                out = dispatch(req.optString("m", ""), req.opt("a"));
            } catch (Exception e) {
                logDiag("桥调用失败 " + req.optString("m", "") + ": " + e);
                out = "{\"ok\":false,\"msg\":\"bad request\"}";
            }
            res.confirm(out == null ? "" : out);
            return true;
        }

        /** 应用页面的 <input type="file">：支持相册多选与 capture=environment 拍照。
         *  启动器不走这里——它的 zip 选择走桥里的 pick，避免伪装页面借 chooser 装包。 */
        @Override
        public boolean onShowFileChooser(WebView view, android.webkit.ValueCallback<Uri[]> cb,
                                         FileChooserParams params) {
            if (!isAppUrl(view.getUrl())) {
                if (cb != null) cb.onReceiveValue(null);
                return false;
            }
            if (filePathCallback != null) filePathCallback.onReceiveValue(null);
            filePathCallback = cb;
            pendingCaptureUri = null;
            try {
                boolean capture = params.isCaptureEnabled();
                if (capture) {
                    /* 拍照输出必须走 MediaStore：相机 app 会 query DISPLAY_NAME/SIZE 并
                       打开输出流写入，自定义 provider（query 返回 null + cacheDir）
                       在多家相机上写入失败，拍完回来 WebView 读不到文件。
                       Android 10+ 用 RELATIVE_PATH 落到 Pictures/OpenMiniScan。 */
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME,
                            "OMSCAN_" + System.currentTimeMillis() + ".jpg");
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cv.put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/OpenMiniScan");
                    }
                    pendingCaptureUri = getContentResolver()
                            .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (pendingCaptureUri == null) throw new IOException("无法创建拍照文件");
                    Intent take = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    take.putExtra(MediaStore.EXTRA_OUTPUT, pendingCaptureUri);
                    take.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    // 不包 createChooser：部分相机在 CHOOSER 包装下拿不到 URI 写权限
                    startActivityForResult(take, REQ_FILE_CHOOSER);
                } else {
                    /* 相册：直接进系统图库，不弹 SAF 文件管理器。
                       ACTION_PICK 支持长按多选，绝大多数图库返回 ClipData，
                       onActivityResult 已兼容单选/多选。 */
                    boolean multi = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
                    Intent pick = new Intent(Intent.ACTION_PICK,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                    pick.setType("image/*");
                    pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multi);
                    pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    try {
                        startActivityForResult(pick, REQ_FILE_CHOOSER);
                    } catch (android.content.ActivityNotFoundException noGallery) {
                        /* 极少数设备没有图库 app：退回 SAF，保证按钮不会没反应 */
                        Intent doc = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        doc.addCategory(Intent.CATEGORY_OPENABLE);
                        doc.setType("image/*");
                        doc.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multi);
                        doc.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        startActivityForResult(doc, REQ_FILE_CHOOSER);
                    }
                }
                return true;
            } catch (Exception e) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = null;
                pendingCaptureUri = null;
                toast("无法打开文件选择");
                return false;
            }
        }

        @Override
        public boolean onJsAlert(WebView view, String url, String message, JsResult res) {
            res.cancel();
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message, JsResult res) {
            res.cancel();
            return true;
        }
    }

    /** 在 UI 线程执行，只做轻量工作；耗时操作一律开线程 */
    /** 扫描宝分享桥：分片收 PDF/JPEG，公共目录留一份，再经 ShareProvider 授权后分享。
     *  只有已安装的 scan 应用页面能调；应用页面调用由 Chrome.onJsPrompt 单独放行。 */
    private JSONObject shareFileBridge(String appId, JSONObject a) {
        JSONObject out = new JSONObject();
        try {
            if (!SCAN_APP.equals(appId) || a == null) throw new IOException("forbidden");
            String op = a.optString("op", "");
            if ("cancel".equals(op)) {
                resetShare();
                return out.put("ok", true);
            }
            if ("begin".equals(op)) {
                String name = a.optString("name", "");
                String mime = a.optString("mime", "application/pdf");
                long size = a.optLong("size", 0);
                if (!name.matches("[A-Za-z0-9_-]{1,60}\\.(pdf|jpg|jpeg|png)")) throw new IOException("bad name");
                if (!"application/pdf".equals(mime) && !"image/jpeg".equals(mime)
                        && !"image/png".equals(mime)) throw new IOException("bad mime");
                if (size < 128 || size > 20 * 1024 * 1024) throw new IOException("文件大小异常");
                shareFileBuf = new ByteArrayOutputStream();
                shareFileName = name;
                shareFileMime = mime;
                shareFileIndex = 0;
                return out.put("ok", true).put("chunk", 0);
            }
            if (!"chunk".equals(op) && !"finish".equals(op)) throw new IOException("bad op");
            int i = a.optInt("i", -1), n = a.optInt("n", -1);
            if (i < 0 || n < 1 || i >= n) throw new IOException("bad chunk");
            if (shareFileBuf == null || shareFileName == null || i != shareFileIndex) {
                throw new IOException("chunk order");
            }
            byte[] part = Base64.decode(a.optString("data", ""), Base64.DEFAULT);
            if (shareFileBuf.size() + part.length > 20 * 1024 * 1024) throw new IOException("文件过大");
            shareFileBuf.write(part);
            shareFileIndex++;
            if (i < n - 1) return out.put("ok", true).put("chunk", i);

            byte[] bytes = shareFileBuf.toByteArray();
            if (bytes.length < 128 || bytes.length > 20 * 1024 * 1024) throw new IOException("文件大小异常");

            File shareDir = new File(getCacheDir(), "share");
            if (!shareDir.exists() && !shareDir.mkdirs()) throw new IOException("无法创建分享缓存目录");
            File cached = new File(shareDir, shareFileName);
            FileOutputStream cos = new FileOutputStream(cached);
            cos.write(bytes);
            cos.flush();
            cos.close();

            String saved = writeScanFile(shareFileName, bytes);
            launchShare(shareFileName, shareFileMime, a.optString("target", "wechat"));
            resetShare();
            return out.put("ok", true).put("saved", saved).put("shared", true);
        } catch (Exception e) {
            resetShare();
            logDiag("分享失败: " + e);
            try {
                return out.put("ok", false).put("msg", e.getMessage() == null ? "拒绝" : e.getMessage());
            } catch (Exception ignored) {
                return out;
            }
        }
    }

    private void resetShare() {
        shareFileBuf = null;
        shareFileName = null;
        shareFileMime = null;
        shareFileIndex = 0;
    }

    /** 在公共 Download/OpenMini/Scan/ 留一份，文件管理器可见；10+ 用 MediaStore。 */
    private String writeScanFile(String name, byte[] bytes) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            String rel = Environment.DIRECTORY_DOWNLOADS + "/OpenMini/Scan/";
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, shareTypeOf(name));
            v.put(MediaStore.Downloads.RELATIVE_PATH, rel);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("MediaStore 插入失败");
            OutputStream os = getContentResolver().openOutputStream(uri, "w");
            if (os == null) throw new IOException("无法打开输出流");
            os.write(bytes);
            os.flush();
            os.close();
            return rel + name;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "OpenMini/Scan");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建目录");
        File f = new File(dir, name);
        FileOutputStream os = new FileOutputStream(f);
        os.write(bytes);
        os.flush();
        os.close();
        return f.getAbsolutePath();
    }

    private static String shareTypeOf(String name) {
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".png")) return "image/png";
        return "image/jpeg";
    }

    /** 微信装了就直达微信，否则走系统选择器（仍可手动选微信）。 */
    private void launchShare(String name, String mime, String target) {
        Uri uri = Uri.parse("content://" + ShareProvider.AUTHORITY + "/" + name);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(mime);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, name);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        boolean wechat = "wechat".equals(target)
                && getPackageManager().getLaunchIntentForPackage("com.tencent.mm") != null;
        if (wechat) {
            grantUriPermission("com.tencent.mm", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setPackage("com.tencent.mm");
            send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(send);
        } else {
            Intent chooser = Intent.createChooser(send, "分享文件到微信");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(chooser);
        }
    }

    private String dispatch(String m, Object arg) {
        String a = arg instanceof String ? (String) arg : (arg == null ? null : String.valueOf(arg));

        if ("apps".equals(m)) return store.listJson();

        // ---------- 私有市场（加密仓） ----------
        if ("vaultState".equals(m)) return vault.stateJson().toString();
        if ("vaultUnlock".equals(m)) {
            String u = "", pw = "";
            boolean rem = true;
            try {
                JSONObject p = new JSONObject(a == null || a.length() == 0 ? "{}" : a);
                u = p.optString("u", "");
                pw = p.optString("p", "");
                rem = p.optBoolean("remember", true);
            } catch (Exception ignored) {
            }
            vault.unlock(u, pw, rem, new Vault.Cb() {
                public void done(JSONObject o) {
                    js("window.BoxUI&&BoxUI.onVault(" + o + ")");
                }
            });
            return "";
        }
        if ("vaultLock".equals(m)) {
            vault.lock();
            return vault.stateJson().toString();
        }
        if ("vaultList".equals(m)) {
            vault.list(new Vault.Cb() {
                public void done(JSONObject o) {
                    js("window.BoxUI&&BoxUI.onVault(" + o + ")");
                }
            });
            return "";
        }
        if ("vaultUsers".equals(m)) return vault.usersJson().toString();
        if ("vaultMod".equals(m)) {
            String action = "", who = "", name = "", pass = "", token = "", target = "mirror";
            try {
                JSONObject p = new JSONObject(a == null || a.length() == 0 ? "{}" : a);
                action = p.optString("action", "");
                who = p.optString("who", "");
                name = p.optString("name", "");
                pass = p.optString("pass", "");
                token = p.optString("token", "");
                target = p.optString("target", "mirror");
            } catch (Exception ignored) {
            }
            vault.modUser(action, who, name, pass, token, target, new Vault.Cb() {
                public void done(JSONObject o) {
                    js("window.BoxUI&&BoxUI.onVaultUsers(" + o + ")");
                }
            });
            return "";
        }
        if ("vaultInstall".equals(m)) {
            vault.install(a, new Vault.Progress() {
                public void pct(final int p) {
                    js("window.BoxUI&&BoxUI.onProgress(" + p + ")");
                }
            }, new Vault.Cb() {
                public void done(JSONObject o) {
                    js("window.BoxUI&&BoxUI.onResult(" + o + ")");
                }
            });
            return "";
        }

        if ("market".equals(m)) {
            loadMarket();
            return "";
        }
        if ("updateCheck".equals(m)) {
            checkSelfUpdate();
            return "";
        }
        if ("updateInstall".equals(m)) {
            installSelfUpdate();
            return "";
        }
        if ("meta".equals(m)) {
            JSONObject o = new JSONObject();
            try {
                o.put("version", getPackageManager().getPackageInfo(getPackageName(), 0).versionName);
                o.put("appId", currentAppId == null ? "" : currentAppId);
                o.put("lanRunning", server.isRunning());
                o.put("serverSocket", server.isRunning() ? server.url() : "");
            } catch (Exception ignored) {
            }
            return o.toString();
        }
        if ("installUrl".equals(m)) {
            installFromUrl(a);
            return "";
        }
        if ("batchUpdate".equals(m)) {
            batchUpdate(a);
            return "";
        }
        if ("pick".equals(m)) {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_PICK);
            } catch (Exception e) {
                toast("没有可用的文件选择器");
            }
            return "";
        }
        if ("remove".equals(m)) {
            removeApp(a);
            return "";
        }
        if ("open".equals(m)) {
            openApp(a);
            return "";
        }
        if ("shortcut".equals(m)) {
            return createShortcut(a);
        }
        if ("backup".equals(m)) {
            return doBackup();
        }
        if ("restore".equals(m)) {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/zip");
                startActivityForResult(i, REQ_RESTORE);
            } catch (Exception e) {
                toast("没有可用的文件选择器");
            }
            return "";
        }
        if ("home".equals(m)) {
            goHome();
            return "";
        }
        if ("back".equals(m)) {
            if (!inLauncher()) goHome();
            return "";
        }
        /* 任务管理：列出运行中的应用 / 显式关闭一个（关闭 = 销毁，音乐也会停） */
        if ("running".equals(m)) {
            return runningJson();
        }
        if ("close".equals(m)) {
            closeApp(a);
            return runningJson();
        }
        if ("serverStart".equals(m)) {
            JSONObject o = new JSONObject();
            try {
                String u = server.start();
                if (!server.isRunning()) throw new IOException("端口被占用");
                o.put("ok", true);
                o.put("url", u);
                o.put("pin", server.pin());
            } catch (Exception e) {
                try {
                    o.put("ok", false);
                    o.put("url", "");
                    o.put("msg", "开启失败，可能是端口被占用");
                } catch (Exception ignored) {
                }
            }
            return o.toString();
        }
        if ("serverStop".equals(m)) {
            server.stop();
            return "";
        }
        if ("setOverlay".equals(m)) {
            overlayOpen = "true".equals(a);
            return "";
        }
        if ("toastMsg".equals(m)) {
            if (a != null && a.length() <= 80) toast(a);
            return "";
        }
        if ("installConfirm".equals(m)) {
            final String tok = a;
            new Thread(new Runnable() {
                public void run() { result(store.confirmInstall(tok)); }
            }).start();
            return "";
        }
        if ("installCancel".equals(m)) {
            store.cancelInstall(a);
            return "";
        }
        if ("scanReport".equals(m)) {
            return scanReportJson(a);
        }
        if ("netlog".equals(m)) {
            return netLogJson(a);
        }
        if ("netpolicy".equals(m)) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", true);
                o.put("app", a == null ? "" : a);
                o.put("mode", netPolicyMode(a == null ? "" : a));
                JSONArray ha = new JSONArray();
                for (String h : netPolicyHosts(a == null ? "" : a)) ha.put(h);
                o.put("hosts", ha);
            } catch (Exception ignored) { }
            return o.toString();
        }
        if ("setNetpolicy".equals(m)) {
            JSONObject o = new JSONObject();
            try {
                JSONObject req = new JSONObject(a == null ? "{}" : a);
                String id = req.optString("app", "");
                if (id == null || !id.matches(ID_RE) || store.get(id) == null) throw new IOException("应用不存在");
                String mode = req.optString("mode", "allow");
                if (!"allow".equals(mode) && !"whitelist".equals(mode) && !"block".equals(mode)) {
                    throw new IOException("无效的模式");
                }
                StringBuilder sb = new StringBuilder(mode).append('|');
                JSONArray hs = req.optJSONArray("hosts");
                if (hs != null) {
                    for (int k = 0; k < hs.length(); k++) {
                        String h = hs.optString(k).trim().toLowerCase(Locale.US);
                        if (h.length() > 0 && h.matches("[a-z0-9.*-]+")) {
                            if (sb.length() > mode.length() + 1) sb.append(',');
                            sb.append(h);
                        }
                    }
                }
                getSharedPreferences("netpolicy", MODE_PRIVATE).edit()
                        .putString("np_" + id, sb.toString()).apply();
                o.put("ok", true);
            } catch (Exception e) {
                try { o.put("ok", false); o.put("msg", e.getMessage()); } catch (Exception ignored) { }
            }
            return o.toString();
        }
        if ("storage".equals(m)) {
            return storageJson();
        }
        if ("storageChanged".equals(m)) {
            // 音乐盒等在应用内改了缓存，通知常驻启动器刷新「关于」页存储统计。
            try {
                if (webView != null) webView.evaluateJavascript(
                    "if (window.BoxUI && BoxUI.onStorageChanged) BoxUI.onStorageChanged();", null);
            } catch (Exception ignored) { }
            return "true";
        }
        if ("diagnostics".equals(m)) {
            return diagnosticsJson();
        }
        if ("copyText".equals(m)) {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("OpenMini", a == null ? "" : a));
                return "true";
            } catch (Exception e) {
                return "false";
            }
        }
        if ("exportDiag".equals(m)) {
            // 把诊断报告写成 txt 并交给系统分享；不放公共目录，不需要存储权限。
            try {
                java.io.File f = new java.io.File(getCacheDir(), "diagnostics.txt");
                java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false);
                try { fos.write(String.valueOf(a == null ? "" : a).getBytes("UTF-8")); }
                finally { fos.close(); }
                android.net.Uri u = ApkProvider.diagUri();
                android.content.Intent si = new android.content.Intent(android.content.Intent.ACTION_SEND);
                si.setType("text/plain");
                si.putExtra(android.content.Intent.EXTRA_SUBJECT, "OpenMini 诊断报告");
                si.putExtra(android.content.Intent.EXTRA_STREAM, u);
                si.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(android.content.Intent.createChooser(si, "分享诊断报告"));
                return "true";
            } catch (Exception e) {
                return "false";
            }
        }
        if ("clearCache".equals(m)) {
            return clearCacheJson();
        }
        if ("setSkipLowRisk".equals(m)) {
            getSharedPreferences("omprefs", MODE_PRIVATE).edit()
                    .putBoolean("skip_lowrisk_confirm", "true".equals(a)).apply();
            return "";
        }
        if ("getSkipLowRisk".equals(m)) {
            return getSharedPreferences("omprefs", MODE_PRIVATE)
                    .getBoolean("skip_lowrisk_confirm", false) ? "true" : "false";
        }
        if ("setLang".equals(m)) {
            String lang = a == null ? "" : a.toLowerCase(Locale.US);
            if (!"zh".equals(lang) && !"en".equals(lang)) return "{\"ok\":false}";
            langOverride = lang;
            getSharedPreferences("omlang", MODE_PRIVATE).edit().putString("lang", lang).apply();
            applyNativeLang(lang);
            // 已打开的应用 WebView 也切过去，避免返回后还是旧语言
            final String code = "window.omSetLang&&window.omSetLang(" + JSONObject.quote(lang) + ",false)";
            runOnUiThread(new Runnable() {
                public void run() {
                    for (int i = 0; i < appViews.size(); i++) {
                        try { appViews.valueAt(i).evaluateJavascript(code, null); } catch (Exception ignored) { }
                    }
                }
            });
            return "{\"ok\":true,\"lang\":\"" + lang + "\"}";
        }
        return "{\"ok\":false,\"msg\":\"unknown\"}";
    }

    /** 原生侧语言（toast/弹窗）随界面语言切换 */
    private void applyNativeLang(String lang) {
        I18n.init("zh".equals(lang) ? new Locale("zh", "CN") : new Locale("en"));
    }

    // ---------- 应用市场 ----------

    /** 拉取默认市场的 latest Release 资产列表，回调 window.BoxUI.onMarket(json)。
     *  只读取官方仓库的公开 Release；失败时返回 ok=false，页面降级到本地应用列表。 */
    private void loadMarket() {
        new Thread(new Runnable() {
            public void run() {
                String body;
                try {
                    // 先取补充元数据（名称/描述/分类/图标），失败不影响主流程。
                    final JSONObject catalog = new JSONObject();
                    try {
                        JSONObject catRoot = new JSONObject(fetch(MARKET_CATALOG_API));
                        JSONArray catApps = catRoot.optJSONArray("apps");
                        if (catApps != null) {
                            for (int k = 0; k < catApps.length(); k++) {
                                JSONObject c = catApps.getJSONObject(k);
                                String cid = c.optString("id", "").toLowerCase(Locale.US);
                                if (cid.length() > 0) catalog.put(cid, c);
                            }
                        }
                    } catch (Exception ignore) { }

                    body = fetch(MARKET_API);
                    JSONObject rel = new JSONObject(body);
                    String tag = rel.optString("tag_name", "");
                    JSONArray assets = rel.optJSONArray("assets");
                    JSONArray out = new JSONArray();
                    // 同一个 id 在 Release 里可能留有多个历史 zip（例如 scan-v1.0.3 ~ v1.2.6），
                    // 每个资产都进列表就会出现多份「扫描宝」。按 id 去重，只留文件名版本最高的那个。
                    HashMap<String, Integer> indexById = new HashMap<String, Integer>();
                    HashMap<String, String> bestVer = new HashMap<String, String>();
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.getJSONObject(i);
                            String name = a.optString("name", "");
                            if (!name.toLowerCase(Locale.US).endsWith(".zip")) continue;
                            String dl = a.optString("browser_download_url", "");
                            if (!dl.startsWith("https://github.com/")) continue;
                            JSONObject item = new JSONObject();
                            item.put("name", name);
                            item.put("size", a.optLong("size", 0));
                            item.put("url", GH_PROXY + dl);
                            // 从文件名猜 id/版本：mahjong-v1.2.0.zip → mahjong / 1.2.0
                            String stem = name.substring(0, name.length() - 4);
                            int dash = stem.lastIndexOf("-v");
                            String appId;
                            String fileVer = "";
                            if (dash > 0) {
                                appId = stem.substring(0, dash).toLowerCase(Locale.US);
                                fileVer = stem.substring(dash + 2);
                                item.put("version", fileVer);
                            } else {
                                appId = stem.toLowerCase(Locale.US);
                            }
                            item.put("id", appId);
                            // 合并 catalog 元数据：显示名/描述/分类/图标/精确版本号。
                            // catalog 里版本更可靠（versionCode 用于覆盖升级判断），故覆盖文件名猜测值。
                            JSONObject meta = catalog.optJSONObject(appId);
                            if (meta != null) {
                                String[] keys = {"name", "desc", "category", "icon", "version", "versionCode",
                                        "sha256", "updated", "updatedAt"};
                                for (String k : keys) {
                                    if (meta.has(k)) item.put(k, meta.opt(k));
                                }
                            }
                            Integer idx = indexById.get(appId);
                            if (idx == null) {
                                indexById.put(appId, out.length());
                                bestVer.put(appId, fileVer);
                                out.put(item);
                            } else if (compareVersion(fileVer, bestVer.get(appId)) > 0) {
                                bestVer.put(appId, fileVer);
                                out.put(idx, item);
                            }
                        }
                    }
                    JSONObject res = new JSONObject();
                    res.put("ok", true);
                    res.put("tag", tag);
                    res.put("apps", out);
                    js("window.BoxUI&&BoxUI.onMarket(" + res.toString() + ")");
                } catch (Exception e) {
                    String mm = e.getMessage();
                    JSONObject res = new JSONObject();
                    try {
                        res.put("ok", false);
                        res.put("msg", "市场暂时不可用: " + (mm == null ? "网络错误" : mm));
                    } catch (Exception ignored) {
                    }
                    js("window.BoxUI&&BoxUI.onMarket(" + res.toString() + ")");
                }
            }
        }).start();
    }

    // ---------- 宿主自升级 ----------

    private volatile String selfUpdateUrl = null;
    private volatile long selfUpdateSize = 0;
    private volatile String selfUpdateVer = null;
    private boolean installAfterPermission = false;

    /** 本地版本（versionName），失败时回退字符串。 */
    private String localVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** 点分版本号比较：a>b 返回正数，相等 0，a<b 返回负数。非法段当 0。 */
    static int compareVersion(String a, String b) {
        String[] x = (a == null ? "" : a).split("\\.");
        String[] y = (b == null ? "" : b).split("\\.");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = 0, yi = 0;
            try { xi = Integer.parseInt(x[i].trim()); } catch (Exception ignored) { }
            try { yi = Integer.parseInt(y[i].trim()); } catch (Exception ignored) { }
            if (xi != yi) return xi - yi;
        }
        return 0;
    }

    /** 拉取 openmini latest Release，解析 APK 资产版本，与本地版本比较。
     *  回调 window.BoxUI.onSelfUpdate(json)。 */
    private void checkSelfUpdate() {
        new Thread(new Runnable() {
            public void run() {
                JSONObject res = new JSONObject();
                try {
                    JSONObject rel = new JSONObject(fetch(SELF_UPDATE_API));
                    String tag = rel.optString("tag_name", "");
                    String notes = rel.optString("name", "");
                    JSONArray assets = rel.optJSONArray("assets");
                    String bestVer = null, bestUrl = null;
                    long bestSize = 0;
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.getJSONObject(i);
                            String name = a.optString("name", "");
                            Matcher m = APK_VER.matcher(name);
                            if (!m.find()) continue;
                            String v = m.group(1);
                            if (bestVer == null || compareVersion(v, bestVer) > 0) {
                                bestVer = v;
                                String dl = a.optString("browser_download_url", "");
                                if (!dl.startsWith("https://github.com/")) continue;
                                bestUrl = GH_PROXY + dl;
                                bestSize = a.optLong("size", 0);
                            }
                        }
                    }
                    if (bestVer == null || bestUrl == null) throw new IOException("没有找到安装包");
                    String local = localVersion();
                    boolean has = compareVersion(bestVer, local) > 0;
                    selfUpdateUrl = bestUrl;
                    selfUpdateVer = bestVer;
                    selfUpdateSize = bestSize;
                    res.put("ok", true);
                    res.put("hasUpdate", has);
                    res.put("version", bestVer);
                    res.put("local", local);
                    res.put("tag", tag);
                    res.put("notes", notes);
                    res.put("size", bestSize);
                } catch (Exception e) {
                    String mm = e.getMessage();
                    try {
                        res.put("ok", false);
                        res.put("msg", "检查失败: " + (mm == null ? e.getClass().getSimpleName() : mm));
                    } catch (Exception ignored) { }
                }
                js("window.BoxUI&&BoxUI.onSelfUpdate(" + res.toString() + ")");
            }
        }).start();
    }

    /** 用户点击升级：先申请「安装未知应用」权限，再下载安装。 */
    private void installSelfUpdate() {
        if (selfUpdateUrl == null) {
            js("window.BoxUI&&BoxUI.onSelfInstall({\"ok\":false,\"msg\":\"请先检查更新\"})");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            installAfterPermission = true;
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_INSTALL_UNKNOWN);
                toast("请允许小盒子安装应用，然后会自动继续");
            } catch (Exception e) {
                installAfterPermission = false;
                js("window.BoxUI&&BoxUI.onSelfInstall({\"ok\":false,\"msg\":\"无法打开安装权限设置\"})");
            }
            return;
        }
        doDownloadAndInstall();
    }

    private void doDownloadAndInstall() {
        final String url = selfUpdateUrl;
        if (url == null) return;
        new Thread(new Runnable() {
            public void run() {
                File apk = new File(getCacheDir(), UPDATE_APK);
                try {
                    if (apk.exists()) apk.delete();
                    downloadSelf(url, apk);
                    if (!apk.isFile() || apk.length() < 10240) throw new IOException("安装包不完整");
                    runOnUiThread(new Runnable() {
                        public void run() {
                            try {
                                Uri uri = Uri.parse("content://com.openmini.host.apkprovider/" + UPDATE_APK);
                                Intent i = new Intent(Intent.ACTION_INSTALL_PACKAGE);
                                i.setDataAndType(uri, "application/vnd.android.package-archive");
                                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                i.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
                                js("window.BoxUI&&BoxUI.onSelfInstall({\"ok\":true,\"msg\":\"正在安装…\"})");
                                startActivity(i);
                            } catch (Exception e) {
                                js("window.BoxUI&&BoxUI.onSelfInstall({\"ok\":false,\"msg\":\"无法调起安装器\"})");
                            }
                        }
                    });
                } catch (Exception e) {
                    String mm = e.getMessage();
                    js("window.BoxUI&&BoxUI.onSelfInstall({\"ok\":false,\"msg\":\"下载失败: "
                            + (mm == null ? e.getClass().getSimpleName() : mm) + "\"})");
                }
            }
        }).start();
    }

    /** 下载更新包，进度回调 onSelfUpdateProgress。 */
    private void downloadSelf(String urlStr, File out) throws IOException {
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlStr);
            String proto = u.getProtocol();
            if (!"http".equals(proto) && !"https".equals(proto)) throw new IOException("只支持 http/https");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "OpenMini-Updater/1.0");
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            int total = c.getContentLength();
            InputStream in = c.getInputStream();
            OutputStream fo = new FileOutputStream(out);
            try {
                byte[] buf = new byte[16384];
                int n;
                long sum = 0;
                int last = -1;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    sum += n;
                    if (sum > 40L * 1024 * 1024) throw new IOException("安装包超过 40MB");
                    if (total > 0) {
                        int pct = (int) (sum * 100 / total);
                        if (pct != last) {
                            last = pct;
                            js("window.BoxUI&&BoxUI.onSelfUpdateProgress(" + pct + ")");
                        }
                    }
                }
            } finally {
                AppStore.closeQuietly(fo);
                AppStore.closeQuietly(in);
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 轻量 GET，返回字符串；供 API 调用，限制体积防滥用。 */
    private static String fetch(String urlStr) throws IOException {
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlStr);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "OpenMini/1.2");
            c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            try {
                byte[] buf = new byte[8192];
                int n;
                long sum = 0;
                while ((n = in.read(buf)) > 0) {
                    sum += n;
                    if (sum > 2L * 1024 * 1024) throw new IOException("响应过大");
                    bo.write(buf, 0, n);
                }
                return new String(bo.toByteArray(), "UTF-8");
            } finally {
                AppStore.closeQuietly(in);
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------- 装包通道 ----------

    /**
     * 批量更新：只接受市场清单里带 sha256 的条目，逐个下载校验后安装。
     * 跳过交互确认（都是已装应用的版本升级，且哈希已校验），进度回调给页面。
     */
    private void batchUpdate(final String arg) {
        if (!inLauncher()) return;
        JSONArray list;
        try {
            list = new JSONArray(arg == null ? "[]" : arg);
        } catch (Exception e) {
            js("window.BoxUI&&BoxUI.onBatchUpdate({\"done\":0,\"fail\":0,\"msg\":\"参数错误\"})");
            return;
        }
        final JSONArray items = list;
        new Thread(new Runnable() {
            public void run() {
                int done = 0, fail = 0;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o = items.optJSONObject(i);
                    if (o == null) continue;
                    String url = o.optString("url", "");
                    String sha = o.optString("sha256", "");
                    String id = o.optString("id", "");
                    if (url.length() == 0 || sha.length() == 0
                            || !url.startsWith("https://gh-proxy.org/https://github.com/")) {
                        fail++;
                        continue;
                    }
                    File tmp = new File(getCacheDir(), "batch_" + i + ".zip");
                    try {
                        download(url, tmp);
                        FileInputStream fi = new FileInputStream(tmp);
                        try {
                            AppStore.Result r = store.install(fi, "url:" + safeHost(url), sha);
                            if (r.ok) done++; else fail++;
                        } finally {
                            AppStore.closeQuietly(fi);
                        }
                    } catch (Exception e) {
                        fail++;
                    } finally {
                        tmp.delete();
                    }
                }
                final int d = done, f = fail;
                runOnUiThread(new Runnable() {
                    public void run() {
                        JSONObject res = new JSONObject();
                        try {
                            res.put("done", d); res.put("fail", f);
                            res.put("msg", "更新完成：成功 " + d + " 个，失败 " + f + " 个");
                        } catch (Exception ignored) { }
                        js("window.BoxUI&&BoxUI.onBatchUpdate(" + res.toString() + ")");
                    }
                });
            }
        }).start();
    }

    private void installFromUrl(final String arg) {
        if (!inLauncher()) return;
        // 兼容两种入参：纯 URL 字符串，或 {"url":"...", "sha256":"...", "hint":"..."}
        final String urlStr;
        final String expectedSha;
        final String hint;
        try {
            if (arg != null && arg.trim().startsWith("{")) {
                JSONObject o = new JSONObject(arg);
                urlStr = o.optString("url", "");
                expectedSha = o.optString("sha256", "");
                String h = o.optString("hint", "");
                hint = h.length() > 0 ? h : "url:" + safeHost(urlStr);
            } else {
                urlStr = arg == null ? "" : arg.trim();
                expectedSha = "";
                hint = "url:" + safeHost(urlStr);
            }
        } catch (Exception e) {
            AppStore.Result r = new AppStore.Result();
            r.ok = false; r.msg = "安装参数错误"; result(r);
            return;
        }
        if (urlStr.length() == 0) {
            AppStore.Result r = new AppStore.Result();
            r.ok = false;
            r.msg = "地址为空";
            result(r);
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                File tmp = new File(getCacheDir(), "dl.zip");
                try {
                    download(urlStr, tmp);
                    FileInputStream fi = new FileInputStream(tmp);
                    try {
                        result(store.install(fi, hint, expectedSha));
                    } finally {
                        AppStore.closeQuietly(fi);
                    }
                } catch (Exception e) {
                    AppStore.Result r = new AppStore.Result();
                    r.ok = false;
                    String mm = e.getMessage();
                    r.msg = "下载失败: " + (mm == null ? e.getClass().getSimpleName() : mm);
                    result(r);
                } finally {
                    tmp.delete();
                }
            }
        }).start();
    }

    private static String safeHost(String u) {
        try {
            String h = new URL(u).getHost();
            return h == null ? "url" : h;
        } catch (Exception e) {
            return "url";
        }
    }

    private void removeApp(final String id) {
        if (!inLauncher()) return;
        if (id == null || !id.matches(ID_RE) || HOST.equals(id)) {
            AppStore.Result r = new AppStore.Result();
            r.ok = false;
            r.msg = "应用不存在";
            result(r);
            return;
        }
        closeApp(id);   // 还开着的话先关掉会话
        new Thread(new Runnable() {
            public void run() {
                boolean ok = store.remove(id);
                AppStore.Result r = new AppStore.Result();
                r.ok = ok;
                r.msg = ok ? "已删除" : "删除失败";
                result(r);
            }
        }).start();
    }

    private void download(String urlStr, File out) throws IOException {
        HttpURLConnection c = null;
        try {
            URL u = new URL(urlStr);
            String proto = u.getProtocol();
            if (!"http".equals(proto) && !"https".equals(proto)) throw new IOException("只支持 http/https");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "OpenMini/1.1");
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            int total = c.getContentLength();
            InputStream in = c.getInputStream();
            OutputStream fo = new FileOutputStream(out);
            try {
                byte[] buf = new byte[16384];
                int n;
                long sum = 0;
                int last = -1;
                while ((n = in.read(buf)) > 0) {
                    fo.write(buf, 0, n);
                    sum += n;
                    if (sum > 40L * 1024 * 1024) throw new IOException("文件超过 40MB");
                    if (total > 0) {
                        int pct = (int) (sum * 100 / total);
                        if (pct != last) {
                            last = pct;
                            progress(pct);
                        }
                    }
                }
            } finally {
                AppStore.closeQuietly(fo);
                AppStore.closeQuietly(in);
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void installFromUri(final Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) throw new IOException("读不到这个文件");
                    try {
                        result(store.install(in, "picker"));
                    } finally {
                        AppStore.closeQuietly(in);
                    }
                } catch (Exception e) {
                    AppStore.Result r = new AppStore.Result();
                    r.ok = false;
                    String mm = e.getMessage();
                    r.msg = "安装失败: " + (mm == null ? e.getClass().getSimpleName() : mm);
                    result(r);
                }
            }
        }).start();
    }

    /**
     * 外部应用可以通过 VIEW intent 把 zip 丢给我们。这种「别人递过来的包」必须先
     * 让用户确认，避免其他 App 一点就把东西塞进盒子里。
     */
    private void handleViewIntent(Intent intent) {
        if (intent == null) return;
        if (!Intent.ACTION_VIEW.equals(intent.getAction())) return;
        final Uri uri = intent.getData();
        if (uri == null) return;
        if (!inLauncher()) goHome();
        new AlertDialog.Builder(this)
                .setTitle(I18n.tr("安装应用包"))
                .setMessage(I18n.tr("有应用想向小盒子安装一个包：\n\n" + uri + "\n\n只从你信任的来源安装。"))
                .setNegativeButton(I18n.tr("取消"), null)
                .setPositiveButton(I18n.tr("安装"), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        installFromUri(uri);
                    }
                })
                .show();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            installFromUri(data.getData());
        }
        if (req == REQ_FILE_CHOOSER) {
            if (filePathCallback == null) {
                if (pendingCaptureUri != null) {
                    try { getContentResolver().delete(pendingCaptureUri, null, null); } catch (Exception ignored) {}
                    pendingCaptureUri = null;
                }
                return;
            }
            Uri[] result = null;
            if (res == RESULT_OK) {
                if (pendingCaptureUri != null) {
                    /* 拍照：EXTRA_OUTPUT 指向 MediaStore 文件，data 里通常没有 uri。
                       部分相机返回 OK 却没写字节；先确认非空，否则 WebView 会拿到空图。 */
                    boolean hasBytes = false;
                    android.os.ParcelFileDescriptor pfd = null;
                    try {
                        pfd = getContentResolver().openFileDescriptor(pendingCaptureUri, "r");
                        if (pfd != null && pfd.getStatSize() > 0) hasBytes = true;
                    } catch (Exception ignored) {
                    } finally {
                        if (pfd != null) try { pfd.close(); } catch (Exception ignored) {}
                    }
                    if (hasBytes) {
                        result = new Uri[]{pendingCaptureUri};
                    } else {
                        try { getContentResolver().delete(pendingCaptureUri, null, null); } catch (Exception ignored) {}
                        toast("拍照未完成，请重试");
                    }
                } else if (data != null) {
                    Uri single = data.getData();
                    if (single != null) {
                        result = new Uri[]{single};
                    } else if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                        int n = data.getClipData().getItemCount();
                        result = new Uri[n];
                        for (int k = 0; k < n; k++) result[k] = data.getClipData().getItemAt(k).getUri();
                    }
                }
            } else if (pendingCaptureUri != null) {
                // 取消拍照：删掉 MediaStore 里刚创建的空条目，避免图库堆积空照片
                try { getContentResolver().delete(pendingCaptureUri, null, null); } catch (Exception ignored) {}
            }
            // 拒绝或取消也要回传 null，否则 WebView 会卡住后续 input.click()
            filePathCallback.onReceiveValue(result);
            filePathCallback = null;
            pendingCaptureUri = null;
        }
        if (req == REQ_RESTORE && res == RESULT_OK && data != null && data.getData() != null) {
            restoreBackup(data.getData());
        }
        if (req == REQ_INSTALL_UNKNOWN) {
            boolean granted = Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
            if (granted && installAfterPermission) {
                installAfterPermission = false;
                doDownloadAndInstall();
            } else if (!granted) {
                installAfterPermission = false;
                js("window.BoxUI&&BoxUI.onSelfInstall({\"ok\":false,\"msg\":\"未获得安装权限\"})");
            }
        }
    }

    // ---------- 生命周期 ----------

    @Override
    public void onBackPressed() {
        if (!inLauncher()) {
            goHome();
            return;
        }
        if (overlayOpen) {
            js("window.BoxUI&&BoxUI.closeOverlays&&BoxUI.closeOverlays()");
            overlayOpen = false;
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackAt < 2000) {
            super.onBackPressed();
        } else {
            lastBackAt = now;
            toast("再按一次退出");
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 不调用任何 WebView.onPause()：音乐盒要在整个 app 退到后台时继续放歌。
        // 隐藏的应用 WebView 只是不可见，媒体和时钟都照常跑。
        // 局域网通道不随生命周期关闭：屏灭了也可能在上传，靠 PIN + 内网限制 + 空闲超时兜底
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        if (currentAppId != null) {
            WebView w = appViews.get(currentAppId);
            if (w != null) w.onResume();
        }
    }

    @Override
    protected void onDestroy() {
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Exception ignored) {
            }
            mediaSession = null;
        }
        if (server != null) server.stop();
        if (webView != null) webView.destroy();
        for (int i = 0; i < appViews.size(); i++) {
            try {
                appViews.valueAt(i).destroy();
            } catch (Exception ignored) {
            }
        }
        appViews.clear();
        super.onDestroy();
    }
}
