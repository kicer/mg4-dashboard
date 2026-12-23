package ov.dash;

import android.content.Context;
import android.util.Log;

/** 非智驾领航：把 pilotview 的副屏 ClusterSR 拉到后台、不抢焦点。
 *  命令写死在这里，不开放给前端（避免任意 shell 下发）。 */
final class PilotView {
    private static final String TAG = "OVDASH";

    /** 一条 am start：task 已存在时（开机 boot 预热过）会 brought-to-front 直接切上来。
        启用 pilot 后开机自动 boot 一次「建 task」，之后按键每次只需这一条。 */
    static final String CMD = "am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR";

    private static void run(Context c, String tag, boolean lanes, int color, int type) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String r = AdbShell.exec(c, CMD, 12000);
                    Log.e(TAG, "pilot " + tag + ": " + (r == null ? "" : r.trim()));
                    /* 等 pilotview 起来、kanzi listener 注册好，再按当前配置重建 UI */
                    try { Thread.sleep(3000); } catch (InterruptedException ignore) { }
                    reload(c, true, lanes, color, type);
                } catch (Throwable t) {
                    Log.e(TAG, "pilot " + tag + " fail: " + t);
                }
            }
        }, "ovdash-pilot").start();
    }

    /** 配置变更后的统一入口：根据当前 enabled/lanes 重建 UI。
        disable 时啥都不干（kanzi 是内存态，重启自然清空）。
        以后加新配置项，只在这里加分支，不要在 save 路径分散处理。 */
    static void reload(Context c, final boolean enabled, final boolean lanes,
                       final int color, final int type) {
        if (!enabled) return;   /* disable 时啥都不干 */
        new Thread(new Runnable() {
            @Override public void run() {
                if (lanes) drawLanes(c, color, type);
                else clearLanes(c);
            }
        }, "ovdash-pilot-ui").start();
    }

    /** 关闭车道线：按 data.xml 默认值复位（第 9 组验证过 → 只剩车模）。 */
    private static void clearLanes(Context c) {
        for (String side : new String[]{"Left", "Right"}) {
            f(c, "Cluster.PilotView.Lane.LowLineC0_" + side, 0.0);
            f(c, "Cluster.PilotView.Lane.LowLineC1_" + side, 0.0);
            f(c, "Cluster.PilotView.Lane.LowLineC2_" + side, 0.0);
            f(c, "Cluster.PilotView.Lane.LowLineC3_" + side, 0.0);
            i(c, "Cluster.PilotView.Lane.LowLineType_" + side, 0);
            i(c, "Cluster.PilotView.Lane.LowLineColor_" + side, 0);
            i(c, "Cluster.PilotView.Lane.LowLineFuncStatus_" + side, 0);
            f(c, "Cluster.PilotView.Lane.LowLineStart_" + side, 0.0);
            f(c, "Cluster.PilotView.Lane.LowLineEnd_" + side, 0.0);
        }
        i(c, "Cluster.PilotView.Common.PVState", 0);
        shownC2 = 0;
        Log.e(TAG, "pilot lanes cleared");
    }

    /** 车道线套餐：两条线，0~60m。颜色/线型由配置决定。 */
    private static void drawLanes(Context c, int color, int type) {
        KanziFeed.set(c, "Cluster.PilotView.Common.PVState", "i", "1");
        f(c, "Cluster.PilotView.Lane.LowLineC0_Left", 1.75);
        f(c, "Cluster.PilotView.Lane.LowLineC0_Right", -1.75);
        f(c, "Cluster.PilotView.Lane.LowLineC1_Left", 0.0);
        f(c, "Cluster.PilotView.Lane.LowLineC1_Right", 0.0);
        f(c, "Cluster.PilotView.Lane.LowLineC2_Left", shownC2);
        f(c, "Cluster.PilotView.Lane.LowLineC2_Right", shownC2);
        i(c, "Cluster.PilotView.Lane.LowLineType_Left", type);
        i(c, "Cluster.PilotView.Lane.LowLineType_Right", type);
        i(c, "Cluster.PilotView.Lane.LowLineColor_Left", color);
        i(c, "Cluster.PilotView.Lane.LowLineColor_Right", color);
        f(c, "Cluster.PilotView.Lane.LowLineStart_Left", 0.0);
        f(c, "Cluster.PilotView.Lane.LowLineStart_Right", 0.0);
        f(c, "Cluster.PilotView.Lane.LowLineEnd_Left", 60.0);
        f(c, "Cluster.PilotView.Lane.LowLineEnd_Right", 60.0);
        Log.e(TAG, "pilot lanes drawn");
    }

    /** 方向盘角度 → 两条车道线的曲率 C2（y = C0 + C1·z + C2·z² + C3·z³）。
        方向盘角度是「车现在在转」不是「前方路形」，所以这只是演示级的弯。
        更新间隔 + 一阶平滑，不然每秒 20 多次会抖。 */
    private static final double BASE_K = -1e-5;   /* 100% 基准每度曲率；负=左打轮往左弯 */
    private static double shownC2;
    private static long lastSteerAt;

    static void steer(Context c, final double angle,
                      final int curvePct, final double smooth, final int throttleMs) {
        long now = System.currentTimeMillis();
        if (now - lastSteerAt < throttleMs) return;
        lastSteerAt = now;
        new Thread(new Runnable() {
            @Override public void run() {
                double target = angle * BASE_K * (curvePct / 100.0);
                shownC2 += (target - shownC2) * smooth;
                f(c, "Cluster.PilotView.Lane.LowLineC2_Left", shownC2);
                f(c, "Cluster.PilotView.Lane.LowLineC2_Right", shownC2);
            }
        }, "ovdash-pilot-steer").start();
    }

    /** 挂 R 档显示后雷达弧（红色，data.xml: Radar_Back 1=红 2=黄）；出 R 复位。
        没有真实距离数据，只做「挂 R 常亮」的简化版。 */
    static void reverse(Context c, final boolean inR) {
        new Thread(new Runnable() {
            @Override public void run() {
                i(c, "Cluster.PilotView.Radar.Radar_Back", inR ? 1 : 0);
                Log.e(TAG, "pilot reverse radar " + (inR ? "on" : "off"));
            }
        }, "ovdash-pilot-radar").start();
    }

    /** 转向灯联动侧雷达：dir=1 左 / 2 右 / 0 回正。
       data.xml: Radar_LeftFront/LeftBack/RightFront/RightBack 1=红 2=黄。
       没有真实距离数据，只做「打灯常亮」的简化版。 */
    static void turn(Context c, final int dir) {
        new Thread(new Runnable() {
            @Override public void run() {
                int lf = (dir == 1) ? 1 : 0;
                int lb = (dir == 1) ? 1 : 0;
                int rf = (dir == 2) ? 1 : 0;
                int rb = (dir == 2) ? 1 : 0;
                i(c, "Cluster.PilotView.Radar.Radar_LeftFront", lf);
                i(c, "Cluster.PilotView.Radar.Radar_LeftBack", lb);
                i(c, "Cluster.PilotView.Radar.Radar_RightFront", rf);
                i(c, "Cluster.PilotView.Radar.Radar_RightBack", rb);
                Log.e(TAG, "pilot turn radar dir=" + dir);
            }
        }, "ovdash-pilot-turn").start();
    }

    private static void f(Context c, String k, double v) {
        KanziFeed.set(c, k, "f", String.valueOf(v));
    }

    private static void i(Context c, String k, int v) {
        KanziFeed.set(c, k, "i", String.valueOf(v));
    }

    static void onKey(Context c, int keyCode, int type, boolean lanes, int color, int lineType) {
        /* 与 ui-main 的 onSteerKey 一致：type=4 才是「车厂长按」（补发的第二个 DOWN），
           type=3 只是抬手语义、页面也忽略。只认 type=4，一次长按执行一次。 */
        if (keyCode != 515 || type != 4) return;
        run(c, "key", lanes, color, lineType);
    }

    static void boot(Context c, boolean lanes, int color, int type) {
        run(c, "boot", lanes, color, type);
    }
}
