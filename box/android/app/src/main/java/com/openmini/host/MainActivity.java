package com.openmini.host;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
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
import android.webkit.WebChromeClient.FileChooserParams;
import android.webkit.ValueCallback;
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
import java.util.Locale;
import java.util.UUID;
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
    /** AI 助手专用：服务端代发免密钥 LLM 请求（只接受 ai 应用，密钥不进包） */
    static final String PART_LLM = "__om__/llm";
    private static final String LLM_APP = "ai";
    /** 音乐盒专用：把已缓存音频落一份到 /sdcard/Music/OpenMini/（只接受 music 应用） */
    static final String PART_MUSIC_FILE = "__om__/musicfile";
    private static final String MUSIC_SUBDIR = "OpenMini";
    /** 扫描宝专用：接收分片 PDF/JPEG，落盘后调起系统分享（可直达微信） */
    static final String PART_SHARE_FILE = "__om__/sharefile";
    private static final String SCAN_APP = "scan";
    private static final String PROMPT_PREFIX = "__om__";
    /** 桌面快捷方式带这个 extra 进来，值为应用 id，宿主直接 openApp */
    static final String EXTRA_SHORTCUT_APP = "om_shortcut_app";
    private static final int REQ_PICK = 1001;
    private static final int REQ_INSTALL_UNKNOWN = 1002;
    private static final int REQ_STORAGE = 1003;
    /** WebView <input type=file>：相机/相册选择回调 */
    private static final int REQ_FILE_CHOOSER = 1004;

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

    private WebView webView;          // 启动器（host.apps.local），常驻不重载
    private FrameLayout root;
    private TextView homeFab;         // 应用内的「主页」悬浮钮（最小化，不退出应用）
    private final ArrayMap<String, WebView> appViews = new ArrayMap<String, WebView>();
    private final ArrayMap<String, Long> lastShown = new ArrayMap<String, Long>();
    private AppStore store;
    private Vault vault;
    private MiniServer server;
    private String currentAppId = null;   // 当前正在显示的应用（null = 启动器）
    private long lastBackAt = 0;
    private volatile boolean overlayOpen = false;

    /* 车载/耳机媒体键（蓝牙 AVRCP 的上一曲/下一曲/播放暂停）：
     * 系统把按键发给「当前活跃的 MediaSession」，WebView 里的 <audio> 自己收不到。
     * 宿主注册一个会话替音乐应用接管按键，再翻译成 JS 调用打到那个应用的 WebView。 */
    private MediaSession mediaSession;
    private String mediaOwnerId = null;   // 当前占用媒体会话的应用 id（音乐盒上报）
    private long mediaKeyAt = 0;          // 车机容易重复发键，做 250ms 去抖
    private static final String MEDIA_APP = "music";

    /* 音频焦点与后台保活：
     * Android 8+ 通知会用 MAY_DUCK 自动把媒体音量压低。宿主自己持有焦点并声明
     * willPauseWhenDucked(true)，系统就改走我们的回调（这里选择不降音量）。
     * 同时用 PARTIAL_WAKE_LOCK 保证熄屏后 WebView 的 <audio> 不被系统冻住。 */
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private AudioManager.OnAudioFocusChangeListener legacyFocusListener;
    private boolean audioFocusHeld = false;
    private boolean mediaPlaying = false;
    private PowerManager.WakeLock wakeLock;

    /* 音乐盒分片写文件：prompt() 一次带 60KB base64，宿主攒齐再落盘 */
    private ByteArrayOutputStream musicFileBuf;
    private String musicFileId;
    private String musicFileTitle;
    private int musicFileIndex;

    /* 扫描宝分片分享：只有 finish 阶段才写文件 + 拉起系统分享 */
    private ByteArrayOutputStream shareFileBuf;
    private String shareFileName;
    private String shareFileMime;
    private int shareFileIndex;

    /* WebView 文件选择：拍照把图落到自己 cache 再回传 content uri；相册多选直接回传 */
    private ValueCallback<Uri[]> filePathCallback;
    private Uri captureUri;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        store = new AppStore(this);
        store.seedBuiltins();
        vault = new Vault(this, store);
        vault.restore();   // 记住登录的话，后台静默恢复会话
        server = new MiniServer(store, 8089);
        server.setListener(new MiniServer.Listener() {
            public void onInstalled(String json) {
                js("window.BoxUI&&BoxUI.onPickRefresh&&BoxUI.onPickRefresh()");
            }
        });

        webView = new WebView(this);
        configureWebView(webView);
        // WebView 远程调试口：端到端自动化测试用（CDP），发布版也开着——
        // 需要 adb/USB 权限才能连上，风险面与 adb 本身一致
        WebView.setWebContentsDebuggingEnabled(true);
        initMediaSession();
        // Android 9 及以下写公共 Music 目录还要运行时授权；10+ 走 MediaStore 不需要
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
        }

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

        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setContentView(root);

        // 启动器页面只在这里加载一次，之后 goHome 只是切回它的可见性
        webView.loadUrl(url(HOST, "/index.html"));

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
                } catch (Exception ignored) { }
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
            } catch (Exception ignored) { }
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
            return intercept(req.getUrl());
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

    private WebResourceResponse intercept(Uri u) {
        String host = u.getHost();
        if (host == null || !host.endsWith(DOMAIN)) return null;
        String sub = host.substring(0, host.length() - DOMAIN.length());
        String path = u.getPath();
        if (path == null || path.length() == 0 || "/".equals(path)) path = "/index.html";
        if (path.indexOf('\0') >= 0 || path.contains("..") || path.contains("//")) return notFound();

        String rel = path.startsWith("/") ? path.substring(1) : path;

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
        /* AI 助手专用免密钥 LLM 桥：只给 ai 应用、只在其私有配置里带 endpoint/key 时放行。
           页面把 JSON 请求体放在 b= 里（UTF-8，≤32KB），宿主服务端代发到 endpoint 的
           /.cloud/llm/chat/completions，并带上 x-wb-webapp-access-key。
           关键点：不要发 Origin 头 —— 浏览器域是 *.apps.local，带上去会被服务端拒。
           上游 SSE 原样回传，页面按 data: 帧解析即可流式输出。 */
        if (PART_LLM.equals(rel)) {
            byte[] body;
            int code = 200;
            String reason = "OK";
            try {
                if (!LLM_APP.equals(sub)) throw new IOException("forbidden");
                String cfg = vault.cfgFor(sub);
                if (cfg == null) throw new IOException(vault.unlocked() ? "no-config" : "locked");
                JSONObject c = new JSONObject(cfg);
                JSONObject llm = c.optJSONObject("llm");
                if (llm == null) throw new IOException("no-llm-config");
                String endpoint = llm.optString("endpoint", "");
                String key = llm.optString("publishableKey", "");
                if (!endpoint.startsWith("https://") || key.length() < 8) throw new IOException("bad-llm-config");
                String b = u.getQueryParameter("b");
                byte[] payload = b == null ? new byte[0] : b.getBytes("UTF-8");
                if (payload.length < 2 || payload.length > 16 * 1024) throw new IOException("请求体为空或过大");
                body = llmPost(endpoint, key, payload);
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
            WebResourceResponse vr = new WebResourceResponse("text/event-stream", "UTF-8", code, reason,
                    new HashMap<String, String>(), new ByteArrayInputStream(body));
            HashMap<String, String> ph = new HashMap<String, String>();
            ph.put("Cache-Control", "no-store");
            ph.put("X-Content-Type-Options", "nosniff");
            vr.setResponseHeaders(ph);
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
                r = new WebResourceResponse(mime, charsetOf(mime), in);
                headers.put("Content-Security-Policy", CSP_LAUNCHER);
                headers.put("Referrer-Policy", "no-referrer");
            } else {
                if (!sub.matches(ID_RE) || HOST.equals(sub)) return notFound();
                File base = store.dir(sub);
                File f = new File(base, rel);
                String baseCanon = base.getCanonicalPath() + File.separator;
                if (!f.getCanonicalPath().startsWith(baseCanon) || !f.isFile()) return notFound();
                String mime = mimeOf(rel);
                r = new WebResourceResponse(mime, charsetOf(mime), new FileInputStream(f));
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

    /** 免密钥 LLM 代发：服务端发请求，带 publishableKey，故意不带 Origin（浏览器域是 apps.local 会被拒）。
        上游返回 SSE 文本，整体读入后由页面按 data: 帧解析；读超时放宽到 60s 以容纳模型思考。 */
    private static byte[] llmPost(String endpoint, String key, byte[] payload) throws IOException {
        HttpURLConnection c = null;
        try {
            String url = endpoint.replaceAll("/+$", "") + "/.cloud/llm/chat/completions";
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "text/event-stream");
            c.setRequestProperty("x-wb-webapp-access-key", key);
            OutputStream os = c.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n, total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 1024 * 1024) throw new IOException("回复过长");
                    out.write(buf, 0, n);
                }
                in.close();
            }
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

    /** 音乐盒写文件桥：只允许 music 应用，文件名由宿主按 id 白名单生成 */
    private JSONObject musicFileBridge(String appId, JSONObject a) {
        JSONObject out = new JSONObject();
        try {
            if (!MEDIA_APP.equals(appId) || a == null) throw new IOException("forbidden");
            String op = a.optString("op", "");
            String id = a.optString("id", "");
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,80}")) throw new IOException("bad id");
            if ("del".equals(op)) {
                deleteMusicFile(id + ".mp3");
                return out.put("ok", true);
            }
            if (!"putChunk".equals(op)) throw new IOException("bad op");
            int i = a.optInt("i", -1), n = a.optInt("n", -1);
            if (i < 0 || n < 1 || i >= n) throw new IOException("bad chunk");
            byte[] part = Base64.decode(a.optString("data", ""), Base64.DEFAULT);
            if (i == 0) {
                musicFileBuf = new ByteArrayOutputStream();
                musicFileId = id;
                musicFileTitle = a.optString("title", "");
                musicFileIndex = 0;
            }
            if (musicFileBuf == null || !id.equals(musicFileId) || i != musicFileIndex) {
                throw new IOException("chunk order");
            }
            musicFileBuf.write(part);
            musicFileIndex++;
            if (i < n - 1) return out.put("ok", true).put("chunk", i);
            byte[] bytes = musicFileBuf.toByteArray();
            if (bytes.length < 1024 || bytes.length > 40 * 1024 * 1024) throw new IOException("文件大小异常");
            String path = writeMusicFile(id + ".mp3", musicFileTitle, bytes);
            musicFileBuf = null;
            musicFileId = null;
            musicFileTitle = null;
            musicFileIndex = 0;
            return out.put("ok", true).put("path", path);
        } catch (Exception e) {
            musicFileBuf = null;
            musicFileId = null;
            musicFileTitle = null;
            musicFileIndex = 0;
            try {
                return out.put("ok", false).put("msg", e.getMessage() == null ? "拒绝" : e.getMessage());
            } catch (Exception ignored) {
                return out;
            }
        }
    }

    /** 扫描宝分享桥：分片收 PDF/JPEG，公共目录留一份，再经 ShareProvider 授权后分享。 */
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

    private static byte[] readAll(InputStream in, int max) throws IOException {
        if (in == null) throw new IOException("缺少请求体");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n, total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) throw new IOException("文件过大");
            out.write(buf, 0, n);
        }
        in.close();
        return out.toByteArray();
    }

    /** 写一份到公共 Music/OpenMini。10+ 用 MediaStore，9- 用公共目录直写。 */
    private String writeMusicFile(String name, String title, byte[] bytes) throws IOException {
        String rel = Environment.DIRECTORY_MUSIC + "/" + MUSIC_SUBDIR + "/";
        if (Build.VERSION.SDK_INT >= 29) {
            deleteMusicFile(name);   // MediaStore insert 会重名，先删旧的
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg");
            v.put(MediaStore.Audio.Media.RELATIVE_PATH, rel);
            v.put(MediaStore.Audio.Media.IS_MUSIC, 1);
            if (title != null && title.length() > 0) {
                v.put(MediaStore.Audio.Media.TITLE, title.substring(0, Math.min(title.length(), 120)));
            }
            Uri uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("MediaStore 插入失败");
            OutputStream os = getContentResolver().openOutputStream(uri, "w");
            if (os == null) throw new IOException("无法打开输出流");
            os.write(bytes);
            os.flush();
            os.close();
            return rel + name;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), MUSIC_SUBDIR);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建目录");
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("需要存储权限");
        }
        File f = new File(dir, name);
        FileOutputStream os = new FileOutputStream(f);
        os.write(bytes);
        os.flush();
        os.close();
        return f.getAbsolutePath();
    }

    private void deleteMusicFile(String name) {
        if (Build.VERSION.SDK_INT >= 29) {
            String rel = Environment.DIRECTORY_MUSIC + "/" + MUSIC_SUBDIR + "/";
            String sel = MediaStore.Audio.Media.DISPLAY_NAME + "=? AND " + MediaStore.Audio.Media.RELATIVE_PATH + "=?";
            Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Audio.Media._ID}, sel, new String[]{name, rel}, null);
            if (c == null) return;
            try {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    getContentResolver().delete(
                            ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id), null, null);
                }
            } catch (Exception ignored) {
            } finally {
                c.close();
            }
            return;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), MUSIC_SUBDIR);
        File f = new File(dir, name);
        if (f.exists()) {
            // 删除自己写出去的缓存文件；不用回收站，避免 Music 目录堆垃圾
            f.delete();
        }
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new HashMap<String, String>(),
                new ByteArrayInputStream("404".getBytes()));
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
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openmini:music");
            wakeLock.setReferenceCounted(false);
            AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int change) {
                    /* 通知/短信的 MAY_DUCK 在这里落地。因为下面声明了 willPauseWhenDucked，
                       系统不会自动压低本应用音量；我们选择保持原音量继续播放。 */
                    if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) return;
                    if (change == AudioManager.AUDIOFOCUS_GAIN && mediaPlaying) {
                        requestMusicFocus();   // 电话/导航结束后把焦点拿回来
                    }
                }
            };
            legacyFocusListener = focusListener;
            if (Build.VERSION.SDK_INT >= 26) {
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
            }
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

    private void requestMusicFocus() {
        if (audioManager == null || audioFocusHeld) return;
        try {
            int r;
            if (Build.VERSION.SDK_INT >= 26) {
                r = audioManager.requestAudioFocus(audioFocusRequest);
            } else {
                r = audioManager.requestAudioFocus(legacyFocusListener,
                        AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
            audioFocusHeld = (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        } catch (Exception ignored) {
            audioFocusHeld = false;
        }
    }

    private void abandonMusicFocus() {
        if (audioManager == null || !audioFocusHeld) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) audioManager.abandonAudioFocusRequest(audioFocusRequest);
            else audioManager.abandonAudioFocus(legacyFocusListener);
        } catch (Exception ignored) {
        }
        audioFocusHeld = false;
    }

    /** 播放状态翻转时申请/释放焦点与唤醒锁 */
    private void setMediaPlaying(boolean playing) {
        if (mediaPlaying == playing) return;
        mediaPlaying = playing;
        if (playing) {
            requestMusicFocus();
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } else {
            abandonMusicFocus();
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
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
            setMediaPlaying(playing);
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
        js("window.BoxUI&&BoxUI.onResult(" + r.toJson() + ")");
    }

    private void progress(int pct) {
        js("window.BoxUI&&BoxUI.onProgress(" + pct + ")");
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            public void run() {
                try {
                    android.widget.Toast.makeText(MainActivity.this, msg, android.widget.Toast.LENGTH_SHORT).show();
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
                if ("mediaState".equals(req.optString("m", "")) && isAppUrl(url)) {
                    mediaOwnerId = appSub(url);
                    mediaState(req.optJSONObject("a"));
                    res.confirm("{\"ok\":true}");
                } else if ("musicFile".equals(req.optString("m", "")) && isAppUrl(url)) {
                    res.confirm(musicFileBridge(appSub(url), req.optJSONObject("a")).toString());
                } else if ("shareFile".equals(req.optString("m", "")) && isAppUrl(url)) {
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
                out = "{\"ok\":false,\"msg\":\"bad request\"}";
            }
            res.confirm(out == null ? "" : out);
            return true;
        }

        /* <input type="file"> 在 WebView 里必须由宿主接住，否则点了毫无反应。
         * capture=environment → 系统相机；普通多选 → 系统相册（图库），不是文件管理器。
         * 相机写入用 MediaStore uri（各家相机都支持），读完复制到自己的 cache，
         * 再以 ShareProvider 的只读 content uri 回调给 WebView，同时删掉图库临时项。 */
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                                         FileChooserParams params) {
            if (filePathCallback != null) filePathCallback.onReceiveValue(null);
            filePathCallback = cb;
            captureUri = null;
            try {
                if (params.isCaptureEnabled()) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME,
                            "OMSCAN_" + System.currentTimeMillis() + ".jpg");
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cv.put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/OpenMiniScan");
                    }
                    captureUri = getContentResolver()
                            .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (captureUri == null) throw new IOException("无法创建拍照文件");
                    Intent take = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    take.putExtra(MediaStore.EXTRA_OUTPUT, captureUri);
                    take.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    // 不用 resolveActivity：Android 11+ 的包可见性会让它误报「没有相机」
                    startActivityForResult(take, REQ_FILE_CHOOSER);
                } else {
                    // 相册：直接进系统图库（MediaStore），不再弹「文件管理器 / 图库」二选一。
                    // ACTION_PICK 在多选时由支持长按多选的图库返回 ClipData，onActivityResult 已兼容。
                    boolean multi = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
                    Intent pick = new Intent(Intent.ACTION_PICK,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                    pick.setType("image/*");
                    pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multi);
                    pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    try {
                        startActivityForResult(pick, REQ_FILE_CHOOSER);
                    } catch (ActivityNotFoundException noGallery) {
                        // 极少数设备没有图库 app，退回 SAF 文件选择器，保证按钮不会没反应。
                        Intent doc = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        doc.setType("image/*");
                        doc.addCategory(Intent.CATEGORY_OPENABLE);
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
                captureUri = null;
                toast("打不开图片选择：" + e.getMessage());
                return true;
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
        return "{\"ok\":false,\"msg\":\"unknown\"}";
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
                            if (dash > 0) {
                                appId = stem.substring(0, dash).toLowerCase(Locale.US);
                                item.put("version", stem.substring(dash + 2));
                            } else {
                                appId = stem.toLowerCase(Locale.US);
                            }
                            item.put("id", appId);
                            // 合并 catalog 元数据：显示名/描述/分类/图标/精确版本号。
                            // catalog 里版本更可靠（versionCode 用于覆盖升级判断），故覆盖文件名猜测值。
                            JSONObject meta = catalog.optJSONObject(appId);
                            if (meta != null) {
                                String[] keys = {"name", "desc", "category", "icon", "version", "versionCode"};
                                for (String k : keys) {
                                    if (meta.has(k)) item.put(k, meta.opt(k));
                                }
                            }
                            out.put(item);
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

    private void installFromUrl(final String urlStr) {
        if (!inLauncher()) return;
        if (urlStr == null || urlStr.trim().length() == 0) {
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
                    download(urlStr.trim(), tmp);
                    FileInputStream fi = new FileInputStream(tmp);
                    try {
                        result(store.install(fi, "url:" + safeHost(urlStr)));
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
                .setTitle("安装应用包")
                .setMessage("有应用想向小盒子安装一个包：\n\n" + uri + "\n\n只从你信任的来源安装。")
                .setNegativeButton("取消", null)
                .setPositiveButton("安装", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        installFromUri(uri);
                    }
                })
                .show();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE_CHOOSER) {
            Uri[] results = null;
            if (res == RESULT_OK) {
                if (captureUri != null) {
                    // 相机：从 MediaStore 读回，复制到自己的 cache，回传只读 content uri
                    File dir = new File(getCacheDir(), "capture");
                    if (!dir.exists()) dir.mkdirs();
                    File dst = new File(dir, "cap_" + System.currentTimeMillis() + ".jpg");
                    try {
                        InputStream in = getContentResolver().openInputStream(captureUri);
                        if (in != null) {
                            OutputStream out = new FileOutputStream(dst);
                            byte[] buf = new byte[8192]; int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                            in.close(); out.close();
                            results = new Uri[]{Uri.parse("content://"
                                    + ShareProvider.AUTHORITY + "/capture/" + dst.getName())};
                        }
                    } catch (Exception e) {
                        toast("读取照片失败：" + e.getMessage());
                    }
                    try { getContentResolver().delete(captureUri, null, null); }
                    catch (Exception ignored) { }
                } else if (data != null) {
                    ClipData clip = data.getClipData();
                    if (clip != null && clip.getItemCount() > 0) {
                        results = new Uri[clip.getItemCount()];
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            results[i] = clip.getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                    if (results != null) {
                        for (Uri u : results) {
                            try {
                                getContentResolver().takePersistableUriPermission(u,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Exception ignored) { }
                        }
                    }
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(results);  // null 也要回，否则 WebView 会挂起
                filePathCallback = null;
            }
            captureUri = null;
            return;
        }
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            installFromUri(data.getData());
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
        mediaPlaying = false;
        abandonMusicFocus();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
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
