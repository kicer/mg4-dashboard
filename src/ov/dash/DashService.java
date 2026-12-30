package ov.dash;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;

/**
 * 副屏 HUD 服务（多屏 WebView 版）。
 *
 * 每个 enabled 的 screen 对应一个独立 WebView（View 不能跨窗口，必须一屏一实例）。
 * HTML 用 file:// 加载，同目录下的图片/CSS/JS 走相对路径即可。
 *
 * 文件布局（根目录 = Android/media/ov.dash/，公共可见，adb push 无需 chmod）:
 *   config.json       全局配置
 *   ui-cluster.html   仪表屏 UI
 *   ui-main.html      中控 UI
 *   ...               任意 png/css/js，相对路径引用
 * 页面也可以写绝对路径（以 / 开头），但 app 读不到时会白屏。
 */
public class DashService extends Service {

    private static final String TAG = "OVDASH";
    static final String ACTION_STOP = "ov.dash.stop";
    static final String ACTION_RELOAD = "ov.dash.reload";
    /** 轻量重载：只更新标量配置（refresh / topCheckMs / http），不重建 WebView。 */
    static final String ACTION_CONFIG = "ov.dash.config";
    /** 整个服务重启：导入备份后用，让 keys.txt 也重新加载。 */
    static final String ACTION_RESTART = "ov.dash.restart";
    /** 手动触发自升级检查（调试用，adb 广播即可）。 */
    static final String ACTION_UPDATE = "ov.dash.update";
    /** 验证内置 adb 客户端能不能连上本机 adbd。 */
    static final String ACTION_ADBTEST = "ov.dash.adbtest";
    /** 用内置 adb 装一次 /sdcard/Download/ovdash.apk（调试用）。 */
    static final String ACTION_ADBINSTALL = "ov.dash.adbinstall";
    static final String ACTION_PROBE = "ov.dash.probe";
    static final String ACTION_SCAN = "ov.dash.scan";
    static final String ACTION_TOP = "ov.dash.top";
    static final String ACTION_MC = "ov.dash.mc";
    static final String ACTION_JSON = "ov.dash.json";
    static final String ACTION_MEDIA = "ov.dash.media";
    /** 设置页开合时自己发，让主屏浮层立刻让开/回来。 */
    static final String ACTION_CHECK = "ov.dash.check";
    private static final long WATCHDOG_MS = 120_000L;
    private static final int TYPE_OVERLAY = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;

    /** 主线程：只负责 WebView 操作。 */
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 后台线程：负责 binder 采集，避免阻塞 UI。 */
    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Signals signals = Signals.create();
    private final List<ScreenCtx> screens = new ArrayList<>();

    private Config cfg = Config.defaults();
    /** 实例引用：HttpFeed 这类外部需要只读取配置（比如 installer 包名）。 */
    private static DashService svc;
    private File baseDir;
    private File cfgFile;
    private FileObserver observer;
    private boolean pumping;
    private int tick;
    /** 跨线程可见：主线程写，采集线程读，避免直接读 screens 列表。 */
    private volatile boolean active;
    /** 已注册「等 display 出现」的屏，避免重复注册 DisplayListener。 */
    private final Set<Integer> waiting = new HashSet<>();

    /** 只读 HTTP 接口；null = 未开或启动失败。 */
    private HttpFeed http;
    private int httpRunningPort = -1;   /* 当前 HTTP 实际监听的端口，-1=未运行 */
    /** 行程库；null = 没开或打开失败（U 盘未插时不降级）。 */
    private static TripStore tripStore;
    /** 最近一次采集的原始对象，喂行程库用，避免每秒钟重新解析一遍 JSON。 */
    private JSONObject lastObj;
    /** 上一次看到的档位，变化时打日志，方便实测编码。 */
    private int lastGear = -999;
    /** 换挡语音事件：独立的上一帧状态（跟行程库的 lastGear 分开，tripStore 关了也要播报） */
    private int lastEvGear = -999;
    private boolean lastEvHold = false;
    private int lastEvTurn = 0;   /* 转向灯上一帧：PILOT_DIRCN_IND_LAMP_STS 0关/1左/2右 */
    /** 最近一次采集结果，采集线程写、HTTP 线程读。 */
    private volatile String lastJson;

    /** 一块屏一个 WebView。 */
    private static final class ScreenCtx {
        Config.Screen cfg;
        String slotName;
        Display disp;
        WebView web;
        WindowManager wm;
        WindowManager.LayoutParams lp;
        boolean attached;
    }

    /** 后台线程执行：采集完把 JSON 丢回主线程分发。 */
    private final Runnable loop = new Runnable() {
        @Override
        public void run() {
            final String json = collectJson();
            if (json != null) {
                lastJson = json;
                feedTrip();
                checkEvent(lastObj);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        distribute(json);
                    }
                });
            }
            getSharedPreferences(Watchdog.PREF, MODE_PRIVATE).edit()
                    .putLong(Watchdog.KEY_HB, System.currentTimeMillis()).apply();
            if (bgHandler != null) {
                bgHandler.postDelayed(this, Math.max(500, cfg.refresh));
            }
        }
    };

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (ACTION_STOP.equals(a)) {
                stopSelf();
            } else if (ACTION_RELOAD.equals(a)) {
                reloadAll();
            } else if (ACTION_CONFIG.equals(a)) {
                applyConfigLight();
            } else if (ACTION_RESTART.equals(a)) {
                restartSelf();
            } else if (ACTION_UPDATE.equals(a)) {
                Updater.check(DashService.this, null);
            } else if (ACTION_ADBINSTALL.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        Updater.installFile(DashService.this,
                                new File("/sdcard/Download/ovdash.apk"), "1.0.28",
                                true, cfg == null ? null : cfg.installInstaller);
                    }
                }, "ovdash-adbinstall").start();
            } else if (ACTION_ADBTEST.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String r1 = AdbShell.exec(DashService.this,
                                    "appops get ov.dash GET_USAGE_STATS", 8000);
                            Log.e(TAG, "adbtest single -> [" + r1.trim() + "]");
                            String r2 = AdbShell.exec(DashService.this,
                                    "settings get secure enabled_accessibility_services", 8000);
                            Log.e(TAG, "adbtest settings -> [" + r2.trim() + "]");
                        } catch (Throwable e) {
                            Log.e(TAG, "adbtest fail: " + e);
                        }
                    }
                }, "ovdash-adbtest").start();
            } else if (ACTION_CHECK.equals(a)) {
                handler.post(topChecker);
            } else if (ACTION_PROBE.equals(a)) {
                // binder 扫描不能跑主线程
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        signals.probePool(getPackageName());
                    }
                }).start();
            } else if (ACTION_SCAN.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        doScan();
                    }
                }).start();
            } else if (ACTION_TOP.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        probeTop();
                    }
                }).start();
            } else if (ACTION_MC.equals(a)) {
                MediaCenterReader.init(DashService.this);
                MediaCenterReader.refresh();
            } else if (ACTION_JSON.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            android.location.LocationManager lm =
                                    (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
                            Log.e(TAG, "json: " + signals.collect(lm, DashService.this));
                        } catch (Throwable t) {
                            Log.e(TAG, "json fail: " + t);
                        }
                    }
                }).start();
            } else if (ACTION_MEDIA.equals(a)) {
                Log.e(TAG, "media: title=" + MediaCenterReader.title
                        + " | artist=" + MediaCenterReader.artist
                        + " | album=" + MediaCenterReader.album
                        + " | src=" + MediaCenterReader.kind
                        + " | playing=" + MediaListener.playing
                        + " | appWindow=" + TopWatcher.hasAppWindow
                        + " | appPkg=" + TopWatcher.topAppPkg
                        + " || onDesktop=" + isOnDesktop()
                        + " | fgApp=" + currentTop()
                        + " | pushCount=" + Signals.pushCount.get());
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        svc = this;
        startForeground(1, notif());

        baseDir = pickBaseDir();
        cfgFile = new File(baseDir, "config.json");
        cfg = Config.load(cfgFile);
        Log.e(TAG, "config loaded: refresh=" + cfg.refresh + " screens=" + cfg.screens.size());

        copyMissingAssets();
        /* 权限自检：立即在后台跑（不等 5s）。修完若有改动那么在首次安装场景重建浮层，
           确认 adb 可达后拉起媒体重置线程（媒体要 adb）。 */
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    bootPerm = "perm";
                    String fixed = Perms.checkAndFix(DashService.this);
                    /* 首次安装时权限是后补的：启动阶段 addView 已经失败过，
                       补完必须重建一次，否则浮层永远不出现 */
                    if (fixed != null && !fixed.isEmpty()) {
                        Log.e(TAG, "perms fixed, rebuild screens");
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                reloadAll();
                            }
                        });
                    }
                    /* adb 只在要用的时候才开：上面 checkAndFix 缺权限时已 ensure 过；
                       这里只有开了「音乐卡片置顶 / 生态互联置顶」才需要（要 am force-stop） */
                    if (!AdbShell.reachable() && (cfg.mediaCenterReset || cfg.carlinkReset)) {
                        Adb.ensure(DashService.this, 10000);
                    }
                    if (!AdbShell.reachable()) {
                        bootPerm = "fail:adb";
                        return;                     // 没 adb：媒体重置也无法做
                    }
                    bootPerm = "done";
                    /* 媒体重置依赖 adb，等权限自检确认真 adb 后再起（避免抢通道/白等超时） */
                    resetMediaOnce();
                    resetCarlinkOnce();
                } catch (Throwable t) {
                    Log.e(TAG, "perms thread fail: " + t);
                    bootPerm = "fail:" + t;
                }
            }
        }, "ovdash-perms").start();

        /* 总检查：5s 后（权限早已修完、系统有足够时间 bind 无障碍），
           只复查权限和无障碍；媒体不在这里管（它自己的线程负责）。 */
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        /* 无障碍：已启用但没绑上（重装后 crashed 残留）→ toggle 重绑 */
                        bootA11y = "a11y";
                        Perms.fixA11y(DashService.this);
                        bootA11y = TopWatcher.connected ? "done" : "fail:a11y";
                        /* 重绑成功后刷一次状态：checkAndFix 那会儿无障碍还没绑上，
                           state 会停在「仍缺：无障碍」，/health 的 perm 就一直是 false */
                        Perms.readOnly(DashService.this);
                        Log.e(TAG, "boot: perm=" + bootPerm + " a11y=" + bootA11y
                                + " media=" + bootMedia);
                    }
                }, "ovdash-postcheck").start();
            }
        }, 5000);
        /* pm install 会先杀掉本进程再继续装，所以结果日志要等它写完再读 */
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                Updater.checkPending(DashService.this);
            }
        }, 20000);
        boolean ok = signals.bind(getPackageName());
        Log.e(TAG, "signals bind=" + ok);
        signals.loadExtra(baseDir);
        signals.flagHook = flagHook;   /* 推送钩子：订阅一到就推页面事件 */
        if (ok) {
            // 订阅 + 首次填充都放后台：几百个 key 全量读一遍要几秒
            new Thread(new Runnable() {
                @Override
                public void run() {
                    Log.e(TAG, "subscribe=" + signals.subscribeAll());
                    signals.primeCache();
                }
            }, "ovdash-subscribe").start();
        }
        // 媒体中心 bind 放在这里发起，不依赖无障碍/通知监听是否连上
        MediaCenterReader.init(this);
        // 提前把 DataManager 连上，设置页打开时就能直接读值
        HttpFeed.dmWarmUp();
        // 方向盘自定义键监听
        SteerKey.init(this);
        SteerKey.apply(cfg.steerEnabled, cfg.steerKeys);
        /* 按键回调在 binder 线程，切主线程再推 JS */
        SteerKey.onKey = new SteerKey.KeyCb() {
            @Override
            public void onKey(final int keyCode, final int type) {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cfg.pilotEnabled) PilotView.onKey(DashService.this, keyCode, type, cfg.pilotLanes, cfg.pilotLaneColor, cfg.pilotLaneType);
                        pushSteerKey(keyCode, type);
                    }
                });
            }
        };
        /* 歌词回调在 binder 线程，切回主线程再推 JS */
        MediaCenterReader.onLyricReady = new Runnable() {
            @Override
            public void run() {
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        pushLyric();
                    }
                });
            }
        };
        // 无障碍事件到达时直接触发一次检查，不再靠定时轮询
        TopWatcher.onChange = new Runnable() {
            @Override
            public void run() {
                handler.post(topChecker);
            }
        };

        startWatchdog();
        startObserver();
        buildScreens();
        startHttp();
        startTripStore();
        registerReceiver(rx, filter());

        bgThread = new HandlerThread("ovdash-collect");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
        bgHandler.post(loop);
        Log.e(TAG, "service ready dir=" + baseDir);
        /* 非智驾领航：开机后把 pilotview 的副屏 ClusterSR 拉到后台 */
        if (cfg.pilotEnabled) PilotView.boot(this, cfg.pilotLanes, cfg.pilotLaneColor, cfg.pilotLaneType);
        /* 无障碍连上前先跑一次判定：reboot 后没有事件时 topChecker 不会被执行，
           主屏浮层停在初始隐藏态，直到第一次事件才被拉起。 */
        handler.post(topChecker);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (svc == this) {
            svc = null;
        }
        handler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(rx);
        } catch (Throwable ignore) {
            // 未注册
        }
        if (observer != null) {
            observer.stopWatching();
        }
        /* 服务停了：倒车中开始的车外喇叭循环要停，否则没人再喊停 */
        HttpFeed.hornStopCarCmd();
        destroyAll();
        if (http != null) {
            http.stop();
            http = null;
        }
        if (tripStore != null) {
            tripStore.close();
            tripStore = null;
        }
        if (bgHandler != null) {
            bgHandler.removeCallbacksAndMessages(null);
        }
        if (bgThread != null) {
            bgThread.quitSafely();
        }
        super.onDestroy();
        Log.e(TAG, "destroyed");
    }

    private IntentFilter filter() {
        IntentFilter f = new IntentFilter(ACTION_STOP);
        f.addAction(ACTION_RELOAD);
        f.addAction(ACTION_CONFIG);
        f.addAction(ACTION_RESTART);
        f.addAction(ACTION_UPDATE);
        f.addAction(ACTION_ADBTEST);
        f.addAction(ACTION_ADBINSTALL);
        f.addAction(ACTION_PROBE);
        f.addAction(ACTION_SCAN);
        f.addAction(ACTION_TOP);
        f.addAction(ACTION_MC);
        f.addAction(ACTION_JSON);
        f.addAction(ACTION_MEDIA);
        f.addAction(ACTION_CHECK);
        return f;
    }

    // ---------------- 多屏管理 ----------------

    private void buildScreens() {
        destroyAll();
        for (Config.Screen s : cfg.screens) {
            if (!s.enabled) {
                Log.e(TAG, "screen disabled: display=" + s.display);
                continue;
            }
            createScreen(s);
        }
        active = !screens.isEmpty();
        Log.e(TAG, "active screens=" + screens.size() + " active=" + active);
        handler.removeCallbacks(topChecker);
        if (active && needTopCheck()) {
            handler.post(topChecker);
        }
    }

    private void createScreen(final Config.Screen s) {
        final DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        Display d = dm.getDisplay(s.display);
        if (d == null) {
            // 同一块屏只注册一次，否则热重载会堆积多个 listener，副屏一出现就叠出多个 WebView
            if (!waiting.add(s.display)) {
                Log.e(TAG, "display " + s.display + " not ready, already waiting");
                return;
            }
            Log.e(TAG, "display " + s.display + " not ready, waiting");
            dm.registerDisplayListener(new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int id) {
                    if (id == s.display) {
                        waiting.remove(s.display);
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                createScreen(s);
                            }
                        });
                    }
                }

                @Override
                public void onDisplayRemoved(int id) {
                    Log.e(TAG, "display removed " + id);
                }

                @Override
                public void onDisplayChanged(int id) {
                    // no-op
                }
            }, handler);
            return;
        }

        ScreenCtx c = new ScreenCtx();
        c.cfg = s;
        c.slotName = slotNameOf(s);
        c.disp = d;
        c.lp = makeLp(s);
        buildWeb(c);
        // onlyOnDesktop 的屏由 topChecker 决定何时挂上去，先加载不显示；
        // top=null（还不知道前台）同 isOnDesktop() 一样按显示，不能因 equals(null) 就不挂
        String top0 = currentTop();
        if (!s.onlyOnDesktop || top0 == null || s.launcherPkg.equals(top0)) {
            try {
                c.wm.addView(c.web, c.lp);
                c.attached = true;
            } catch (Throwable t) {
                Log.e(TAG, "addView fail display=" + s.display + ": " + t);
                c.web.destroy();
                c.web = null;
                return;
            }
        }
        screens.add(c);
        // 副屏可能晚于 buildScreens 就绪，这里必须同步一次，否则采集被 active 短路
        active = !screens.isEmpty();
        Log.e(TAG, "screen created display=" + s.display + " html=" + s.html + " attached=" + c.attached);
    }

    /** config 里的 name，没写就用 html 文件名去后缀。 */
    private static String slotNameOf(Config.Screen s) {
        if (s.name != null && !s.name.isEmpty()) {
            return s.name;
        }
        String h = s.html == null ? "" : s.html;
        int p = h.lastIndexOf('.');
        return p > 0 ? h.substring(0, p) : h;
    }

    private WindowManager.LayoutParams makeLp(Config.Screen s) {
        int height = s.height;
        int y = 0;
        /* 触摸支持开启时，主屏浮层裁到「状态栏下沿 ~ 信息窗底」这一段：
         * 上下都让给系统（状态栏 / 桌面卡片），只有内容带吃触摸，其余穿透。
         * 74 / 700 是按 1920 宽屏标定的物理 px（1 设计单位=1.5 物理）；
         * 2560 屏上同样 700 物理只覆盖 350 设计单位，会把信息栏裁掉，所以按屏宽等比缩放。 */
        if (cfg.overlayClickable && s.display == 0) {
            float k = 1f;
            try {
                Display dd = ((DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplay(s.display);
                DisplayMetrics dm = new DisplayMetrics();
                dd.getRealMetrics(dm);
                k = dm.widthPixels / 1920f;
            } catch (Throwable t) {
                Log.e(TAG, "makeLp width probe fail: " + t);
            }
            y = Math.round(74 * k);        /* 1920 → 74；2560 → 99 */
            height = Math.round(700 * k);  /* 1920 → 700 = 622 CSS；2560 → 933，可见设计高都是 509.5 */
        }
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        /* 触摸支持关闭时才让事件穿透；打开后只有内容带吃触摸 */
        if (!cfg.overlayClickable) {
            flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height > 0 ? height : ViewGroup.LayoutParams.MATCH_PARENT,
                TYPE_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.y = y;
        return lp;
    }

    /** 建一套 WebView（含该 display 的 WindowManager），并开始加载 html。 */
    /** 屏幕页的小桥：dash.run() / dash.uiconfig()，页面不依赖 8090 HTTP。 */
    private final class UiEnv {
        private final ScreenCtx c;

        UiEnv(ScreenCtx c) { this.c = c; }


        /** 快捷按钮动作：POST form 语义同旧 /run，这里直接进分发，不走 HTTP。quiet=true 不播点击音。 */
        @JavascriptInterface
        public String run(String form, boolean quiet) {
            try {
                return HttpFeed.runCmd(DashService.this, form, quiet);
            } catch (Throwable t) {
                Log.e(TAG, "run fail: " + t);
                return "{\"ok\":false,\"reason\":\"" + t + "\"}";
            }
        }

        /** 页面切换模式时调用：决定摇杆键消费（拦截）还是透传。 */
        @JavascriptInterface
        public void setJoystickConsume(boolean on) {
            SteerKey.setJoystickConsume(on);
        }

        /** 通用文件浏览桥：列 Download / U 盘 / SD 卡下的任意文件或目录（逐层，不限扩展名）。
         *  path 为空时返回根目录列表；传入目录返回其内容（name/path/dir/size）。
         *  只允许白名单根目录及其子路径，防止越界到系统目录。 */
        @JavascriptInterface
        public String listFiles(String path) {
            try {
                File[] roots = Paths.browseRoots(DashService.this);
                JSONArray arr = new JSONArray();
                File dir;
                if (path == null || path.isEmpty()) {
                    for (File r : roots) arr.put(fileObj(r, true));
                    return arr.toString();
                }
                dir = new File(path).getCanonicalFile();
                if (!Paths.inBrowseRoots(DashService.this, dir) || !dir.isDirectory()) {
                    return "[]";
                }
                File[] fs = dir.listFiles();
                if (fs == null) return "[]";
                java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
                    @Override public int compare(File a, File b) {
                        if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                        return a.getName().compareToIgnoreCase(b.getName());
                    }
                });
                for (File f : fs) {
                    if (arr.length() >= 300) break;   // 防止目录过大卡死页面
                    arr.put(fileObj(f, f.isDirectory()));
                }
                return arr.toString();
            } catch (Throwable t) {
                Log.e(TAG, "listFiles fail: " + t);
                return "[]";
            }
        }

        private JSONObject fileObj(File f, boolean isDir) {
            JSONObject o = new JSONObject();
            try {
                o.put("name", f.getName());
                o.put("path", f.getAbsolutePath());
                o.put("dir", isDir);
                o.put("size", isDir ? 0 : f.length());
            } catch (Throwable ignore) {}
            return o;
        }

        /** 页面启动登记自定义配置卡片，回当前生效值（JSON）。 */
        @JavascriptInterface
        public String uiconfig(String schemaJson) {
            try {
                JSONObject body = schemaJson == null || schemaJson.isEmpty()
                        ? new JSONObject() : new JSONObject(schemaJson);
                return UiConfig.register(DashService.this, c.slotName, body);
            } catch (Throwable t) {
                Log.e(TAG, "uiconfig fail: " + t);
                return "{\"ok\":false,\"reason\":\"" + t + "\"}";
            }
        }
    }

    private void buildWeb(ScreenCtx c) {
        Context ctx = createDisplayContext(c.disp);
        c.wm = (WindowManager) ctx.getSystemService(WINDOW_SERVICE);
        c.web = new WebView(ctx);
        /* 页面动作和用户配置都走桥，不依赖 8090 HTTP */
        c.web.addJavascriptInterface(new UiEnv(c), "dash");
        Log.e(TAG, "display=" + c.cfg.display + " density="
                + ctx.getResources().getDisplayMetrics().density
                + " dpi=" + ctx.getResources().getDisplayMetrics().densityDpi);
        c.web.setBackgroundColor(Color.TRANSPARENT);
        c.web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        WebSettings ws = c.web.getSettings();
        ws.setJavaScriptEnabled(true);
        /* 页面都是本地文件，禁用缓存：否则 push 新页面后 WebView 还在跑旧版本 */
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        ws.setAllowFileAccess(true);
        ws.setAllowFileAccessFromFileURLs(true);
        /* file:// 页面 fetch 到本机 8090（/run POST、/act GET 统一走 fetch）必须开 */
        ws.setAllowUniversalAccessFromFileURLs(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        c.web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                return serveFallbackScript(req);
            }
        });
        c.web.setVerticalScrollBarEnabled(false);
        c.web.setHorizontalScrollBarEnabled(false);
        /* JS 的 console 打到 logcat（WebView 默认丢弃），排查页面问题时看这个 */
        c.web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.e(TAG, "js " + cm.message() + " @" + cm.lineNumber());
                return true;
            }
        });
        loadScreen(c);
    }

    /** file:// 加载，同目录相对路径的图片/CSS/JS 自动可用。 */
    /**
     * 页面引用的 .js 在同目录找不到时（用户自己在 Download / U 盘维护的页面），
     * 按同名到 media 目录找官方副本顶上。同目录存在就返回 null 交给 WebView，
     * 其它资源（图片等）也一律不碰。
     */
    private WebResourceResponse serveFallbackScript(WebResourceRequest req) {
        try {
            Uri u = req == null ? null : req.getUrl();
            if (u == null || u.getPath() == null) {
                return null;
            }
            String path = u.getPath();
            if (!path.endsWith(".js") || !"file".equals(u.getScheme())) {
                return null;
            }
            if (new File(path).exists()) {
                return null;
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            File official = new File(baseDir, name);
            if (!official.exists()) {
                return null;
            }
            Log.e(TAG, "js fallback " + name + " -> " + official);
            return new WebResourceResponse("application/javascript", "utf-8",
                    new FileInputStream(official));
        } catch (Throwable t) {
            Log.e(TAG, "serveFallbackScript fail: " + t);
            return null;
        }
    }

    private void loadScreen(ScreenCtx c) {
        File f = resolve(c.cfg.html);
        if (!f.exists() && c.cfg.html.startsWith("/")) {
            // 绝对路径可能在 U 盘 / Download，拔掉后先找共享目录里的同名文件
            File alt = new File(baseDir, new File(c.cfg.html).getName());
            if (alt.exists()) {
                f = alt;
                Log.e(TAG, "fallback " + c.cfg.html + " -> " + f.getName());
            }
        }
        if (!f.exists()) {
            // 最后兜底：APK 自带的默认页，保证不白屏也不报错页
            f = new File(baseDir, "ui-main.html");
            if (!f.exists()) {
                copyAsset("ui-main.html", f);
            }
            Log.e(TAG, "fallback to default ui-main.html for " + c.cfg.html);
        }
        String url = Uri.fromFile(f).toString();
        /* 触摸支持开启时主屏窗口被裁短并下移 69 物理，告诉页面补偿 canvas 位置 */
        if (cfg.overlayClickable && c.cfg.display == 0) {
            url += (url.indexOf('?') >= 0 ? "&" : "?") + "cropped=1";
        }
        Log.e(TAG, "load screen display=" + c.cfg.display + " url=" + url + " exists=" + f.exists());
        c.web.loadUrl(url);
    }

    private void destroyAll() {
        handler.removeCallbacks(topChecker);
        for (ScreenCtx c : screens) {
            try {
                /* 隐藏状态（attached=false）下窗口仍然挂着，必须按 getParent 判断 */
                if (c.wm != null && c.web != null && c.web.getParent() != null) {
                    c.wm.removeViewImmediate(c.web);
                    c.attached = false;
                }
            } catch (Throwable ignore) {
                // 已移除
            }
            try {
                if (c.web != null) {
                    c.web.destroy();
                }
            } catch (Throwable ignore) {
                // 已销毁
            }
        }
        screens.clear();
        active = false;
    }

    private void reloadAll() {
        cfg = Config.load(cfgFile);
        Log.e(TAG, "reload config: refresh=" + cfg.refresh + " screens=" + cfg.screens.size());
        SteerKey.apply(cfg.steerEnabled, cfg.steerKeys);
        PilotView.reload(this, cfg.pilotEnabled, cfg.pilotLanes, cfg.pilotLaneColor, cfg.pilotLaneType);
        /* 页面已在 onCreate 同步过，这里不再 copyMissingAssets()：
         * 88KB 的写会触发 FileObserver 再 loadScreen 一次，纯属浪费。 */
        buildScreens();
        startHttp();
        startTripStore();
        /* buildScreens 会重建全部窗口，媒体卡片又会被压住，重新对齐一次。
           进度条也回到最后一步：权限/无障碍/ADB 不会因保存配置而变化，只重跑媒体。 */
        bootMedia = "media";
        mediaCenterResetDone = false;
        resetMediaOnce();
        carlinkResetDone = false;
        resetCarlinkOnce();
    }


    /**
     * 轻量重载：只把标量字段搬到运行中的 cfg 上，不碰 screens。
     * 改刷新周期或 HTTP 端口时用这个，否则会把主屏曲线和轨迹一起清掉。
     */
    private void applyConfigLight() {
        Config fresh = Config.load(cfgFile);
        boolean httpChanged = fresh.httpEnabled != cfg.httpEnabled
                || fresh.httpPort != cfg.httpPort;
        cfg.refresh = fresh.refresh;
        cfg.topCheckMs = fresh.topCheckMs;
        cfg.mediaCenterReset = fresh.mediaCenterReset;
        cfg.carlinkReset = fresh.carlinkReset;
        cfg.httpEnabled = fresh.httpEnabled;
        cfg.httpPort = fresh.httpPort;
        if (httpChanged) {
            startHttp();
        }

        boolean tripChanged = fresh.tripEnabled != cfg.tripEnabled
                || !fresh.tripStorage.equals(cfg.tripStorage)
                || fresh.tripFlushSec != cfg.tripFlushSec
                || fresh.tripRetainDays != cfg.tripRetainDays;
        cfg.tripEnabled = fresh.tripEnabled;
        cfg.tripStorage = fresh.tripStorage;
        cfg.tripRetainDays = fresh.tripRetainDays;
        cfg.tripFlushSec = fresh.tripFlushSec;
        cfg.gearP = fresh.gearP;
        cfg.gearD = fresh.gearD;
        cfg.tripMinDur = fresh.tripMinDur;
        cfg.tripMinOdo = fresh.tripMinOdo;
        cfg.live2d = fresh.live2d;
        cfg.l2dScale = fresh.l2dScale;
        cfg.gearVoiceOn = fresh.gearVoiceOn;
        cfg.gearDAvm = fresh.gearDAvm;
        cfg.gearVoiceP = fresh.gearVoiceP;
        cfg.gearVoiceD = fresh.gearVoiceD;
        cfg.gearVoiceR = fresh.gearVoiceR;
        cfg.gearVoiceN = fresh.gearVoiceN;
        cfg.gearVoiceParking = fresh.gearVoiceParking;
        cfg.gearVoiceLeft = fresh.gearVoiceLeft;
        cfg.gearVoiceRight = fresh.gearVoiceRight;
        cfg.gearVoiceRFile = fresh.gearVoiceRFile;   /* R 档车外喇叭：别漏，否则保存后内存里还是旧值 */
        if (tripChanged) {
            startTripStore();
        }
        cfg.steerKeys.clear();
        cfg.steerKeys.putAll(fresh.steerKeys);
        cfg.steerEnabled = fresh.steerEnabled;
        SteerKey.apply(fresh.steerEnabled, fresh.steerKeys);
        /* pilot 配置变更后按当前值重建 UI（disable 时 reload 内部直接 return） */
        cfg.pilotEnabled = fresh.pilotEnabled;
        cfg.pilotLanes = fresh.pilotLanes;
        cfg.pilotLaneColor = fresh.pilotLaneColor;
        cfg.pilotLaneType = fresh.pilotLaneType;
        PilotView.reload(this, cfg.pilotEnabled, cfg.pilotLanes, cfg.pilotLaneColor, cfg.pilotLaneType);
        Log.e(TAG, "light config: refresh=" + cfg.refresh
                + " http=" + cfg.httpEnabled + ":" + cfg.httpPort);
    }

    /**
     * 重启自己：导入备份后 keys.txt 变了，只有 onCreate 会重新读它。
     * 用主线程 Handler 而不是自己的 handler —— onDestroy 会把本服务的回调全清掉。
     */
    private void restartSelf() {
        Log.e(TAG, "restart requested");
        final android.content.Context app = getApplicationContext();
        final Intent i = new Intent(app, DashService.class);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    app.startForegroundService(i);
                } catch (Throwable t) {
                    Log.e(TAG, "restart fail: " + t);
                }
            }
        }, 1200);
        stopSelf();
    }

    /** 起停只读 HTTP 接口：配置变了就重开；端口被占只记日志，不影响其它功能。 */
    private void startHttp() {
        /* 幂等：reloadAll 会反复调本方法，已在该端口跑就不重建
           （stop 后立即重绑会撞 EADDRINUSE，实测 8090 挂掉）。 */
        if (cfg.httpEnabled && http != null && httpRunningPort == cfg.httpPort) {
            return;
        }
        if (http != null) {
            http.stop();
            http = null;
            httpRunningPort = -1;
        }
        if (!cfg.httpEnabled) {
            Log.e(TAG, "http off");
            return;
        }
        HttpFeed f = new HttpFeed(cfg.httpPort, getCacheDir(), this, new HttpFeed.Provider() {
            @Override
            public String json() {
                return lastJson;
            }

        });
        if (f.start()) {
            http = f;
            httpRunningPort = cfg.httpPort;
            Log.e(TAG, "http on 0.0.0.0:" + cfg.httpPort);
        }
    }

    // ---------------- 行程库 ----------------

    /** 给设置页的 bridge 用：拿当前行程库（可能为 null）。 */
    static TripStore trips() {
        return tripStore;
    }

    /** 给 HttpFeed 等外部用的配置只读入口。 */
    static Config config() {
        return svc == null ? null : svc.cfg;
    }

    /**
     * 起停行程库。默认内部目录；选 usb 时必须真挂载，否则不降级也不记录。
     */
    private void startTripStore() {
        if (tripStore != null) {
            tripStore.close();
            tripStore = null;
        }
        if (!cfg.tripEnabled) {
            Log.e(TAG, "trip store off");
            return;
        }
        File f;
        if ("usb".equals(cfg.tripStorage)) {
            File vol = Paths.usbRoot(this);
            if (vol == null) {
                Log.e(TAG, "trip store: usb 未挂载，不记录");
                return;
            }
            f = new File(new File(vol, "ovdash"), "ovdash.db");
        } else {
            f = new File(baseDir, "ovdash.db");
        }
        TripStore ts = new TripStore();
        ts.setFlushSec(cfg.tripFlushSec);
        ts.setGear((int) cfg.gearD, (int) cfg.gearP);
        if (ts.open(f)) {
            ts.trim(cfg.tripRetainDays);
            tripStore = ts;
        }
    }

    /** 每秒喂一次行程库：判档位、记点。只在行程中记。 */
    /**
     * 每秒跑一次。阀值事件只有两个：档位变了 → 写 seg + 建/更新 trip。
     * 其余时间只往 point 表添一个点，不查表、不算账。
     */
    private void feedTrip() {
        TripStore ts = tripStore;
        JSONObject o = lastObj;
        if (ts == null || o == null || !ts.isOpen()) {
            return;
        }
        long now = System.currentTimeMillis();
        int gear = o.optInt("GEAR", -999);

        /* 里程只用小计里程 TRIP1（0.1km 分辨率）。它无效时宁可不记，也不退回 ODO：
         * ODO 是 1km 分辨率，两者混用会让同一个字段量纲不一致。 */
        double t1raw = o.optDouble("IPK_TRIPMETER_TRIP1", Double.NaN);
        if (Double.isNaN(t1raw) || t1raw < 0) {
            return;                                   /* 里程不可用，这一秒不记 */
        }
        /* 入库全部 ×1000：米 / Wh每百公里 / 0.001% */
        int trip1 = toInt(t1raw * 1000);
        int aec = toInt(o.optDouble("IPK_AVERAGE_PC_AEC1", 0) * 1000);   /* Wh/100km */
        int soc = toInt(o.optDouble("BMS_SOC_PERCENT", 0) * 1000);       /* 0.001% */

        /* 档位变化：任何档都写 seg（含 R/N）；trip 逻辑在 TripStore 里只认 P/D */
        if (gear != lastGear) {
            Log.e(TAG, "gear " + lastGear + " -> " + gear);
            lastGear = gear;
            ts.onGear(gear, now, trip1, aec, soc,
                    toInt(o.optDouble("ODO_DISP", 0) * 1000));           /* 米 */
        }

        /* 只在 D 档记点：P 档车不动，记了也是重复坐标 */
        if (gear == cfg.gearD) {
            ts.addPoint(now,
                    toInt(o.optDouble("lat", 0) * 1e7),              /* 1e-7 度 */
                    toInt(o.optDouble("lon", 0) * 1e7),
                    toInt(o.optDouble("SPEED", 0) * 1000),           /* m/h */
                    soc,                                              /* 0.001% */
                    aec,                                              /* Wh/100km */
                    toInt(o.optDouble("BMS_DISP_PACK_CURRENT_ORG", 0) * 1000),  /* mA */
                    toInt(o.optDouble("BMS_DISP_PACK_VOL_ORG", 0) * 1000));     /* mV */
        }
    }


    private static int toInt(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return 0;
        }
        return (int) Math.round(d);
    }

    // ---------------- 数据推送 ----------------

    /** 事件推送：状态变化立即推给页面（不塞进每秒 onData）。js 是不含外层括号的对象字面量。 */
    private void pushEvent(String js) {
        for (ScreenCtx c : screens) {
            if (c.web == null || c.cfg.display != 0) continue;   /* 只推主屏 */
            try {
                EvtLog.add("E", "d" + c.cfg.display + " " + js);
                c.web.evaluateJavascript("window.onEvent&&window.onEvent(" + js + ")", null);
            } catch (Throwable t) {
                Log.e(TAG, "pushEvent fail: " + t);
            }
        }
    }

    /** 切主线程推事件：evaluateJavascript 必须在主线程，调用方是 binder 回调线程 */
    private void postEvent(final String js) {
        handler.post(new Runnable() {
            @Override public void run() { pushEvent(js); }
        });
    }

    /** IAUTOHOLDSYSSTS 的三态，页面只关心「是否正在驻车」，按派生布尔去重
        （0↔2 之间来回不重复推）。Atomic 是因为回调可能在多个 binder 线程。 */
    private final java.util.concurrent.atomic.AtomicBoolean holdSent =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 服务端推到某个信号 = 值真的变了，直接拼事件推页面（不等 1Hz 采集，也不需要比对）。
        binder 回调线程，只拼串 + postEvent（内部切主线程）。 */
    private final Signals.FlagHook flagHook = new Signals.FlagHook() {
        @Override public void onFlag(String flag) {
            if ("GEAR".equals(flag)) {
                int g = num("GEAR");
                postEvent("{type:\"gear\",gear:" + g + "}");
                /* 非智驾领航：挂 R 显示后雷达弧，出 R 复位 */
                if (cfg.pilotEnabled) PilotView.reverse(DashService.this, g == 3);
            } else if ("IAUTOHOLDSYSSTS".equals(flag)) {
                /* 1=启用且触发（驻车中） 2=启用未触发（待命） 0=未启用；
                   页面只分「驻车中 / 不驻车」两态，所以 0↔2 不重复推 */
                boolean on = num("IAUTOHOLDSYSSTS") == 1;
                if (holdSent.getAndSet(on) != on) {
                    postEvent("{type:\"hold\",on:" + on + "}");
                }
            } else if ("PILOT_DIRCN_IND_LAMP_STS".equals(flag)) {
                int d = num("PILOT_DIRCN_IND_LAMP_STS");
                postEvent("{type:\"turn\",dir:" + d + "}");
                /* 非智驾领航：转向灯联动侧雷达 */
                if (cfg.pilotEnabled) PilotView.turn(DashService.this, d);
            } else if ("PILOT_STEERING_ANGLE".equals(flag)) {
                /* 非智驾领航：方向盘角度 → 两条车道线跟着弯（演示级，不是真实路形） */
                if (cfg.pilotEnabled && cfg.pilotLanes) {
                    Object v = signals.cached(flag);
                    PilotView.steer(DashService.this,
                            v instanceof Number ? ((Number) v).doubleValue() : 0,
                            cfg.pilotLaneCurve, cfg.pilotLaneSmooth, cfg.pilotLaneThrottle);
                }
            } else if ("DOOR_OPEN_STATUS".equals(flag)) {
                /* 四门位图：0主驾 1副驾 2左后 3右后 */
                int mask = 0;
                for (int i = 0; i < 4; i++) {
                    if (numAt("DOOR_OPEN_STATUS", i) == 1) mask |= 1 << i;
                }
                postEvent("{type:\"door\",mask:" + mask + "}");
            }
        }
    };

    private int num(String key) {
        return asInt(signals.cached(key));
    }

    private int numAt(String flag, int pos) {
        return asInt(signals.cachedAt(flag, pos));
    }

    private static int asInt(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    /** 1Hz 采集线程调用：只做换挡/驻车/转向灯语音（carcmd TTS，配置在 ui-settings）。
     *  页面事件不在这里 —— 它们由 flagHook 在服务端推送回调里直接发。
     *  GEAR 编码：P=2 R=3 N=4 D=5。 */
    private void checkEvent(JSONObject o) {
        if (o == null) return;
        int gear = o.optInt("GEAR", -999);
        boolean hold = o.optInt("IAUTOHOLDSYSSTS", 0) == 1;
        if (gear != lastEvGear) {
            int prev = lastEvGear;
            lastEvGear = gear;
            /* 离开 R：停掉车外喇叭循环（放总开关判断之前，否则关了开关就停不掉） */
            if (prev == 3 && gear != 3) HttpFeed.hornStopCarCmd();
            /* D 档自动环视：独立于换挡语音总开关 */
            if (gear == cfg.gearD && cfg.gearDAvm) {
                HttpFeed.runCmd(this, "broadcast=com.zone.service.avmservie.action.avm", true);
            }
            if (!cfg.gearVoiceOn) return;   /* 换挡语音总开关：车内文案 + 车外喇叭都受它管 */
            /* R 档车外喇叭：进 R 且配了音频，循环播放直到离开 R（同受总开关限制） */
            if (gear == 3 && cfg.gearVoiceRFile != null && !cfg.gearVoiceRFile.isEmpty()) {
                HttpFeed.hornCarCmd(cfg.gearVoiceRFile, true);
            }
            String text = gear == cfg.gearP ? cfg.gearVoiceP
                    : gear == 3 ? cfg.gearVoiceR
                    : gear == 4 ? cfg.gearVoiceN
                    : gear == cfg.gearD ? cfg.gearVoiceD : null;
            if (text != null && !text.isEmpty()) HttpFeed.sayCarCmd(text);
        } else if (hold != lastEvHold) {
            lastEvHold = hold;
            if (hold && cfg.gearVoiceOn
                    && cfg.gearVoiceParking != null && !cfg.gearVoiceParking.isEmpty()) {
                HttpFeed.sayCarCmd(cfg.gearVoiceParking);
            }
        }
        /* 转向灯：PILOT_DIRCN_IND_LAMP_STS 0关/1左/2右，变化时播报（跟档位同一套语音） */
        int turn = o.optInt("PILOT_DIRCN_IND_LAMP_STS", 0);
        if (turn != lastEvTurn) {
            lastEvTurn = turn;
            if (!cfg.gearVoiceOn) return;
            String tt = turn == 1 ? cfg.gearVoiceLeft
                    : turn == 2 ? cfg.gearVoiceRight : null;
            if (tt != null && !tt.isEmpty()) HttpFeed.sayCarCmd(tt);
        }
    }

    /** 后台线程：采集全部信号，返回 JSON 字符串。 */
    private String collectJson() {
        if (pumping || !active) {
            return null;
        }
        pumping = true;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            JSONObject o = signals.collect(lm, this);
            tick++;
            o.put("_tick", tick);
            lastObj = o;
            // 当前是否在桌面，以及前台包名，作为数据源交给 HTML 自行处理
            try {
                boolean desktop = isOnDesktop();
                o.put("onDesktop", desktop);
                o.put("boot", boot());
                /* Live2D 模型 json 的绝对路径，空串 = 用内置 2D 宠物 */
                o.put("l2d", cfg.live2d == null ? "" : cfg.live2d);
                o.put("l2dScale", cfg.l2dScale);
                o.put("bootPerm", bootPerm);
                o.put("bootA11y", bootA11y);
                o.put("bootMedia", bootMedia);
                String topNow = currentTop();
                if (topNow != null) {
                    o.put("fgApp", topNow);
                }
                /* 前台判定排查字段：来源 / 更新时间 / 窗口快照 / 最近拒绝，方便确认是否被换挡弹窗污染 */
                o.put("topSrc", TopWatcher.connected ? "a11y" : topSrc);
                o.put("topAt", TopWatcher.connected ? TopWatcher.topAt : topAt);
                o.put("topWins", TopWatcher.connected ? TopWatcher.topWins : "[]");
                o.put("topLastRej", TopWatcher.connected ? TopWatcher.topLastRej : "");
                o.put("topAccCnt", TopWatcher.topAccCnt);
                o.put("topRejCnt", TopWatcher.topRejCnt);
                /* 系统夜间模式（跟设置页 dash.isDark() 同一判定）：前端据此切日/夜显示 */
                try {
                    android.app.UiModeManager um = (android.app.UiModeManager) getSystemService(UI_MODE_SERVICE);
                    o.put("dark", um != null && um.getNightMode() == android.app.UiModeManager.MODE_NIGHT_YES);
                } catch (Throwable ignore) {
                    // 取不到就不带这个字段
                }
            } catch (Throwable ignore) {
                // 前台状态取不到不影响其他字段
            }
            return o.toString();
        } catch (Throwable t) {
            Log.e(TAG, "collect fail: " + t);
            return null;
        } finally {
            pumping = false;
        }
    }

    /** 方向盘按键推给页面：type 2短按/3长按（抬手语义）+ 4长按（车厂补发的第二个 DOWN）。 */
    private void pushSteerKey(int code, int type) {
        String js = "window.onSteerKey&&window.onSteerKey(" + code + "," + type + ")";
        for (ScreenCtx c : screens) {
            if (c.web == null) {
                continue;
            }
            try {
                c.web.evaluateJavascript(js, null);
            } catch (Throwable t) {
                Log.e(TAG, "pushSteerKey fail display=" + c.cfg.display + ": " + t);
            }
        }
    }

    /**
     * 歌词单独一条通道：只在换歌时推一次。
     * 不塞进每秒那份全量 JSON —— 一首歌 100+ 行，体积差两个数量级，且没有每帧更新的理由。
     */
    private void pushLyric() {
        List<String> lines = MediaCenterReader.lyrics;
        List<Long> times = MediaCenterReader.lyricTimes;
        if (lines == null || lines.isEmpty() || times == null
                || times.size() != lines.size()) {
            return;
        }
        JSONArray ta = new JSONArray();
        JSONArray la = new JSONArray();
        for (int i = 0; i < lines.size(); i++) {
            ta.put(times.get(i));
            la.put(lines.get(i));
        }
        JSONObject o = new JSONObject();
        try {
            o.put("t", ta);
            o.put("l", la);
        } catch (Throwable ignore) {
            return;
        }
        String js = "window.onLyric&&window.onLyric(" + o.toString() + ")";
        for (ScreenCtx c : screens) {
            if (c.web == null) {
                continue;
            }
            try {
                c.web.evaluateJavascript(js, null);
            } catch (Throwable t) {
                Log.e(TAG, "pushLyric fail display=" + c.cfg.display + ": " + t);
            }
        }
    }

    /** 主线程：把 JSON 推给各屏 WebView，值未变化时按策略跳过。 */
    private void distribute(String json) {
        for (ScreenCtx c : screens) {
            if (c.web == null) {
                continue;
            }
            try {
                String per = json.substring(0, json.length() - 1)
                        + ",\"_slot\":\"" + c.slotName + "\",\"_h\":" + c.cfg.height + "}";
                c.web.evaluateJavascript("window.onData&&window.onData(" + per + ")", null);
            } catch (Throwable t) {
                Log.e(TAG, "distribute fail display=" + c.cfg.display + ": " + t);
            }
        }
    }

    /** 用户配置变更：推 window.onConfig(values) 给对应槽位的屏（槽位名 = 页面登记的 page） */
    /** 页面的 page id（页面自己登记时写的）对得上哪个屏：槽位名或 html 文件名去后缀 */
    private static boolean matchesPage(ScreenCtx c, String page) {
        if (page.equals(c.slotName)) {
            return true;
        }
        String h = c.cfg.html == null ? "" : c.cfg.html;
        int p = h.lastIndexOf('.');
        return page.equals(p > 0 ? h.substring(0, p) : h);
    }

    /** 当前实际挂载的屏的 slotName 集合；用户配置只保留这些，换掉的屏不残留幽灵卡片。 */
    static java.util.List<String> liveSlots() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        DashService s = svc;
        if (s == null) {
            return out;
        }
        for (ScreenCtx c : s.screens) {
            if (c.slotName != null) {
                out.add(c.slotName);
            }
        }
        return out;
    }

    static void pushConfig(final String page, final String valuesJson) {
        final DashService s = svc;
        if (s == null) {
            return;
        }
        s.handler.post(new Runnable() {
            @Override
            public void run() {
                String js = "window.onConfig&&window.onConfig(" + valuesJson + ")";
                for (ScreenCtx c : s.screens) {
                    if (c.web == null || !matchesPage(c, page)) {
                        continue;
                    }
                    try {
                        c.web.evaluateJavascript(js, null);
                    } catch (Throwable t) {
                        Log.e(TAG, "pushConfig fail " + page + ": " + t);
                    }
                }
            }
        });
    }

    // ---------------- 资源 ----------------

    /** 相对路径按根目录展开；以 / 开头当绝对路径（外部目录里的页面）。 */
    private File resolve(String path) {
        if (path == null) {
            return new File(baseDir, "ui-main.html");
        }
        return path.startsWith("/") ? new File(path) : new File(baseDir, path);
    }

    /**
     * 页面根目录。优先 Android/media/<pkg>：文件管理器可见，adb push 不需要
     * 中转和 chmod（Android/data 下 push 会 fchown 失败）。
     * 没有外部存储时退回私有目录。
     */
    private File pickBaseDir() {
        File picked = Paths.root(this);
        migrateLegacy(getExternalFilesDir(null), picked);
        return picked;
    }

    /** 老版本的页面在 Android/data 下，首次切目录时搬一次，不覆盖已有文件。 */
    private void migrateLegacy(File from, File to) {
        if (from == null || to == null) {
            return;
        }
        if (new File(to, "config.json").exists()) {
            return;                       // 已经迁移过
        }
        File[] fs = from.listFiles();
        if (fs == null) {
            return;
        }
        int n = 0;
        for (File f : fs) {
            if (!f.isFile()) {
                continue;
            }
            File dst = new File(to, f.getName());
            if (dst.exists()) {
                continue;
            }
            try {
                Files.copy(f.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                n++;
            } catch (Throwable t) {
                Log.e(TAG, "migrate fail " + f.getName() + ": " + t);
            }
        }
        Log.e(TAG, "migrated " + n + " files -> " + to);
    }

    /**
     * 启动时把 APK 里的页面同步到 media，config.json 不动。
     *
     * 复制是幂等的，所以不做版本判断 —— 每次启动都覆盖，media 下的页面
     * 永远跟 APK 一致（以前用 "不存在才复制"，导致升级 APK 后车机还在跑
     * 半个月前的旧页面，改了什么新功能都看不到）。
     *
     * Download/ov.dash/ 只在目录不存在时创建一份，当作用户改页面的起点；
     * 一旦存在就一个字节不碰，用户在里面怎么改都保留。
     */
    private void copyMissingAssets() {
        /* 用 .asset-ver 记上次同步的版本名。assets 里的 html/txt 被 aapt2
         * 压成 Defl:N，拿不到 fd 也数不了长度，只能靠版本号判断。
         * 版本一致就跳过；不一致（含首次安装、文件缺失）则全部重刷一遍。 */
        String cur = verName();
        File stamp = new File(baseDir, ".asset-ver");
        String old = "";
        if (stamp.exists()) {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(stamp), "UTF-8"));
                String line = r.readLine();
                if (line != null) {
                    old = line.trim();
                }
            } catch (Throwable ignore) {
                // 读不到就当没同步过
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Throwable ignore) {
                        // ignore
                    }
                }
            }
        }

        if (!cur.equals(old)) {
            copyAsset("ui-main.html", new File(baseDir, "ui-main.html"));
            copyAsset("ui-cluster.html", new File(baseDir, "ui-cluster.html"));
            /* acts.js 是页面依赖的脚本，漏了它会 404：
               ACT 未定义 → drawCard 抛异常 → rAF 循环直接死掉，
               画面冻结在最后一帧（1.6.9 升级后实测，卡片空白 + 进度条不动） */
            copyAsset("acts.js", new File(baseDir, "acts.js"));
            /* pet.js 同理：宠物（含 Live2D）逻辑都在它里面，漏了它页面上没有宠物 */
            copyAsset("pet.js", new File(baseDir, "pet.js"));
            /* voice.js：VOICE 语音封装（TTS 播报 + SSE 语音事件） */
            copyAsset("voice.js", new File(baseDir, "voice.js"));
            copyAsset("keys.txt", new File(baseDir, "keys.txt"));
            writeStamp(stamp, cur);
            Log.e(TAG, "assets synced " + (old.isEmpty() ? "(new)" : old) + " -> " + cur);
        }

        /* Download/ov.dash：目录不存在、或存在但里面一个 html 都没有，才复制一份。
         * 不能只看目录存不存在 —— 曾经 backupTrips() 每次启动都往里写 trips.jsonl，
         * 目录会被它先建出来，两个 html 就永远不会被复制（实测就卡在这个坑里）。
         * 一旦目录里有 html 就一个字节不碰，用户怎么改都保留。 */
        File dlDir = new File(
                android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "ov.dash");
        File[] dlHtml = dlDir.listFiles(new java.io.FilenameFilter() {
            @Override
            public boolean accept(File dir, String n) {
                return n != null && n.endsWith(".html");
            }
        });
        if (!dlDir.exists() || dlHtml == null || dlHtml.length == 0) {
            copyAsset("ui-main.html", new File(dlDir, "ui-main.html"));
            copyAsset("ui-cluster.html", new File(dlDir, "ui-cluster.html"));
            copyAsset("acts.js", new File(dlDir, "acts.js"));
            copyAsset("pet.js", new File(dlDir, "pet.js"));
            copyAsset("voice.js", new File(dlDir, "voice.js"));
        }
        /* 宠物模板：用户目录没有 pet.png 时才放一份，方便直接看到/替换。
           已有则不碰（用户自己的图不能被覆盖）。 */
        File petPng = new File(dlDir, "pet.png");
        if (!petPng.exists()) {
            copyAsset("pet.png", petPng);
        }
        /* R 档车外喇叭默认音频：放一份到 Download/ov.dash（没就拷，不覆盖用户自己的） */
        File dididi = new File(dlDir, "dididi.ogg");
        if (!dididi.exists()) {
            copyAsset("dididi.ogg", dididi);
        }
    }

    /** 当前 APK 的版本名，当作 assets 的同步标记。 */
    private String verName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private void writeStamp(File f, String ver) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write((ver + "\n").getBytes("UTF-8"));
        } catch (Throwable t) {
            Log.e(TAG, "write .asset-ver fail: " + t);
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    /** 缓存的前台包名，由 topChecker 维护。 */
    private String topPkg;
    private long topCheckedAt;
    /** topPkg 来源：init / a11y / usage，/json 排查用。 */
    private String topSrc = "init";
    /** topPkg 最近一次更新时间戳。 */
    private long topAt;

    /** 当前是否在桌面。取配置里第一个 onlyOnDesktop 屏的 launcherPkg 作为基准。
     *  三态：topPkg=null（未知，如开机后无切换）→ 显示；= launcher → 显示；其他 → 隐藏。 */
    private boolean isOnDesktop() {
        String top = currentTop();
        if (top == null) {
            return true;   // 未知即显示：只有明确「前台是其他全屏 app」才隐藏
        }
        for (Config.Screen s : cfg.screens) {
            if (s.onlyOnDesktop && s.launcherPkg != null) {
                return s.launcherPkg.equals(top);
            }
        }
        return "com.zone.hmi.launcher".equals(top);
    }

    /** 主屏当前 focused 的应用窗口是不是 pkg（ov.dash.Main 那个 Activity）。
     *  reboot 可能恢复 Main 的 task 却不显示它：visible=true 但焦点不在它身上，
     *  这时不能让开，否则浮层被藏到有人打开设置页才回来。 */
    private boolean isMainFocused(String pkg) {
        if (!TopWatcher.connected) {
            return false;   // 无障碍掉线时无法确认，宁可走 else 分支的正常判定
        }
        try {
            return pkg.equals(TopWatcher.mainFocusedApp());
        } catch (Throwable t) {
            Log.e(TAG, "isMainFocused fail: " + t);
            return false;
        }
    }

    /** 取当前前台包名：无障碍在线时直接用它的实时值（事件源头已做窗口判断，
     *  小弹窗不会污染）。轮询只在无障碍掉线时兜底，不再覆盖无障碍的结果。 */
    private String currentTop() {
        if (TopWatcher.connected) {
            return TopWatcher.topPkg;
        }
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) {
            return topPkg;
        }
        long now = System.currentTimeMillis();
        long from = topCheckedAt > 0 ? topCheckedAt - 1000 : now - 3600000L;
        try {
            UsageEvents ev = usm.queryEvents(from, now);
            if (ev != null) {
                UsageEvents.Event e = new UsageEvents.Event();
                String p = null;
                long t = 0;
                while (ev.hasNextEvent()) {
                    ev.getNextEvent(e);
                    if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && e.getTimeStamp() >= t) {
                        t = e.getTimeStamp();
                        p = e.getPackageName();
                    }
                }
                // 过滤自己：topPkg 只表示「非 ov.dash 的前台 app」,
                // 设置页要不要让开浮层由 Main.visible 单独决定
                if (p != null && !getPackageName().equals(p)) {
                    if (!p.equals(topPkg)) {
                        Log.e(TAG, "top -> " + p);
                        topSrc = "usage";
                        topAt = now;
                    }
                    topPkg = p;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "currentTop fail: " + t);
        }
        topCheckedAt = now;
        return topPkg;
    }

    /** 有主屏就必须知道前台状态：onlyOnDesktop 要用，onDesktop 字段也要用。 */
    private boolean needTopCheck() {
        for (Config.Screen s : cfg.screens) {
            if (s.enabled && s.display == 0) {
                return true;
            }
        }
        return false;
    }

    /** 按 topCheckMs 对 onlyOnDesktop 的屏做显示/隐藏判断。 */
    private final Runnable topChecker = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);   // 防止重复排队
            try {
                if (Main.visible && isMainFocused(getPackageName())) {
                    // 设置页真的在前台（主屏 focused 应用窗口就是 ov.dash.Main），浮层让开。
                    // reboot 可能恢复 Main 的 task 却不显示它：visible=true 但窗口不在前台，
                    // 这时不能让开，否则浮层被藏到有人打开设置页才回来。
                    for (ScreenCtx c : screens) {
                        if (c.cfg.display == 0) {
                            setScreenVisible(c, false);
                        }
                    }
                } else {
                    String top = currentTop();
                    for (ScreenCtx c : screens) {
                        /* onlyOnDesktop 跟桌面走；其余屏必须显式恢复，
                           否则被设置页隐藏后就回不来了（Main.visible 分支无条件藏 display 0） */
                        /* top=null = 还不知道前台（a11y 刚连上、还没收到事件）——跟 isOnDesktop() 一样按显示处理，
                           否则进程重启后停在桌面、没有窗口事件时浮层永远不出来 */
                        setScreenVisible(c, c.cfg.onlyOnDesktop ? (top == null || c.cfg.launcherPkg.equals(top)) : true);
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "topChecker fail: " + t);
            }
            // 无障碍在线时由事件触发，不再定时轮询；没连上才退回定时查询
            if (!TopWatcher.connected && active && needTopCheck()) {
                handler.postDelayed(this, Math.max(100, cfg.topCheckMs));
            }
        }
    };

    private void setScreenVisible(ScreenCtx c, boolean show) {
        if (c.attached == show) {
            return;
        }
        if (show) {
            try {
                if (c.web == null) {
                    buildWeb(c);
                    c.wm.addView(c.web, c.lp);
                } else if (c.web.getParent() == null) {
                    c.wm.addView(c.web, c.lp);
                } else {
                    c.web.setVisibility(View.VISIBLE);
                    c.web.onResume();
                }
                c.attached = true;
                Log.e(TAG, "display=" + c.cfg.display + " attached top=" + currentTop());
            } catch (Throwable t) {
                Log.e(TAG, "show display=" + c.cfg.display + " fail: " + t);
            }
        } else {
            /* 藏起来而不是摘下来：WebView 销毁会丢曲线；窗口摘掉再挂会重新分配
               mAddIndex，排到同类 overlay 最上面，盖住后打开的媒体卡片 */
            try {
                c.web.setVisibility(View.GONE);
            } catch (Throwable ignore) {
                // ignore
            }
            try {
                c.web.onPause();   // 停掉 rAF 和定时器，不在前台时不烧电
            } catch (Throwable ignore) {
                // ignore
            }
            c.attached = false;
            Log.e(TAG, "display=" + c.cfg.display + " hidden top=" + currentTop());
        }
    }

    /** 权限自检之后才重启一次媒体服务。媒体卡片和浮层同为 APPLICATION_OVERLAY，
     *  同层按 addView 顺序叠，浮层挂上就压住卡片；重启让卡片重新 addView 排到上面。
     *  开关见 cfg.mediaCenterReset。 */
    private boolean mediaCenterResetDone;
    private volatile boolean mediaResetRunning;   /* 防止并发重复执行媒体重置 */
    /** 启动初始化进度：perm → a11y → adb → media → done（失败是 fail:xxx）。
        只在启动阶段顺序写一次，之后不变，给 HTML 显示加载进度。 */
    /* 启动各阶段状态：拆开写避免多线程互相覆盖。dump 用 boot 汇总字段。 */
    static volatile String bootPerm = "perm";
    static volatile String bootA11y = "a11y";
    static volatile String bootMedia = "media";

    /** 汇总状态：任一失败优先显示失败，否则未完成的阶段优先，全好了才 done。 */
    static String boot() {
        String[] subs = {bootPerm, bootA11y, bootMedia};
        for (String s : subs) if (s != null && s.startsWith("fail:")) return s;
        for (String s : subs) if (s != null && !"done".equals(s)) return s;
        return "done";
    }

    private void resetMediaOnce() {
        if (mediaCenterResetDone || !cfg.mediaCenterReset) {
            return;
        }
        /* 防重：权限线程和 reloadAll 都会调，两次并发 force-stop 会互相杀掉刚拉起的进程 */
        if (mediaResetRunning) {
            Log.e(TAG, "media reset 已在跑，跳过重复调用");
            return;
        }
        mediaResetRunning = true;
        mediaCenterResetDone = true;
        /* 内部有 sleep，必须在后台线程跑：reloadAll 是从主线程调的 */
        new Thread(new Runnable() {
            public void run() {
                try {
                    String before = pidOfMedia();
                    /* 只 force-stop，不主动 start：
                       startForegroundService 会要求 5s 内 startForeground，
                       而 MediaCenterService.onCreate 冷启动 >5s → 必 ANR（车厂 app 的坑）。
                       不主动拉，靠客户端（multimedia/soaservice）自动 re-bind 把服务带起来：
                       实测六种音源均 1~2s 恢复、零 ANR。 */
                    AdbShell.exec(DashService.this,
                            "am force-stop com.zone.service.mediacenter", 5000);
                    /* 轮询最多 60 秒（开机时客户端可能晚起，多给点时间） */
                    String after = "";
                    for (int i = 0; i < 60; i++) {
                        try { Thread.sleep(1000); } catch (InterruptedException ignore) {}
                        after = pidOfMedia();
                        if (!after.isEmpty()) break;
                    }
                    if (after.isEmpty()) {
                        /* 超时：可能客户端（multimedia）的 bind 代理已 DEAD、不再重试，
                           此时 force-stop 没用。重启 multimedia 触发它重新 bind，
                           系统就会把 mediacenter 拉起来（bind 通道，不触发 ANR）。 */
                        Log.e(TAG, "mediacenter 60s 未恢复，重启 multimedia 客户端试试");
                        AdbShell.exec(DashService.this,
                                "am force-stop com.zone.hmi.multimedia", 5000);
                        try { Thread.sleep(1000); } catch (InterruptedException ignore) {}
                        AdbShell.exec(DashService.this, "monkey -p com.zone.hmi.multimedia "
                                + "-c android.intent.category.LAUNCHER 1", 8000);
                        /* 再等 30 秒 */
                        for (int i = 0; i < 30; i++) {
                            try { Thread.sleep(1000); } catch (InterruptedException ignore) {}
                            after = pidOfMedia();
                            if (!after.isEmpty()) break;
                        }
                        bootMedia = after.isEmpty() ? "fail:media" : "done";
                    } else {
                        bootMedia = "done";
                    }
                    Log.e(TAG, "reset mediacenter " + before + " -> " + after);
                    /* 服务重启后旧 Binder 已死，触发一次重绑 */
                    MediaCenterReader.refresh();
                } catch (Throwable t) {
                    Log.e(TAG, "reset mediacenter fail: " + t);
                    bootMedia = "fail:media";
                } finally {
                    mediaResetRunning = false;
                }
            }
        }, "ovdash-mediareset").start();
    }

    private String pidOfMedia() throws Exception {
        return AdbShell.exec(DashService.this, "pidof com.zone.service.mediacenter", 3000).trim();
    }

    /** 生态互联（CarLink）小窗同理：force-stop 后靠 CarLinkControllerService 的绑定
     *  被 AMS 立刻拉起（实测 68ms），窗口重新 addView 就排到浮层上面。
     *  开关见 cfg.carlinkReset（默认关）。 */
    private boolean carlinkResetDone;
    private volatile boolean carlinkResetRunning;

    private void resetCarlinkOnce() {
        if (carlinkResetDone || !cfg.carlinkReset) {
            return;
        }
        if (carlinkResetRunning) {
            Log.e(TAG, "carlink reset 已在跑，跳过重复调用");
            return;
        }
        carlinkResetRunning = true;
        carlinkResetDone = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    String before = AdbShell.exec(DashService.this,
                            "pidof com.zone.service.carlink", 3000).trim();
                    /* 只 force-stop，不主动 start（同 media：主动 startForegroundService 会 ANR） */
                    AdbShell.exec(DashService.this,
                            "am force-stop com.zone.service.carlink", 5000);
                    String after = "";
                    for (int i = 0; i < 30; i++) {
                        try { Thread.sleep(1000); } catch (InterruptedException ignore) {}
                        after = AdbShell.exec(DashService.this,
                                "pidof com.zone.service.carlink", 3000).trim();
                        if (!after.isEmpty()) break;
                    }
                    Log.e(TAG, "reset carlink " + before + " -> "
                            + (after.isEmpty() ? "(未恢复)" : after));
                } catch (Throwable t) {
                    Log.e(TAG, "reset carlink fail: " + t);
                } finally {
                    carlinkResetRunning = false;
                }
            }
        }, "ovdash-carlinkreset").start();
    }

    /** 调试：查当前前台包名（需要 GET_USAGE_STATS appop）。 */
    private void probeTop() {
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) {
                Log.e(TAG, "top: usm null");
                return;
            }
            long now = System.currentTimeMillis();
            // 方案 A：事件流，窗口拉大到 60 秒
            UsageEvents ev = usm.queryEvents(now - 3600000L, now);
            if (ev == null) {
                Log.e(TAG, "top(events) null, 权限没生效?");
            } else {
                UsageEvents.Event e = new UsageEvents.Event();
                String pkg = null;
                long t = 0;
                int n = 0;
                while (ev.hasNextEvent()) {
                    ev.getNextEvent(e);
                    n++;
                    if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && e.getTimeStamp() >= t) {
                        t = e.getTimeStamp();
                        pkg = e.getPackageName();
                    }
                }
                Log.e(TAG, "top(events) pkg=" + pkg + " n=" + n);
            }
            // 方案 B：使用统计，取 lastTimeUsed 最大那个
            java.util.List<android.app.usage.UsageStats> list =
                    usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 86400000L, now);
            if (list == null) {
                Log.e(TAG, "top(stats) null");
                return;
            }
            android.app.usage.UsageStats best = null;
            for (android.app.usage.UsageStats u : list) {
                if (u.getLastTimeUsed() > 0 && (best == null || u.getLastTimeUsed() > best.getLastTimeUsed())) {
                    best = u;
                }
            }
            Log.e(TAG, "top(stats) size=" + list.size() + " best="
                    + (best == null ? "null" : best.getPackageName() + " ago=" + (now - best.getLastTimeUsed()) + "ms"));
        } catch (Throwable t) {
            Log.e(TAG, "top fail: " + t);
        }
    }

    /** 调试：读取 files/keys.txt 里的候选 key，遍历全部子服务扫描一遍。 */
    private void doScan() {
        try {
            File kf = new File(baseDir, "keys.txt");
            if (!kf.exists()) {
                copyAsset("keys.txt", kf);
            }
            java.util.List<String> ks = new java.util.ArrayList<>();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(kf));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.length() > 0 && !line.startsWith("#")) {
                        int p = line.indexOf('|');
                        ks.add(p > 0 ? line.substring(0, p).trim() : line);
                    }
                }
            } finally {
                br.close();
            }
            File out = new File(baseDir, "scan.txt");
            signals.scanKeys(getPackageName(), ks.toArray(new String[0]), out);
            Log.e(TAG, "scan finished -> " + out);
        } catch (Throwable t) {
            Log.e(TAG, "doScan fail: " + t);
        }
    }

    private void copyAsset(String name, File dst) {
        try {
            File dir = dst.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            AssetManager am = getAssets();
            InputStream in = am.open(name);
            FileOutputStream out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
            out.close();
            /* 扫进 MediaStore：Android 11 FUSE 下没索引的共享文件，别的应用（carcmd）读不了 */
            try {
                android.media.MediaScannerConnection.scanFile(
                        this, new String[]{dst.getAbsolutePath()}, null, null);
            } catch (Throwable ignore) {
                // 扫描失败不影响拷贝本身
            }
            Log.e(TAG, "asset copied: " + name);
        } catch (Throwable t) {
            Log.e(TAG, "copy asset fail " + name + ": " + t);
        }
    }

    private void startObserver() {
        observer = new FileObserver(baseDir.getAbsolutePath(), FileObserver.CLOSE_WRITE) {
            @Override
            public void onEvent(int event, final String path) {
                if (path == null) {
                    return;
                }
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        /* config.json 的变更由 Main.save() 主动广播触发（那边区分
                           full / light），这里再 reload 一次就重复了：保存一次配置
                           会连续 reloadAll 两遍，窗口重建两次、媒体服务被连杀两遍。
                           这里只处理页面文件的变更。 */
                        for (ScreenCtx c : screens) {
                            if (path.equals(c.cfg.html)) {
                                Log.e(TAG, "html changed: " + path);
                                loadScreen(c);
                                break;
                            }
                        }
                    }
                });
            }
        };
        try {
            observer.startWatching();
        } catch (Throwable t) {
            Log.e(TAG, "observer fail: " + t);
        }
    }

    private void startWatchdog() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            Intent i = new Intent(this, Watchdog.class);
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            am.setRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, WATCHDOG_MS, WATCHDOG_MS, pi);
            Log.e(TAG, "watchdog armed");
        } catch (Throwable t) {
            Log.e(TAG, "watchdog fail: " + t);
        }
    }

    private Notification notif() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel("d", "ov.dash",
                NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
        return new Notification.Builder(this, "d")
                .setContentTitle("ov.dash")
                .setContentText("HUD running")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .build();
    }
}
