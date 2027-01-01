package ov.dash;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AppOpsManager;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;

import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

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

    /* ---------- 给「别的包」补权限 ---------- */

    /**
     * 只读：列出某个包申请的权限和当前状态（不跑任何命令，不靠 adb）。
     *
     * s 取值：granted 已授权 / denied 未授权 / auto 安装即得（normal 类）
     *         / unsupported 系统签名类，pm grant 也补不了。
     * 顺序：未授权 → 补不了 → 已授权 → 安装即得，前端不用再排。
     *
     * @return {"ok":true,"pkg":..,"label":..,"items":[{"n":..,"s":..,"l":..}]}
     */
    static String listFor(Context ctx, String pkg) {
        JSONObject out = new JSONObject();
        try {
            out.put("pkg", pkg);
            if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) {
                out.put("ok", false);
                out.put("reason", "bad package");
                return out.toString();
            }
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
            String label = pkg;
            try {
                if (pi.applicationInfo != null) {
                    CharSequence l = pi.applicationInfo.loadLabel(pm);
                    if (l != null && l.length() > 0) label = l.toString();
                }
            } catch (Throwable ignore) {
                // 取不到中文名就用包名
            }
            out.put("label", label);
            String[] req = pi.requestedPermissions == null
                    ? new String[0] : pi.requestedPermissions;
            JSONArray denied = new JSONArray();
            JSONArray unsup = new JSONArray();
            JSONArray granted = new JSONArray();
            JSONArray auto = new JSONArray();
            for (int i = 0; i < req.length; i++) {
                String p = req[i];
                String shortName = p.startsWith("android.permission.")
                        ? p.substring("android.permission.".length()) : p;
                String op = appOp(p);
                int lvl = -1;
                boolean dev = false;
                String cn = "";
                try {
                    PermissionInfo qi = pm.getPermissionInfo(p, 0);
                    lvl = qi.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE;
                    dev = (qi.protectionLevel & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0;
                    CharSequence cl = qi.loadLabel(pm);
                    if (cl != null) {
                        cn = cl.toString().trim();
                    }
                } catch (Throwable ignore) {
                    // 查不到保护级别当补不了
                }
                String st;
                JSONArray bucket;
                if (op != null) {
                    st = opOk(ctx, pkg, op) ? "granted" : "denied";
                } else if (lvl == PermissionInfo.PROTECTION_NORMAL) {
                    st = "auto";
                } else if (lvl == PermissionInfo.PROTECTION_DANGEROUS || dev) {
                    st = pm.checkPermission(p, pkg) == PackageManager.PERMISSION_GRANTED
                            ? "granted" : "denied";
                } else {
                    st = "unsupported";
                }
                if ("denied".equals(st)) {
                    bucket = denied;
                } else if ("unsupported".equals(st)) {
                    bucket = unsup;
                } else if ("granted".equals(st)) {
                    bucket = granted;
                } else {
                    bucket = auto;
                }
                JSONObject o = new JSONObject();
                o.put("n", shortName);
                o.put("s", st);
                if (cn.length() > 0 && !cn.equals(shortName)) {
                    o.put("l", cn);
                }
                bucket.put(o);
            }
            JSONArray items = new JSONArray();
            JSONArray[] order = {denied, unsup, granted, auto};
            for (int i = 0; i < order.length; i++) {
                for (int j = 0; j < order[i].length(); j++) {
                    items.put(order[i].get(j));
                }
            }
            out.put("ok", true);
            out.put("items", items);
            Log.e(TAG, "listFor " + pkg + " 共 " + items.length() + " 项");
        } catch (Throwable t) {
            Log.e(TAG, "listFor " + pkg + " fail: " + t);
            try {
                out.put("ok", false);
                out.put("reason", String.valueOf(t));
            } catch (Throwable ignore) {
                // JSON 都写不进去就没辄了
            }
        }
        return out.toString();
    }

    /**
     * 按 APK 自己申请的清单逐项补权限（装完第三方包后用，不影响上面 ov.dash 自己的那套）。
     *
     * 分三类（都是这台车机上实测的）：
     * - appops 类（悬浮窗 / 写系统设置 / 使用情况 / 全部存储 / 安装应用）：pm grant 会抛
     *   SecurityException，只能 appops set ... allow。
     * - dangerous，以及带 development 标志的（比如 WRITE_SECURE_SETTINGS，这台 ROM 上就是
     *   signature|privileged|development）：pm grant 有效。
     * - 纯 signature / privileged（DEVICE_POWER、INSTALL_PACKAGES 之类）：pm grant 也补不了，
     *   只能如实报给前端，别假装成功。
     * normal 类（INTERNET、BLUETOOTH…）装完就有，不用管也不列出。
     *
     * @return {"ok":true,"pkg":..,"granted":[..],"already":[..],"unsupported":[..]}
     */
    static synchronized String grantFor(Context ctx, String pkg) {
        String r = grantFor0(ctx, pkg);
        lastGrant = r;
        return r;
    }

    /** 最近一次 grantFor 的结果 JSON（安装流程共享，供 /grantlog 和提示文案读）。 */
    private static volatile String lastGrant = "";

    static String lastGrant() {
        return lastGrant;
    }

    /** 把最近一次补权限结果压成一句话（给 toast 文案用），没补过返回空串。 */
    static String lastGrantSummary() {
        try {
            if (lastGrant.isEmpty()) {
                return "";
            }
            JSONObject o = new JSONObject(lastGrant);
            if (!o.optBoolean("ok", false)) {
                return "权限未补：" + o.optString("reason", "原因不明");
            }
            JSONArray add = o.optJSONArray("granted");
            JSONArray no = o.optJSONArray("unsupported");
            String a = join(add);
            String b = join(no);
            String s = a.isEmpty() ? "无需补权限" : ("已补权限：" + a);
            if (!b.isEmpty()) {
                s += "（补不了：" + b + "）";
            }
            return s;
        } catch (Throwable t) {
            return "";
        }
    }

    /** JSONArray 里的字符串用「、」连起来（空数组 → 空串）。 */
    private static String join(JSONArray a) {
        if (a == null) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            if (i > 0) {
                b.append("、");
            }
            b.append(a.optString(i, ""));
        }
        return b.toString();
    }

    private static synchronized String grantFor0(Context ctx, String pkg) {
        JSONObject out = new JSONObject();
        JSONArray granted = new JSONArray();
        JSONArray already = new JSONArray();
        JSONArray unsup = new JSONArray();
        try {
            out.put("pkg", pkg);
            if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) {
                out.put("ok", false);
                out.put("reason", "bad package");
                return out.toString();
            }
            if (!AdbShell.reachable()) {
                out.put("ok", false);
                out.put("reason", "adb 不可用");
                return out.toString();
            }
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
            String[] req = pi.requestedPermissions == null
                    ? new String[0] : pi.requestedPermissions;
            for (int i = 0; i < req.length; i++) {
                String p = req[i];
                String shortName = p.startsWith("android.permission.")
                        ? p.substring("android.permission.".length()) : p;
                String cmd = null;
                String op = appOp(p);
                if (op != null) {
                    if (opOk(ctx, pkg, op)) {
                        already.put(shortName);
                        continue;
                    }
                    cmd = "appops set " + pkg + " " + op + " allow";
                } else {
                    int lvl = -1;
                    boolean dev = false;
                    try {
                        PermissionInfo qi = pm.getPermissionInfo(p, 0);
                        lvl = qi.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE;
                        dev = (qi.protectionLevel & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0;
                    } catch (Throwable ignore) {
                        // 查不到保护级别就当补不了
                    }
                    if (lvl == PermissionInfo.PROTECTION_NORMAL) {
                        continue;   /* 装完就有 */
                    }
                    if (lvl != PermissionInfo.PROTECTION_DANGEROUS && !dev) {
                        unsup.put(shortName);
                        continue;
                    }
                    if (pm.checkPermission(p, pkg) == PackageManager.PERMISSION_GRANTED) {
                        already.put(shortName);
                        continue;
                    }
                    cmd = "pm grant " + pkg + " " + p;
                }
                String r = run(ctx, cmd);
                if (badOut(r)) {
                    Log.e(TAG, "grant " + shortName + " fail: "
                            + (r == null ? "无输出" : r.trim()));
                    unsup.put(shortName);
                } else {
                    granted.put(shortName);
                }
            }
            out.put("ok", true);
            out.put("granted", granted);
            out.put("already", already);
            out.put("unsupported", unsup);
            Log.e(TAG, "grantFor " + pkg + " 补[" + granted + "] 原有[" + already
                    + "] 补不了[" + unsup + "]");
        } catch (Throwable t) {
            Log.e(TAG, "grantFor " + pkg + " fail: " + t);
            try {
                out.put("ok", false);
                out.put("reason", String.valueOf(t));
            } catch (Throwable ignore) {
                // JSON 都写不进去就没辙了
            }
        }
        return out.toString();
    }

    /** 已知的 appop 类权限 → AppOps 操作名（shell 用的短名）；其余返回 null。 */
    private static String appOp(String perm) {
        if (perm.endsWith(".SYSTEM_ALERT_WINDOW")) return "SYSTEM_ALERT_WINDOW";
        if (perm.endsWith(".WRITE_SETTINGS")) return "WRITE_SETTINGS";
        if (perm.endsWith(".PACKAGE_USAGE_STATS")) return "GET_USAGE_STATS";
        if (perm.endsWith(".MANAGE_EXTERNAL_STORAGE")) return "MANAGE_EXTERNAL_STORAGE";
        if (perm.endsWith(".REQUEST_INSTALL_PACKAGES")) return "REQUEST_INSTALL_PACKAGES";
        return null;
    }

    /** 短名 → AppOpsManager.OPSTR_*：shell 用短名，Java API 只认 "android:xxx"，
     *  拿短名去查恒返回 false（会把已允许的项误报成未授权）。 */
    private static String opStr(String op) {
        if ("SYSTEM_ALERT_WINDOW".equals(op)) return AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW;
        if ("WRITE_SETTINGS".equals(op)) return AppOpsManager.OPSTR_WRITE_SETTINGS;
        if ("GET_USAGE_STATS".equals(op)) return AppOpsManager.OPSTR_GET_USAGE_STATS;
        /* 这两条 system-sdk 里才是public，用字面量（AOSP 的 op 名字就这么写） */
        if ("MANAGE_EXTERNAL_STORAGE".equals(op)) return "android:manage_external_storage";
        if ("REQUEST_INSTALL_PACKAGES".equals(op)) return "android:request_install_packages";
        return op;
    }

    /** 某个包的 appop 是否已经 allow（按它的 uid 查）。 */
    private static boolean opOk(Context ctx, String pkg, String op) {
        try {
            AppOpsManager a = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            int uid = ctx.getPackageManager().getPackageUid(pkg, 0);
            return a != null
                    && a.unsafeCheckOpNoThrow(opStr(op), uid, pkg) == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** pm grant / appops set 成功时没有输出，失败会带异常栈或 Error/Failure。 */
    private static boolean badOut(String r) {
        if (r == null) {
            return true;    /* run() 返回 null：命令根本没跑成 */
        }
        String s = r.toLowerCase();
        return s.contains("exception") || s.contains("error") || s.contains("failure")
                || s.contains("denied") || s.contains("not a changeable");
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
