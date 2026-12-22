package ov.dash;

import android.content.Context;
import android.util.Log;

/** 非智驾领航：把 pilotview 的副屏 ClusterSR 拉到后台、不抢焦点。
 *  命令写死在这里，不开放给前端（避免任意 shell 下发）。 */
final class PilotView {
    private static final String TAG = "OVDASH";

    /** 一条 am start：task 已存在时（开机 pilotBoot 预热过）会 brought-to-front 直接切上来。
        pilotBoot 负责开机那次「建 task」，之后按键每次只需这一条。 */
    static final String CMD = "am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR";

    private static void run(Context c, String tag) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String r = AdbShell.exec(c, CMD, 12000);
                    Log.e(TAG, "pilot " + tag + ": " + (r == null ? "" : r.trim()));
                } catch (Throwable t) {
                    Log.e(TAG, "pilot " + tag + " fail: " + t);
                }
            }
        }, "ovdash-pilot").start();
    }

    static void onKey(Context c, int keyCode, int type) {
        /* 与 ui-main 的 onSteerKey 一致：type=4 才是「车厂长按」（补发的第二个 DOWN），
           type=3 只是抬手语义、页面也忽略。只认 type=4，一次长按执行一次。 */
        if (keyCode != 515 || type != 4) return;
        run(c, "key");
    }

    static void boot(Context c, boolean enabled) {
        if (enabled) run(c, "boot");
    }
}
