package ov.dash;

import android.content.Context;
import android.util.Log;

/**
 * adb 通道统一入口：按车型挑「怎么把 adb 开起来」。
 *  - MG4  → AdbShell.setTcp(true)（setprop sys.usb.config / service.adb.tcp.port）
 *  - MG4X → EngAdb.enable(ctx)（工程模式 ISettingsManager.setAdbStatus(1)）
 *  - 未知车型 → 先 setTcp，不行再试工程模式
 */
final class Adb {
    private static final String TAG = "OVDASH";

    private Adb() {
    }

    /** 确保 adb 可达：不可达时按机型尝试开启，最多等 timeoutMs（从调用时刻算起）。 */
    static boolean ensure(Context ctx, int timeoutMs) {
        Config c = DashService.config();
        if (c != null && !c.adbEnable) {
            return false;                 /* 「关于 → ADB服务」关着：不碰 adb */
        }
        if (AdbShell.reachable()) {
            return true;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        String type = DeviceId.type();
        try {
            boolean kicked;
            if ("MG4X".equals(type)) {
                kicked = EngAdb.enable(ctx);
            } else if ("MG4".equals(type)) {
                kicked = AdbShell.setTcp(true);
            } else {
                kicked = AdbShell.setTcp(true) || EngAdb.enable(ctx);
            }
            Log.e(TAG, "adb ensure: type=" + type + " kicked=" + kicked);
        } catch (Throwable t) {
            Log.e(TAG, "adb ensure fail: " + t);
        }
        while (System.currentTimeMillis() < deadline) {
            if (AdbShell.reachable()) {
                return true;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignore) {
                // ignore
            }
        }
        return AdbShell.reachable();
    }
}
