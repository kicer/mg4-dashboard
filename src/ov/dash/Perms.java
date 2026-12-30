package ov.dash;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;

import java.util.List;

/**
 * 权限自检与修复。
 *
 * 分两半：状态用本地 API 读（不需要 adb，随时可查）；修复必须走 adb shell
 * （appops set / settings put / cmd notification / pm grant），
 * 真要修的时候才 Adb.ensure() 把 adb 弄起来。
 * 位置权限不在此处理：那需要用户在系统弹窗里亲手确认，走设置页的授权流程。
 *
 * 注意：adbd 的 shell 通道对含 ";" 的复合命令会截断，所以这里每条命令单独执行。
 */
final class Perms {

    private static final String TAG = "OVDASH";

    private static final String PKG = "ov.dash";
    private static final String MEDIA_LISTENER = "ov.dash/ov.dash.MediaListener";
    private static final String A11Y_SERVICE = "ov.dash/.TopWatcher";
    private static final String ALL_OK = "全部正常";

    /** 最近一次检查得到的当前状态，供设置页显示。 */
    private static volatile String state = "未检查";

    private Perms() {
    }

    static String state() {
        return state;
    }

    /** 供接口使用的布尔值：权限是否全部就绪。 */
    static boolean ok() {
        return ALL_OK.equals(state);
    }

    /** 只读检查：纯本地 API（不需要 adb），不修改任何权限；用于设置页打开时刷新状态。 */
    static synchronized String readOnly(Context ctx) {
        try {
            String still = missingLocal(ctx);
            state = still.isEmpty() ? ALL_OK : ("仍缺：" + still);
            Log.e(TAG, "perms readOnly -> " + state);
        } catch (Throwable t) {
            Log.e(TAG, "perms readOnly fail: " + t);
            state = "自检异常";
        }
        return state;
    }

    /**
     * 检查并补齐缺失项。
     *
     * @return 本次补了哪些项（空格分隔，空串表示本来就齐）；当前状态写入 {@link #state()}
     */
    static synchronized String checkAndFix(Context ctx) {
        try {
            return checkAndFix0(ctx);
        } catch (Throwable t) {
            /* 调用方在后台线程，异常外抛会终止整个进程，此处必须兜住 */
            Log.e(TAG, "perms fail: " + t);
            state = "自检异常";
            return state;
        }
    }

    private static String checkAndFix0(Context ctx) {
        /* 状态用本地 API 读（不依赖 adb） */
        boolean win = winOk(ctx);
        boolean usage = usageOk(ctx);
        boolean storage = storageOk(ctx);
        boolean notify = notifyOk(ctx);
        boolean a11yOn = a11ySettingOn(ctx);
        /* 「设置里已启用」不等于「服务活着」：崩溃后设置项还在，但 instance 已失效。
           两个都满足才算无障碍正常。 */
        boolean a11yAlive = a11yOn && TopWatcher.connected;
        boolean wcp = wcpOk(ctx);

        /* 全部就绪：不碰 adb */
        if (win && usage && storage && notify && a11yAlive && wcp) {
            state = ALL_OK;
            Log.e(TAG, "perms: " + state);
            return "";
        }

        /* 有缺项才需要 adb（appops set / settings put / cmd / pm grant）；不主动去开 adb */
        if (!AdbShell.reachable()) {
            state = "adb 不可用，无法自检";
            Log.e(TAG, "perms: adb 不可用");
            return state;
        }

        StringBuilder fixed = new StringBuilder();
        if (!win) {
            run(ctx, "appops set " + PKG + " SYSTEM_ALERT_WINDOW allow");
            fixed.append("悬浮窗 ");
        }
        if (!usage) {
            run(ctx, "appops set " + PKG + " GET_USAGE_STATS allow");
            fixed.append("使用情况 ");
        }
        if (!storage) {
            run(ctx, "appops set " + PKG + " MANAGE_EXTERNAL_STORAGE allow");
            fixed.append("存储 ");
        }
        if (!notify) {
            run(ctx, "cmd notification allow_listener " + MEDIA_LISTENER);
            fixed.append("通知监听 ");
        }
        if (!a11yOn) {
            enableA11y(ctx);
            fixed.append("无障碍 ");
        } else if (!a11yAlive) {
            /* 已启用但服务实例没绑定（崩溃后残留）：toggle 一次触发系统重绑 */
            rebindA11y(ctx);
            fixed.append("无障碍重绑 ");
        }
        if (!wcp) {
            run(ctx, "pm grant " + PKG + " zone.permission.wirelesscharge.SET");
            fixed.append("无线充电 ");
        }

        if (fixed.length() == 0) {
            state = ALL_OK;
            Log.e(TAG, "perms: " + state);
            return "";
        }

        /* 修完复查一次（本地 API），状态只记当前结果 */
        String still = missingLocal(ctx);
        state = still.isEmpty() ? ALL_OK : ("仍缺：" + still);
        Log.e(TAG, "perms: 修复[" + fixed.toString().trim() + "] 当前=" + state);
        return fixed.toString();
    }

    /** 追加无障碍服务，不能覆盖 —— 车机自带「所见即可说」的服务也在这一项里。 */
    private static void enableA11y(Context ctx) {
        String cur = run(ctx, "settings get secure enabled_accessibility_services");
        if (cur != null) {
            cur = cur.trim();
        }
        if (cur == null || cur.isEmpty() || "null".equals(cur)) {
            run(ctx, "settings put secure enabled_accessibility_services " + A11Y_SERVICE);
        } else if (!cur.contains(A11Y_SERVICE)) {
            run(ctx, "settings put secure enabled_accessibility_services " + cur + ":" + A11Y_SERVICE);
        }
        run(ctx, "settings put secure accessibility_enabled 1");
    }

    /** 启动流程最后调用：无障碍已启用但没绑上（重装后 crashed 残留）就 toggle 重绑。
        放在流程末尾，前面的 reload/adb 检查已经给了系统 bind 的时间。 */
    static void fixA11y(Context ctx) {
        if (TopWatcher.connected) return;
        if (!AdbShell.reachable()) return;   /* 修复要靠 adb，没 adb 就别空转 */
        if (!a11ySettingOn(ctx)) {
            enableA11y(ctx);
        } else {
            rebindA11y(ctx);
        }
        /* bind 是异步的：toggle 完立刻查会误判（实测差过 5ms）。最多等 3s，连上就退。 */
        for (int i = 0; i < 10 && !TopWatcher.connected; i++) {
            try { Thread.sleep(300); } catch (Throwable ignore) {}
        }
    }

    /** 已启用但服务实例失效：先移除再启用，触发系统重新绑定（disable→enable toggle）。 */
    private static void rebindA11y(Context ctx) {
        Log.e(TAG, "perms: a11y 已启用但未绑定，toggle 重绑");
        String cur = run(ctx, "settings get secure enabled_accessibility_services");
        if (cur == null) return;
        cur = cur.trim();
        // 移除自己（保留车机自带服务等其它项）
        String removed = cur.replace(A11Y_SERVICE, "").replace("::", ":")
                .replaceAll("^:", "").replaceAll(":$", "");
        if (removed.isEmpty() || "null".equals(removed)) {
            run(ctx, "settings put secure enabled_accessibility_services ''");
        } else {
            run(ctx, "settings put secure enabled_accessibility_services " + removed);
        }
        try { Thread.sleep(800); } catch (Throwable ignore) {}
        // 加回来
        enableA11y(ctx);
    }

    /* ---------- 本地 API 读状态（不依赖 adb） ---------- */

    private static boolean winOk(Context ctx) {
        try {
            return Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean usageOk(Context ctx) {
        try {
            AppOpsManager a = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            return a != null && a.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), PKG) == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean storageOk(Context ctx) {
        try {
            return Environment.isExternalStorageManager();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean notifyOk(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.isNotificationListenerAccessGranted(
                    new android.content.ComponentName(ctx, MediaListener.class));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 无障碍是否在系统设置里启用了我们（与服务实例是否活着无关）。 */
    private static boolean a11ySettingOn(Context ctx) {
        try {
            AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) {
                return false;
            }
            List<AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            for (int i = 0; i < list.size(); i++) {
                String id = list.get(i).getId();
                if (id != null && id.startsWith(PKG + "/")) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 无线充电面板开关的 dangerous 权限（pm grant 补的那条）。 */
    private static boolean wcpOk(Context ctx) {
        try {
            return ctx.checkSelfPermission("zone.permission.wirelesscharge.SET")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 本地 API 复查：返回仍缺的项（空串 = 全齐）。不依赖 adb。 */
    private static String missingLocal(Context ctx) {
        StringBuilder b = new StringBuilder();
        if (!winOk(ctx)) {
            b.append("悬浮窗 ");
        }
        if (!usageOk(ctx)) {
            b.append("使用情况 ");
        }
        if (!storageOk(ctx)) {
            b.append("存储 ");
        }
        if (!notifyOk(ctx)) {
            b.append("通知监听 ");
        }
        if (!a11ySettingOn(ctx) || !TopWatcher.connected) {
            b.append("无障碍 ");
        }
        return b.toString().trim();
    }

    /** 执行一条 shell 命令；失败重试一次，仍失败返回 null（区别于「没有权限」）。 */
    private static String run(Context ctx, String cmd) {
        for (int i = 0; i < 2; i++) {
            try {
                return AdbShell.exec(ctx, cmd, 15000);
            } catch (Throwable t) {
                Log.e(TAG, "perms exec fail(" + i + "): " + cmd + " -> " + t);
                try {
                    Thread.sleep(300);
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
        return null;
    }
}
