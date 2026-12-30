package ov.dash;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 全局配置：采集节奏 + 每块屏一个 WebView。 */
final class Config {

    private static final String TAG = "OVDASH";

    int refresh = 1000;
    /** 前台应用检查间隔，配多少用多少（不搞 0 特殊值）。 */
    int topCheckMs = 500;
    /** 只读 HTTP 接口：默认打开，设置页可以关。 */
    boolean httpEnabled = true;
    /** 浮层是否可点击：默认开（触摸交页面处理）；关了则事件穿透。 */
    boolean overlayClickable = true;
    /** 启动时重启一次媒体服务：媒体卡片和浮层同为 APPLICATION_OVERLAY，同层按
     *  addView 顺序叠，浮层挂上就压住卡片；重启让卡片重新 addView 排到上面。
     *  只在启动时执行一次，此时通常尚未播放。 */
    boolean mediaCenterReset = true;
    /** ADB 开机启动：开机时自动把 adb 打开（之后依赖 adb 的功能才能用）。
     *  MG4 默认开；MG4X 默认关 —— 它开 adb 会把 USB 切成 DEVICE、U 盘会被弹掉。 */
    boolean adbBoot = !"MG4X".equals(DeviceId.type());
    /** 启动时重启一次生态互联（CarLink）服务：同理让小窗重新 addView 排到浮层上面。默认关。 */
    boolean carlinkReset = false;
    int httpPort = 8090;
    /** 安装 APK 时指定的 installer 包名：车机 launcher 只认商店装出来的包。
     *  商店改名或者不需要桌面图标时可以改这里，不用重新编译。 */
    String installInstaller = "com.zone.hmi.appstore";
    /** Live2D 模型 json 的绝对路径（固定在 Download/ov.dash/live2d/model 下）；
     *  空 = 用内置的 2D 宠物。 */
    String live2d = "";
    /** Live2D 显示缩放系数：0.02~2（1.0 = 100%）。 */
    float l2dScale = 1.0f;
    /** 当前选中的主题 id："default" / "_mine" / themes/<id>。只记状态，
     *  真正生效的是 screens[].html（手改页面不会改它）。 */
    String theme = "default";
    /** 线上清单基址（主题 / 更多应用的服务器）：默认 https://mg4.foresh.com/api。
     *  改空串 = 不请求线上，只显示本地已下载的主题。 */
    String market = "https://mg4.foresh.com/api";

    /** 行程记录：默认内部目录；选 usb 但没插盘时不降级、不记录。 */
    boolean tripEnabled = true;
    String tripStorage = "internal";
    int tripRetainDays = 90;
    int tripFlushSec = 30;
    /** 档位原始值：这台车机的 GEAR 是顺序编码，P=2 / R=3 / N=4 / D=5（实测）。 */
    int gearP = 2;
    int gearD = 5;
    /** 换挡语音：档位变化时由页面播报的文本，空串 = 不播。 */
    boolean gearVoiceOn = true;
    /** D 档自动环视：挂入 D 档时发 360 广播 */
    boolean gearDAvm = false;
    String gearVoiceP = "已锁ding";
    String gearVoiceD = "出发啦！";
    String gearVoiceR = "dao车请注意";
    String gearVoiceN = "休息一下";
    String gearVoiceParking = "";
    String gearVoiceLeft = "";    /* 左转语音 */
    String gearVoiceRight = "";   /* 右转语音 */
    /** R 档车外喇叭：档位进 R 时用 carcmd 车外喇叭播这个文件（绝对路径，空=不播）。 */
    String gearVoiceRFile = "/sdcard/Download/ov.dash/dididi.ogg";
    /** 短于 minDur 秒且短于 minOdo 米的行程判为无效（挪车/试档），直接丢弃。 */
    int tripMinDur = 30;
    int tripMinOdo = 100;

    /** 方向盘按键劫持：keycode_app → off(不监听) / forward(监听并透传) / consume(监听并消费)。 */
    final LinkedHashMap<String, String> steerKeys = new LinkedHashMap<>();
    /** 按键劫持总开关：false 时不监听任何方向盘键。 */
    boolean steerEnabled = true;

    /** 非智驾领航 */
    boolean pilotEnabled = false;
    boolean pilotLanes = true;
    int pilotLaneColor = 0;   // 0/1/2 白 3 黄 4 蓝
    int pilotLaneType = 2;    // 2 实线 3 虚线 4 双实线
    /** 车道线随方向盘弯：C2 = 每度基准曲率(1e-5) × 角度 × 转弯幅度百分比。
        负号表示左打轮往左弯（实车标定）。 */
    int pilotLaneCurve = 100;        // 转弯幅度百分比，100 = 基准（每度曲率 1e-5）
    double pilotLaneSmooth = 0.5;    // 一阶平滑系数 0~1，越小越跟手越抖
    int pilotLaneThrottle = 150;     // 更新间隔毫秒，角度推送每秒 20+ 次

    final List<Screen> screens = new ArrayList<>();

    static final class Screen {
        int display = 1;
        String html = "ui-cluster.html";
        /** 给 HTML 用的槽位标识，不写就从 html 文件名去后缀。 */
        String name;
        /** 窗口高度（物理像素），0 = 全屏。用于顶部条这类局部 overlay。 */
        int height = 0;
        boolean enabled = true;
        /** true = 只在 launcherPkg 位于前台时显示，切到别的 app 就隐藏。 */
        boolean onlyOnDesktop = false;
        String launcherPkg = "com.zone.hmi.launcher";
    }

    static Config defaults() {
        Config c = new Config();
        // 左★键默认独占，其余保持 forward
        for (int code : new int[]{507, 523, 508, 510, 512, 513, 514}) {
            c.steerKeys.put(String.valueOf(code), code == 507 ? "consume" : "forward");
        }
        // 双屏默认都开：主屏只在桌面显示，副屏常显
        Screen main = screen(0, "ui-main.html", true);
        main.onlyOnDesktop = true;
        main.launcherPkg = "com.zone.hmi.launcher";
        c.screens.add(main);
        c.screens.add(screen(1, "ui-cluster.html", true));
        return c;
    }

    private static Screen screen(int display, String html, boolean enabled) {
        Screen s = new Screen();
        s.display = display;
        s.html = html;
        s.enabled = enabled;
        return s;
    }

    static Config load(File f) {
        if (f == null || !f.exists()) {
            Config d = defaults();
            d.save(f);
            return d;
        }
        try {
            String text = new String(Files.readAllBytes(f.toPath()), "UTF-8");
            return parse(new JSONObject(text));
        } catch (Throwable t) {
            // 解析失败只回落内存默认值，绝不回写，避免覆盖用户手改的文件
            Log.e(TAG, "config parse fail, file untouched: " + t);
            return defaults();
        }
    }

    static Config parse(JSONObject o) {
        Config c = defaults();
        c.screens.clear();
        c.refresh = o.optInt("refresh", c.refresh);
        c.topCheckMs = o.optInt("topCheckMs", c.topCheckMs);
        c.overlayClickable = o.optBoolean("overlayClickable", c.overlayClickable);
        c.mediaCenterReset = o.optBoolean("mediaCenterReset", c.mediaCenterReset);
        c.adbBoot = o.optBoolean("adbBoot", c.adbBoot);
        c.carlinkReset = o.optBoolean("carlinkReset", c.carlinkReset);
        c.live2d = o.optString("live2d", c.live2d);
        c.theme = o.optString("theme", c.theme);
        c.market = o.optString("market", c.market);
        c.l2dScale = (float) o.optDouble("l2dScale", c.l2dScale);
        c.steerEnabled = o.optBoolean("steerEnabled", c.steerEnabled);
        JSONObject pl = o.optJSONObject("pilot");
        if (pl != null) {
            c.pilotEnabled = pl.optBoolean("enabled", c.pilotEnabled);
            c.pilotLanes = pl.optBoolean("lanes", c.pilotLanes);
            c.pilotLaneColor = pl.optInt("laneColor", c.pilotLaneColor);
            c.pilotLaneType = pl.optInt("laneType", c.pilotLaneType);
            c.pilotLaneCurve = pl.optInt("laneCurve", c.pilotLaneCurve);
            c.pilotLaneSmooth = pl.optDouble("laneSmooth", c.pilotLaneSmooth);
            c.pilotLaneThrottle = pl.optInt("laneThrottle", c.pilotLaneThrottle);
        }
        JSONObject sk = o.optJSONObject("steerKeys");
        if (sk != null) {
            Iterator<String> it = sk.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = sk.optString(k, "forward");
                if ("off".equals(v) || "consume".equals(v) || "forward".equals(v)) {
                    c.steerKeys.put(k, v);
                }
            }
        }
        JSONObject h = o.optJSONObject("http");
        if (h != null) {
            c.httpEnabled = h.optBoolean("enabled", c.httpEnabled);
            c.httpPort = h.optInt("port", c.httpPort);
            String ins = h.optString("installer", "");
            if (!ins.isEmpty()) {
                c.installInstaller = ins;
            }
        }
        JSONObject tr = o.optJSONObject("trip");
        if (tr != null) {
            c.tripEnabled = tr.optBoolean("enabled", c.tripEnabled);
            c.tripStorage = tr.optString("storage", c.tripStorage);
            c.tripRetainDays = tr.optInt("retainDays", c.tripRetainDays);
            c.tripFlushSec = tr.optInt("flushSec", c.tripFlushSec);
            c.gearP = tr.optInt("gearP", c.gearP);
            c.gearD = tr.optInt("gearD", c.gearD);
            c.gearVoiceOn = tr.optBoolean("voiceOn", c.gearVoiceOn);
            c.gearDAvm = tr.optBoolean("avmOnD", c.gearDAvm);
            c.gearVoiceP = tr.optString("voiceP", c.gearVoiceP);
            c.gearVoiceD = tr.optString("voiceD", c.gearVoiceD);
            c.gearVoiceR = tr.optString("voiceR", c.gearVoiceR);
            c.gearVoiceN = tr.optString("voiceN", c.gearVoiceN);
            c.gearVoiceParking = tr.optString("voiceParking", c.gearVoiceParking);
            c.gearVoiceLeft = tr.optString("voiceLeft", c.gearVoiceLeft);
            c.gearVoiceRight = tr.optString("voiceRight", c.gearVoiceRight);
            c.gearVoiceRFile = tr.optString("voiceRFile", c.gearVoiceRFile);
            c.tripMinDur = tr.optInt("minDur", c.tripMinDur);
            c.tripMinOdo = tr.optInt("minOdo", c.tripMinOdo);
        }
        JSONArray arr = o.optJSONArray("screens");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject so = arr.optJSONObject(i);
                if (so == null) {
                    continue;
                }
                Screen s = new Screen();
                s.display = so.optInt("display", 1);
                s.html = so.optString("html", "ui-cluster.html");
                s.name = so.has("name") ? so.optString("name", null) : null;
                s.height = so.optInt("height", 0);
                s.enabled = so.optBoolean("enabled", true);
                s.onlyOnDesktop = so.optBoolean("onlyOnDesktop", false);
                s.launcherPkg = so.optString("launcherPkg", "com.zone.hmi.launcher");
                c.screens.add(s);
            }
        }
        return c;
    }

    void save(File f) {
        if (f == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("refresh", refresh);
            o.put("topCheckMs", topCheckMs);
            o.put("overlayClickable", overlayClickable);
            o.put("live2d", live2d == null ? "" : live2d);
            o.put("theme", theme == null || theme.isEmpty() ? "default" : theme);
            o.put("market", market == null ? "" : market);
            o.put("l2dScale", l2dScale);
            o.put("mediaCenterReset", mediaCenterReset);
            o.put("adbBoot", adbBoot);
            o.put("carlinkReset", carlinkReset);
            o.put("steerEnabled", steerEnabled);
            JSONObject sk = new JSONObject();
            for (Map.Entry<String, String> e : steerKeys.entrySet()) {
                sk.put(e.getKey(), e.getValue());
            }
            o.put("steerKeys", sk);
            JSONObject pl = new JSONObject();
            pl.put("enabled", pilotEnabled);
            pl.put("lanes", pilotLanes);
            pl.put("laneColor", pilotLaneColor);
            pl.put("laneType", pilotLaneType);
            pl.put("laneCurve", pilotLaneCurve);
            pl.put("laneSmooth", pilotLaneSmooth);
            pl.put("laneThrottle", pilotLaneThrottle);
            o.put("pilot", pl);
            JSONObject h = new JSONObject();
            h.put("enabled", httpEnabled);
            h.put("port", httpPort);
            h.put("installer", installInstaller);
            o.put("http", h);
            JSONObject tr = new JSONObject();
            tr.put("enabled", tripEnabled);
            tr.put("storage", tripStorage);
            tr.put("retainDays", tripRetainDays);
            tr.put("flushSec", tripFlushSec);
            tr.put("gearP", gearP);
            tr.put("gearD", gearD);
            tr.put("voiceOn", gearVoiceOn);
            tr.put("avmOnD", gearDAvm);
            tr.put("voiceP", gearVoiceP == null ? "" : gearVoiceP);
            tr.put("voiceD", gearVoiceD == null ? "" : gearVoiceD);
            tr.put("voiceR", gearVoiceR == null ? "" : gearVoiceR);
            tr.put("voiceN", gearVoiceN == null ? "" : gearVoiceN);
            tr.put("voiceParking", gearVoiceParking == null ? "" : gearVoiceParking);
            tr.put("voiceLeft", gearVoiceLeft == null ? "" : gearVoiceLeft);
            tr.put("voiceRight", gearVoiceRight == null ? "" : gearVoiceRight);
            tr.put("voiceRFile", gearVoiceRFile == null ? "" : gearVoiceRFile);
            tr.put("minDur", tripMinDur);
            tr.put("minOdo", tripMinOdo);
            o.put("trip", tr);
            JSONArray arr = new JSONArray();
            for (Screen s : screens) {
                JSONObject so = new JSONObject();
                so.put("display", s.display);
                so.put("html", s.html);
                if (s.name != null && !s.name.isEmpty()) {
                    so.put("name", s.name);
                }
                if (s.height > 0) {
                    so.put("height", s.height);
                }
                so.put("enabled", s.enabled);
                if (s.onlyOnDesktop) {
                    so.put("onlyOnDesktop", true);
                    so.put("launcherPkg", s.launcherPkg);
                }
                arr.put(so);
            }
            o.put("screens", arr);
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(o.toString(2).getBytes("UTF-8"));
            fo.close();
        } catch (Throwable t) {
            Log.e(TAG, "config save fail: " + t);
        }
    }

    Screen forDisplay(int id) {
        for (Screen s : screens) {
            if (s.display == id && s.enabled) {
                return s;
            }
        }
        return null;
    }

    private Config() {
    }
}
