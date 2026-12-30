package ov.dash;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;

/**
 * 设置界面。就是一个 WebView 跑 assets/ui-settings.html，
 * 页面通过 window.dash 读写 config.json，不需要 adb。
 */
public class Main extends Activity {

    private static final String TAG = "OVDASH";
    /** 定位权限请求码 */
    private static final int REQ_LOC = 1001;
    /** 设置页是否在前台。Service 靠它决定主屏浮层让不让开。 */
    static volatile boolean visible;
    private WebView web;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        startForegroundService(new Intent(this, DashService.class));

        web = new WebView(this);
        // 先铺深色底，避免 WebView 初始化时闪白
        web.setBackgroundColor(0xFF0B1116);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "dash");
        web.loadUrl("file:///android_asset/ui-settings.html");
        /* 设置页要读方向盘按键的当前值，先把 DataManager 连上（服务已在跑时这句是空操作） */
        HttpFeed.dmWarmUp();
        setContentView(web);

        askLocation();
    }

    /** 设置页打开时查一次定位权限：被车机收走了就弹系统授权框。 */
    private void askLocation() {
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED) {
                return;
            }
            Log.e(TAG, "ask location permission");
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
        } catch (Throwable t) {
            Log.e(TAG, "askLocation fail: " + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ_LOC) {
            return;
        }
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        Log.e(TAG, "location permission granted=" + ok);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        ping();
    }

    @Override
    protected void onPause() {
        visible = false;
        ping();
        super.onPause();
    }

    /** 告诉服务重新判定浮层显隐，不依赖无障碍事件是否及时。 */
    private void ping() {
        sendBroadcast(new Intent(DashService.ACTION_CHECK).setPackage(getPackageName()));
    }

    @Override
    protected void onDestroy() {
        // 设置页是独立 WebView，Activity 退出就销毁，不拖内存
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /** 当前包版本号，设置页显示用。 */
    private String verName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /** JS 接口。被 WebView 的 JS 线程调用，同步 IO 都是小文件。 */
    private class Bridge {

        /** 方向盘自定义键：写 DataManager（具体值由页面决定，异或 0x80 后的非法值） */
        @JavascriptInterface
        public String dmSet(String key, int value) {
            return HttpFeed.dmSetValue(key, value);
        }

        /** 方向盘自定义键：读 DataManager 当前值，读不到返回空串 */
        @JavascriptInterface
        public String dmGet(String key) {
            String v = HttpFeed.dmGetValue(key);
            return v == null ? "" : v;
        }

        /** 设置页「用户配置」：拉全部页面卡片 + 当前值（JSON）。 */
        @JavascriptInterface
        public String uiconfigAll() {
            return UiConfig.allJson(Main.this);
        }

        /** 设置页「用户配置」：保存某页面的值，回最新值并推 window.onConfig。 */
        @JavascriptInterface
        public String uiconfigSet(String page, String valuesJson) {
            try {
                return UiConfig.set(Main.this, page == null ? "" : page,
                        new JSONObject(valuesJson == null ? "{}" : valuesJson));
            } catch (Throwable t) {
                Log.e(TAG, "uiconfigSet fail: " + t);
                return "{\"ok\":false,\"reason\":\"" + t + "\"}";
            }
        }

        /** 系统是否夜间模式：设置页用它切 dark/light（WebView 的 prefers-color-scheme 在这车机上不可靠） */
        @JavascriptInterface
        public boolean isDark() {
            try {
                android.app.UiModeManager um = (android.app.UiModeManager)
                        getSystemService(android.content.Context.UI_MODE_SERVICE);
                return um != null
                        && um.getNightMode() == android.app.UiModeManager.MODE_NIGHT_YES;
            } catch (Throwable t) {
                return false;
            }
        }

        /** 环境 + 当前配置。故意不含页面列表（扫 U 盘会很慢），那部分走 pages()。 */
        @JavascriptInterface
        public String info() {
            try {
                JSONObject o = new JSONObject();
                o.put("root", Paths.root(Main.this).getAbsolutePath());
                String ip = localIp();
                Log.e(TAG, "localIp=" + ip);
                o.put("ip", ip);
                TripStore ts = DashService.trips();
                o.put("tripOpen", ts != null && ts.isOpen());
                o.put("tripDb", ts != null && ts.file() != null
                        ? ts.file().getAbsolutePath() : "");
                o.put("usb", Paths.usbRoot(Main.this) != null);
                o.put("adb", AdbShell.reachable());
                o.put("perm", Perms.state());
                o.put("a11y", a11yOn());
                o.put("ver", verName());
                o.put("devType", DeviceId.type());
                /* 硬件编号：固件标识/设备号（同 /json 的 deviceBuild/deviceId） */
                try {
                    String b = DeviceId.buildId();
                    String d = DeviceId.buildDate();
                    /* 设备号走 DeviceId：ro.serialno 读不到时回退 ANDROID_ID，不然 MG4X 上缺这一段 */
                    String s = DeviceId.get(Main.this);
                    StringBuilder hw = new StringBuilder();
                    if (b != null && !b.isEmpty()) hw.append(b);
                    if (s != null && !s.isEmpty()) hw.append('/').append(s);
                    o.put("hardwareId", hw.toString());
                    if (d != null && !d.isEmpty()) {
                        o.put("deviceDate", d);
                    }
                } catch (Throwable ignore) {
                    // 读不到就不放
                }
                o.put("l2dModel", Updater.LIVE2D_MODEL);
                o.put("config", readConfigText());
                return o.toString();
            } catch (Throwable t) {
                Log.e(TAG, "info fail: " + t);
                return "{\"error\":\"" + t + "\"}";
            }
        }

        /** 三块屏的实时参数（分辨率 / dpi / 状态），用于配置页的「显示屏」卡片。 */
        @JavascriptInterface
        public String displays() {
            try {
                android.hardware.display.DisplayManager dm =
                        (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
                JSONArray arr = new JSONArray();
                if (dm == null) {
                    return "[]";
                }
                for (android.view.Display d : dm.getDisplays()) {
                    android.util.DisplayMetrics m = new android.util.DisplayMetrics();
                    d.getRealMetrics(m);          /* 真实分辨率，含 system decor */
                    JSONObject o = new JSONObject();
                    o.put("id", d.getDisplayId());
                    o.put("name", d.getName());
                    o.put("w", m.widthPixels);
                    o.put("h", m.heightPixels);
                    o.put("dpi", m.densityDpi);
                    o.put("density", m.density);
                    o.put("state", d.getState());
                    o.put("fps", Math.round(d.getRefreshRate()));
                    o.put("flags", d.getFlags());
                    o.put("rot", d.getRotation() * 90);
                    arr.put(o);
                }
                return arr.toString();
            } catch (Throwable t) {
                Log.e(TAG, "displays fail: " + t);
                return "{\"error\":\"" + t + "\"}";
            }
        }

        /** 扫描可选文件，按目录分组。
         *  acceptCsv：扩展名白名单（".wav,.mp3"），空=不过滤任意文件；
         *  baseDir：只扫这个目录（空=默认 Download + 数据目录 + U 盘）；
         *  maxDepth：递归层数（空=2）。 */
        @JavascriptInterface
        public String files(String acceptCsv, String baseDir, String maxDepth) {
            try {
                return fileJson(acceptCsv, baseDir, maxDepth);
            } catch (Throwable t) {
                Log.e(TAG, "files fail: " + t);
                return "[]";
            }
        }

        /** 主题列表：Download/ov.dash/themes/<id>/manifest.json，没清单的目录不算主题。
         *  返回 { device, appVer, backupDir, themes:[{id,name,ver,desc,author,updated,models,screens,previewCount}] } */
        @JavascriptInterface
        public String themeList() {
            JSONObject out = new JSONObject();
            try {
                out.put("device", DeviceId.buildId());
                out.put("appVer", verName());
                out.put("backupDir", Paths.backupDir().getAbsolutePath());
                JSONArray arr = new JSONArray();
                File root = new File(Paths.backupDir(), "themes");
                File[] fs = root.listFiles();
                if (fs != null) {
                    java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
                        @Override public int compare(File a, File b) {
                            return a.getName().compareToIgnoreCase(b.getName());
                        }
                    });
                    for (File d : fs) {
                        if (!d.isDirectory()) continue;
                        JSONObject m = themeManifest(d);
                        if (m == null) continue;
                        JSONObject o = new JSONObject();
                        o.put("id", d.getName());
                        o.put("name", m.optString("name", d.getName()));
                        o.put("ver", m.optString("ver", ""));
                        o.put("desc", m.optString("desc", ""));
                        o.put("author", m.optString("author", ""));
                        o.put("updated", m.optString("updated", ""));
                        JSONArray ms = m.optJSONArray("models");
                        o.put("models", ms == null ? new JSONArray() : ms);
                        /* screens 只留真实存在的（主题可能只有 main 或只有 cluster） */
                        JSONObject sc = m.optJSONObject("screens");
                        JSONObject so = new JSONObject();
                        String[] keys = new String[]{"main", "cluster"};
                        for (int ki = 0; ki < keys.length; ki++) {
                            String p = sc == null ? "" : sc.optString(keys[ki], "");
                            if (!p.isEmpty() && inside(d, p) && new File(d, p).isFile()) {
                                so.put(keys[ki], p);
                            }
                        }
                        o.put("screens", so);
                        o.put("previewCount", themePreviews(d, m).length());
                        arr.put(o);
                    }
                }
                out.put("themes", arr);
                return out.toString();
            } catch (Throwable t) {
                Log.e(TAG, "themeList fail: " + t);
                return "{\"themes\":[],\"error\":\"" + t + "\"}";
            }
        }

        /** 主题预览图：返回 data:image/...;base64 的数组（可能多张），路径限于 themes/<id>/ 内。 */
        @JavascriptInterface
        public String themePreview(String id) {
            JSONArray out = new JSONArray();
            try {
                File d = themeDir(id);
                JSONObject m = d == null ? null : themeManifest(d);
                if (m == null) {
                    return out.toString();
                }
                JSONArray list = themePreviews(d, m);
                for (int i = 0; i < list.length(); i++) {
                    File f = new File(d, list.optString(i));
                    if (!f.isFile() || f.length() <= 0 || f.length() > 4 * 1024 * 1024) continue;
                    byte[] buf = new byte[(int) f.length()];
                    FileInputStream in = new FileInputStream(f);
                    int n = in.read(buf);
                    in.close();
                    if (n <= 0) continue;
                    String nm = f.getName().toLowerCase();
                    String mime = nm.endsWith(".jpg") || nm.endsWith(".jpeg") ? "image/jpeg"
                            : nm.endsWith(".webp") ? "image/webp" : "image/png";
                    JSONObject o = new JSONObject();
                    o.put("name", list.optString(i));
                    o.put("data", "data:" + mime + ";base64,"
                            + android.util.Base64.encodeToString(buf, android.util.Base64.NO_WRAP));
                    out.put(o);
                }
            } catch (Throwable t) {
                Log.e(TAG, "themePreview fail: " + t);
            }
            return out.toString();
        }

        /** 线上主题清单（异步，失败静默）：回调 window.onThemeRemote(json, offline)。
         *  没配 market 或网络不可达都算 offline，前端只用本地主题，不报错。 */
        @JavascriptInterface
        public void themeRemoteList() {
            new Thread(new Runnable() {
                @Override public void run() {
                    String body = null;
                    try {
                        Config c = Config.load(new File(Paths.root(Main.this), "config.json"));
                        body = Updater.marketGet(Main.this, c.market, "themes");
                    } catch (Throwable t) {
                        body = null;
                    }
                    boolean off = body == null || body.isEmpty();
                    jsCall2("onThemeRemote", off ? "" : body, off);
                }
            }, "ovdash-themeremote").start();
        }

        /** 「我的修改」同步最新脚本：把 APK assets 里的系统 js（acts/pet/voice）写到
         *  Download/ov.dash/。源必须是 assets（media 里那份可能被改过）。
         *  html 是用户改的，一律不碰；keys.txt 不在这里。返回空串=成功，否则错误文本。 */
        @JavascriptInterface
        public String syncMine() {
            try {
                File dst = new File(android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "ov.dash");
                if (!dst.exists() && !dst.mkdirs()) {
                    return "建目录失败: " + dst;
                }
                String[] js = new String[]{"acts.js", "pet.js", "voice.js"};
                int n = 0;
                for (int i = 0; i < js.length; i++) {
                    if (copyAsset(js[i], new File(dst, js[i]))) {
                        n++;
                    }
                }
                if (n == 0) {
                    return "APK 里没有可同步的 js";
                }
                /* js 换了要重载页面才生效（跟设置保存的 full 重载走同一条路） */
                sendBroadcast(new Intent(DashService.ACTION_RELOAD).setPackage(getPackageName()));
                Log.e(TAG, "syncMine " + n + " js (assets) -> " + dst);
                return "";
            } catch (Throwable t) {
                Log.e(TAG, "syncMine fail: " + t);
                return String.valueOf(t);
            }
        }

        /** 把 APK assets 里的一个文件写到 dst（覆盖）。成功 true。 */
        private boolean copyAsset(String name, File dst) {
            InputStream in = null;
            java.io.FileOutputStream out = null;
            try {
                in = getAssets().open(name);
                out = new java.io.FileOutputStream(dst);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                return true;
            } catch (Throwable t) {
                Log.e(TAG, "copyAsset " + name + " fail: " + t);
                return false;
            } finally {
                if (in != null) {
                    try { in.close(); } catch (Throwable ignore) { }
                }
                if (out != null) {
                    try { out.close(); } catch (Throwable ignore) { }
                }
            }
        }

        /** 线上「更多应用」清单（异步，失败静默）：回调 window.onAppsRemote(json, offline)。 */
        @JavascriptInterface
        public void appsRemoteList() {
            new Thread(new Runnable() {
                @Override public void run() {
                    String body = null;
                    try {
                        Config c = Config.load(new File(Paths.root(Main.this), "config.json"));
                        body = Updater.marketGet(Main.this, c.market, "apps");
                    } catch (Throwable t) {
                        body = null;
                    }
                    boolean off = body == null || body.isEmpty();
                    jsCall2("onAppsRemote", off ? "" : body, off);
                }
            }, "ovdash-appsremote").start();
        }

        /** 线上「萌宠」模型清单（异步，失败静默）：回调 window.onPetRemote(json, offline)。 */
        @JavascriptInterface
        public void petRemoteList() {
            new Thread(new Runnable() {
                @Override public void run() {
                    String body = null;
                    try {
                        Config c = Config.load(new File(Paths.root(Main.this), "config.json"));
                        body = Updater.marketGet(Main.this, c.market, "live2d");
                    } catch (Throwable t) {
                        body = null;
                    }
                    boolean off = body == null || body.isEmpty();
                    jsCall2("onPetRemote", off ? "" : body, off);
                }
            }, "ovdash-petremote").start();
        }

        /** 下载并安装一个萌宠模型 zip（异步）：进度 onPetProgress，结果 onPetInstalled。 */
        @JavascriptInterface
        public void petInstall(final String id, final String url, final String sha256) {
            new Thread(new Runnable() {
                @Override public void run() {
                    Updater.Cb cb = new Updater.Cb() {
                        @Override public void on(String text, boolean bad) {
                            jsCall2("onPetProgress", text, bad);
                        }
                    };
                    String err = Updater.installPet(Main.this,
                            id == null ? "" : id, url == null ? "" : url,
                            sha256 == null ? "" : sha256, cb);
                    jsCall2("onPetInstalled", err == null ? id : (id + " · " + err),
                            err != null);
                }
            }, "ovdash-petinstall").start();
        }

        /** 下载并安装一个主题 zip（异步）：进度 onThemeProgress，结果 onThemeInstalled。 */
        @JavascriptInterface
        public void themeInstall(final String id, final String url, final String sha256) {
            new Thread(new Runnable() {
                @Override public void run() {
                    Updater.Cb cb = new Updater.Cb() {
                        @Override public void on(String text, boolean bad) {
                            jsCall2("onThemeProgress", text, bad);
                        }
                    };
                    String err = Updater.installTheme(Main.this,
                            id == null ? "" : id, url == null ? "" : url,
                            sha256 == null ? "" : sha256, cb);
                    jsCall2("onThemeInstalled", err == null ? id : (id + " · " + err),
                            err != null);
                }
            }, "ovdash-themeinstall").start();
        }

        /** 主题目录 themes/<id>；id 非法（带斜杠/..）或不存在返回 null */
        private File themeDir(String id) {
            if (id == null || id.isEmpty() || id.indexOf('/') >= 0 || id.indexOf('\\') >= 0
                    || id.startsWith(".") || id.contains("..")) {
                return null;
            }
            File d = new File(new File(Paths.backupDir(), "themes"), id);
            return d.isDirectory() ? d : null;
        }

        /** 读 themes/<id>/manifest.json；没有或坏了返回 null（不算主题） */
        private JSONObject themeManifest(File d) {
            File mf = new File(d, "manifest.json");
            if (!mf.isFile()) return null;
            try {
                JSONObject m = new JSONObject(readText(mf));
                return m.length() > 0 ? m : null;
            } catch (Throwable t) {
                Log.e(TAG, "manifest bad " + mf + ": " + t);
                return null;
            }
        }

        /** 预览图相对路径列表：preview 支持 "a.png" / ["a.png","b.png"] / {"main":"a.png"} */
        private JSONArray themePreviews(File d, JSONObject m) {
            JSONArray out = new JSONArray();
            Object pv = m.opt("preview");
            List<String> rel = new ArrayList<String>();
            if (pv instanceof String) {
                rel.add((String) pv);
            } else if (pv instanceof JSONArray) {
                JSONArray a = (JSONArray) pv;
                for (int i = 0; i < a.length(); i++) {
                    String s = a.optString(i, "");
                    if (!s.isEmpty()) rel.add(s);
                }
            } else if (pv instanceof JSONObject) {
                JSONObject o = (JSONObject) pv;
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String s = o.optString(it.next(), "");
                    if (!s.isEmpty()) rel.add(s);
                }
            }
            for (int i = 0; i < rel.size(); i++) {
                String s = rel.get(i);
                if (inside(d, s) && new File(d, s).isFile()) out.put(s);
            }
            return out;
        }

        /** 相对路径是否落在主题目录内（不许绝对路径、不许 ..） */
        private boolean inside(File dir, String rel) {
            try {
                if (rel == null || rel.isEmpty() || rel.startsWith("/")) return false;
                String root = dir.getCanonicalPath() + File.separator;
                return new File(dir, rel).getCanonicalPath().startsWith(root);
            } catch (Throwable t) {
                return false;
            }
        }

        /**
         * 用原生输入框收数字。车机自带输入法（com.zone.hmi.ime.mainscreen）在 WebView
         * 的 input 上会 ANR，换成原生 EditText 的 InputConnection 就正常。
         */
        @JavascriptInterface
        public void inputNumber(final String title, final String value, final String cb) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    final EditText et = new EditText(Main.this);
                    et.setInputType(InputType.TYPE_CLASS_NUMBER);
                    et.setText(value == null ? "" : value);
                    et.setSelection(et.getText().length());
                    new AlertDialog.Builder(Main.this)
                            .setTitle(title)
                            .setView(et)
                            .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    jsCall(cb, et.getText().toString());
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                }
            });
        }

        /** 关闭设置页：finish 掉 Activity，浮层由 onPause 的 ping 叫回来。 */
        @JavascriptInterface
        public void close() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            });
        }

        /** 备份：只备份配置和行程库 → Download/ov.dash；库用一致性快照，不拷正在写的文件。 */
        @JavascriptInterface
        public String backupAll() {
            try {
                File src = Paths.root(Main.this);
                File dst = Paths.backupDir();
                if (!dst.exists() && !dst.mkdirs()) {
                    return "建目录失败: " + dst;
                }
                int n = 0;
                File cfgSrc = new File(src, "config.json");
                if (cfgSrc.exists()) {
                    Paths.copyFile(cfgSrc, new File(dst, "config.json"));
                    n++;
                }
                TripStore ts = DashService.trips();
                if (ts != null && ts.isOpen()) {
                    File snap = new File(getCacheDir(), "backup-snap.db");
                    if (ts.snapshot(snap) && snap.length() > 0) {
                        Paths.copyFile(snap, new File(dst, "ovdash.db"));
                        n++;
                    }
                    snap.delete();
                }
                Log.e(TAG, "backup -> " + dst + " (" + n + " files)");
                return n > 0 ? "" : "没找到 config.json / 行程库";
            } catch (Throwable t) {
                Log.e(TAG, "backup fail: " + t);
                return String.valueOf(t);
            }
        }

        /** 导入：Download/ov.dash 的 config.json + ovdash.db → 数据目录；先关库，导完广播全量重载。 */
        @JavascriptInterface
        public String importAll() {
            try {
                File src = Paths.backupDir();
                if (!src.exists()) {
                    return "没有备份目录: " + src;
                }
                File cfgSrc = new File(src, "config.json");
                File dbSrc = new File(src, "ovdash.db");
                if (!cfgSrc.exists() && !dbSrc.exists()) {
                    return "备份里没有 config.json / ovdash.db";
                }
                TripStore ts = DashService.trips();
                if (ts != null) {
                    ts.close();                             /* 必须先关，否则句柄还指着旧文件 */
                }
                File dst = Paths.root(Main.this);
                int n = 0;
                if (cfgSrc.exists()) {
                    Paths.copyFile(cfgSrc, new File(dst, "config.json"));
                    n++;
                }
                if (dbSrc.exists()) {
                    /* 旧库残留的 -wal/-shm/-journal 会跟导进来的库打架，先清掉 */
                    new File(dst, "ovdash.db-wal").delete();
                    new File(dst, "ovdash.db-shm").delete();
                    new File(dst, "ovdash.db-journal").delete();
                    Paths.copyFile(dbSrc, new File(dst, "ovdash.db"));
                    n++;
                }
                /* 重启服务：配置和 keys.txt 只有 onCreate 会读，reload 不够 */
                sendBroadcast(new Intent(DashService.ACTION_RESTART).setPackage(getPackageName()));
                Log.e(TAG, "import <- " + src + " (" + n + " files)");
                return "";
            } catch (Throwable t) {
                Log.e(TAG, "import fail: " + t);
                return String.valueOf(t);
            }
        }

        /** 只读刷新权限状态（不修），设置页打开时用。 */
        @JavascriptInterface
        public void permRefresh() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String st = Perms.readOnly(Main.this);
                        /* 静默刷新：只更新行内状态，不弹 toast */
                        jsCall2("onPermsSilent", st, !Perms.ok());
                    } catch (Throwable t) {
                        jsCall2("onPerms", "自检异常", true);
                    }
                }
            }, "ovdash-permrefresh").start();
        }

        /** 权限自检的当前状态，给设置页刷新用。 */
        @JavascriptInterface
        public String permState() {
            return Perms.state();
        }

        /** 一键修复权限，结果异步回调到 onPerms()。 */
        @JavascriptInterface
        public void fixPerms() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String fixed = Perms.checkAndFix(Main.this);
                        String st = Perms.state();
                        boolean ok = "全部正常".equals(st);
                        String msg;
                        if (!ok) {
                            msg = st;                       /* 仍缺：xxx */
                        } else if (fixed.isEmpty()) {
                            msg = "权限已就绪";
                        } else {
                            msg = "已修复：" + fixed.trim();
                        }
                        jsCall2("onPerms", msg, !ok);
                    } catch (Throwable t) {
                        Log.e(TAG, "fixPerms fail: " + t);
                        jsCall2("onPerms", "修复失败", true);
                    }
                }
            }, "ovdash-fixperms").start();
        }

        /** 关于页「ADB服务」开关的动作：开 → Adb.ensure（按车型把 adb 弄起来）；
         *  关 → MG4X 走工程模式 setAdbStatus(0)（USB 切回主机、U 盘回来），MG4 用 setTcp(false)。 */
        @JavascriptInterface
        public void setAdb(final boolean on) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    if (!on) {
                        boolean ok;
                        if ("MG4X".equals(DeviceId.type())) {
                            ok = EngAdb.disable(Main.this);
                        } else {
                            ok = AdbShell.setTcp(false);
                        }
                        jsCall2("onAdb", ok ? "ADB 已关闭" : "关闭 ADB 失败", !ok);
                        return;
                    }
                    boolean ok = Adb.ensure(Main.this, 10000);
                    jsCall2("onAdb", ok ? "ADB 已连通" : "ADB 不可用", !ok);
                }
            }, "ovdash-adbtoggle").start();
        }

        /** 原生确认框（WebView 的 window.confirm 用不了）：确定 → window.<cb>("1")，取消 "0"。 */
        @JavascriptInterface
        public void confirm(final String title, final String msg, final String cb) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    new AlertDialog.Builder(Main.this)
                            .setTitle(title)
                            .setMessage(msg)
                            .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    jsCall(cb, "1");
                                }
                            })
                            .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    jsCall(cb, "0");
                                }
                            })
                            .show();
                }
            });
        }

        /** 当前 adbd TCP 状态。 */
        @JavascriptInterface
        public boolean adbOn() {
            return AdbShell.reachable();
        }

        /** 点版本号：检查并安装新版本。 */
        @JavascriptInterface
        public void checkUpdate() {
            Updater.check(Main.this, new Updater.Cb() {
                @Override
                public void on(String text, boolean bad) {
                    jsCall2("onUpdate", text, bad);
                }
            });
        }

        /** 下载安装车机控制组件（CarCmd，可选增强）。 */
        @JavascriptInterface
        public void installCarCmd() {
            Updater.installCarCmd(Main.this, new Updater.Cb() {
                @Override
                public void on(String text, boolean bad) {
                    jsCall2("onCarCmdInstall", text, bad);
                }
            });
        }

        /** 车机控制组件状态（JSON：installed/version/running）。 */
        @JavascriptInterface
        public String carcmdStatus() {
            return ov.dash.HttpFeed.carcmdStatusJson(Main.this);
        }

        /** 下载 Live2D 支持包（3 个 js + mark 模型）到 live2d/。 */
        @JavascriptInterface
        public void installLive2D() {
            Updater.installLive2D(Main.this, new Updater.Cb() {
                @Override
                public void on(String text, boolean bad) {
                    jsCall2("onLive2DInstall", text, bad);
                }
            });
        }

        /** Live2D 运行时状态（JSON：ready）。 */
        @JavascriptInterface
        public String live2dStatus() {
            return Updater.live2dStatus();
        }

        /** 统一命令桥（语义同 /run）：open=<pkg>、refreshLauncher=1 等固定命令。 */
        @JavascriptInterface
        public String run(String form) {
            try {
                return HttpFeed.runCmd(Main.this, form, true);
            } catch (Throwable t) {
                Log.e(TAG, "run fail: " + t);
                return "{\"ok\":false,\"reason\":\"" + t + "\"}";
            }
        }

        /** 更多应用：查询已安装版本（JSON：installed/version）。 */
        @JavascriptInterface
        public String moreAppStatus(String pkg) {
            return Updater.moreAppStatus(Main.this, pkg);
        }

        /** 更多应用：下载 APK，按 versionCode 比对后安装，回调 window.onMoreAppInstall。 */
        @JavascriptInterface
        public void moreAppInstall(final String pkg, final String url, final String name) {
            Updater.moreAppInstall(Main.this, pkg, url, name, new Updater.Cb() {
                @Override
                public void on(String text, boolean bad) {
                    jsCall2("onMoreAppInstall", text, bad);
                }
            });
        }

        /** 从 zip 导入模型（异步）：解到 live2d/model/<zip 名>/，
         *  完成后回调 window.onLive2DImport(modelJsonPath, bad)。不阻塞 WebView。 */
        @JavascriptInterface
        public void live2dImportZip(final String zipPath) {
            new Thread(new Runnable() {
                @Override public void run() {
                    String r = "";
                    try { r = Updater.importModelZip(zipPath); } catch (Throwable t) { r = ""; }
                    boolean bad = r == null || r.isEmpty();
                    jsCall2("onLive2DImport", bad ? "" : r, bad);
                }
            }, "ovdash-l2dimport").start();
        }

        /** 设定/清除当前模型（空串=清除），写 config.json 后热更新。 */
        @JavascriptInterface
        public String live2dSet(String path) {
            try {
                File f = new File(Paths.root(Main.this), "config.json");
                Config c = Config.load(f);
                c.live2d = path == null ? "" : path;
                c.save(f);
                /* 只热更新 cfg.live2d（light），页面 onData 里 l2d 变化由 pet.js 自己热切，别重建 WebView */
                sendBroadcast(new Intent(DashService.ACTION_CONFIG).setPackage(getPackageName()));
                return "";
            } catch (Throwable t) {
                return String.valueOf(t);
            }
        }

        /** 行程列表分页。 */
        @JavascriptInterface
        public String trips(int page, int size) {
            TripStore ts = DashService.trips();
            return ts == null ? "{\"total\":0,\"rows\":[]}" : ts.trips(page, size);
        }

        /** 单段详情 + 曲线点。step 是降采样秒数。 */
        @JavascriptInterface
        public String tripDetail(long id, int step) {
            TripStore ts = DashService.trips();
            return ts == null ? "{}" : ts.detail(id, step);
        }

        /** 按日聚合。 */
        @JavascriptInterface
        public String tripStats(int days) {
            TripStore ts = DashService.trips();
            return ts == null ? "{\"rows\":[]}" : ts.stats(days);
        }

        /** 单日详情 + 全天曲线点。 */
        @JavascriptInterface
        public String tripDay(int day, int step) {
            TripStore ts = DashService.trips();
            return ts == null ? "{}" : ts.dayDetail(day, step);
        }

        /** 单日轨迹点（经纬度 ×1e7，已抽样）。 */
        @JavascriptInterface
        public String tripTrack(int day, int maxPts) {
            TripStore ts = DashService.trips();
            return ts == null ? "{\"points\":[]}" : ts.track(day, maxPts);
        }

        /**
         * 写配置并通知服务。返回空串表示成功，否则是错误信息。
         * full=true 重建所有屏（改了显示模式/页面）；false 只热更新标量（刷新周期/端口）。
         */
        @JavascriptInterface
        public String save(String json, boolean full) {
            try {
                File f = new File(Paths.root(Main.this), "config.json");
                Config.parse(new JSONObject(json)).save(f);
                String act = full ? DashService.ACTION_RELOAD : DashService.ACTION_CONFIG;
                sendBroadcast(new Intent(act).setPackage(getPackageName()));
                Log.e(TAG, "settings saved (" + (full ? "full" : "light") + ") -> " + f);
                return "";
            } catch (Throwable t) {
                Log.e(TAG, "settings save fail: " + t);
                return String.valueOf(t);
            }
        }
    }

    /** 小文本文件全读（manifest.json 这类），读不到返回空串。 */
    private static String readText(File f) {
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(buf);
            in.close();
            return new String(buf, 0, Math.max(n, 0), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private String readConfigText() {
        File f = new File(Paths.root(this), "config.json");
        if (!f.exists()) {
            Config.defaults().save(f);
        }
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(buf);
            in.close();
            return new String(buf, 0, Math.max(n, 0), "UTF-8");
        } catch (Throwable t) {
            return "{}";
        }
    }

    /** Download + U 盘里的文件，按目录分组。acceptCsv 扩展名白名单，空=不过滤；
     *  baseDir 非空时只扫那个目录；maxDepth 空=2（不钻到 Download/ov.dash/themes/<id>/ 那层）。 */
    private String fileJson(String acceptCsv, String baseDir, String maxDepthStr) {
        final String[] exts = parseExts(acceptCsv);
        int depth = 2;
        try {
            if (maxDepthStr != null && !maxDepthStr.trim().isEmpty()) {
                depth = Integer.parseInt(maxDepthStr.trim());
            }
        } catch (Throwable ignore) { }
        if (depth < 0) depth = 0;
        File[] dirs = (baseDir != null && !baseDir.isEmpty())
                ? new File[]{new File(baseDir)} : Paths.scanDirs(this);
        JSONArray arr = new JSONArray();
        for (File dir : dirs) {
            List<File> found = new ArrayList<>();
            collectFiles(dir, found, depth, exts);
            Collections.sort(found, new Comparator<File>() {
                @Override public int compare(File a, File b) {
                    return a.getAbsolutePath().compareTo(b.getAbsolutePath());
                }
            });
            String base = dir.getAbsolutePath();
            for (File f : found) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", f.getAbsolutePath());
                    o.put("name", f.getAbsolutePath().substring(base.length() + 1));
                    o.put("dir", Paths.label(this, dir));
                    o.put("size", f.length());
                    arr.put(o);
                } catch (Throwable ignore) {}
            }
        }
        return arr.toString();
    }

    /** acceptCsv → 小写扩展名数组（".wav,.mp3"）；空或空串返回 null 表示不过滤。 */
    private static String[] parseExts(String acceptCsv) {
        if (acceptCsv == null) return null;
        String[] raw = acceptCsv.split(",");
        List<String> out = new ArrayList<>();
        for (String x : raw) {
            String e = x.trim().toLowerCase();
            if (e.isEmpty()) continue;
            if (e.charAt(0) != '.') e = "." + e;
            out.add(e);
        }
        return out.isEmpty() ? null : out.toArray(new String[0]);
    }

    /** 递归收文件，最多 maxDepth 层、封顶 300。exts=null 不过滤扩展名。 */
    private void collectFiles(File dir, List<File> out, int maxDepth, String[] exts) {
        if (dir == null || !dir.isDirectory() || out.size() >= 300) return;
        File[] fs;
        try { fs = dir.listFiles(); } catch (Throwable t) { return; }
        if (fs == null) return;
        for (File f : fs) {
            if (out.size() >= 300) return;
            String name = f.getName();
            if (name.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (maxDepth > 0) collectFiles(f, out, maxDepth - 1, exts);
            } else if (exts == null) {
                out.add(f);
            } else {
                String n = name.toLowerCase();
                for (String e : exts) {
                    if (n.endsWith(e)) { out.add(f); break; }
                }
            }
        }
    }

    /**
     * 手机能访问到的局域网 IP。车机内部有一堆 172.31.x 的 eth/vlan 网卡（车载以太网），
     * 先枚举到就会拿到那些地址，所以必须优先挑 wlan，否则显示的地址手机根本连不上。
     */
    /** 调页面里的全局函数，参数按 JSON 字符串转义。 */
    private void jsCall(String fn, String arg) {
        if (web == null || fn == null || fn.isEmpty()) {
            return;
        }
        try {
            web.evaluateJavascript("window." + fn + "&&window." + fn + "("
                    + JSONObject.quote(arg) + ")", null);
        } catch (Throwable t) {
            Log.e(TAG, "jsCall fail: " + t);
        }
    }

    /**
     * 带一个布尔参数的 JS 回调，用来区分成功/失败样式。
     * 升级流程在后台线程跑，而 WebView 只能在主线程调，所以这里必须切回去。
     */
    private void jsCall2(final String fn, final String text, final boolean bad) {
        if (fn == null || fn.isEmpty()) {
            return;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web == null) {
                    return;
                }
                try {
                    web.evaluateJavascript("window." + fn + "&&window." + fn + "("
                            + JSONObject.quote(text) + "," + bad + ")", null);
                } catch (Throwable t) {
                    Log.e(TAG, "jsCall2 fail: " + t);
                }
            }
        });
    }

    private String localIp() {
        String other = null;
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String ip = firstV4(ni);
                if (ip == null) {
                    continue;
                }
                String n = ni.getName().toLowerCase();
                if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")) {
                    return ip;
                }
                if (other == null && !internalNic(n)) {
                    other = ip;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "localIp fail: " + t);
        }
        return other == null ? "" : other;
    }

    private static String firstV4(NetworkInterface ni) {
        Enumeration<InetAddress> addrs = ni.getInetAddresses();
        while (addrs.hasMoreElements()) {
            InetAddress a = addrs.nextElement();
            if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                return a.getHostAddress();
            }
        }
        return null;
    }

    /** 车机内部网卡 / 蜂窝：不作为对外地址展示。 */
    private static boolean internalNic(String n) {
        return n.startsWith("eth") || n.startsWith("vlan") || n.startsWith("rmnet")
                || n.startsWith("ccmni") || n.startsWith("pdp") || n.startsWith("wwan")
                || n.startsWith("clat") || n.startsWith("sit") || n.startsWith("tun")
                || n.startsWith("dummy");
    }

    private boolean a11yOn() {
        try {
            String s = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (s == null) {
                return false;
            }
            // 系统里存的是短名 ov.dash/.TopWatcher，dumpsys 才展开成全名
            String full = getPackageName() + "/" + TopWatcher.class.getName();
            String brief = getPackageName() + "/." + TopWatcher.class.getSimpleName();
            return s.contains(full) || s.contains(brief);
        } catch (Throwable t) {
            return false;
        }
    }
}
