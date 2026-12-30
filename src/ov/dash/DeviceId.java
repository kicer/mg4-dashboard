package ov.dash;

import android.content.Context;
import android.provider.Settings;

/**
 * 设备/固件标识统一出口：
 *  - deviceId：ro.serialno 优先，读不到回退 Settings.Secure.ANDROID_ID。
 *    MG4X（ro.product.model=zs3em_mce）上 app 域读 ro.serialno 被 SELinux 挡，拿到空串，
 *    于是落到 ANDROID_ID（按设备 + 签名密钥 + 用户生成，恢复出厂会变）。
 *  - buildId ：ro.build.display.id（更新 URL 的 uuid、主题适配的车型标识）
 *  - buildDate：ro.build.date（固件编译时间）
 *
 * 结果缓存：同一进程只解析一次，避免 /json 这类高频调用反复读属性，
 * 也避免两次取值落到不同来源上。
 */
final class DeviceId {

    private static volatile String cached;
    private static volatile String buildId;
    private static volatile String buildDate;

    private DeviceId() {
    }

    /** 解析设备标识，取不到返回空串。 */
    static String get(Context ctx) {
        String v = cached;
        if (v != null) {
            return v;
        }
        v = serialnoProp();
        if (v.isEmpty() && ctx != null) {
            v = androidId(ctx);
        }
        if (!v.isEmpty()) {
            cached = v;
        }
        return v;
    }

    /** 固件标识 ro.build.display.id（更新 URL 的 uuid、主题适配的车型标识）。 */
    static String buildId() {
        String v = buildId;
        if (v == null) {
            v = prop("ro.build.display.id");
            buildId = v;
        }
        return v;
    }

    /** 固件编译时间 ro.build.date。 */
    static String buildDate() {
        String v = buildDate;
        if (v == null) {
            v = prop("ro.build.date");
            buildDate = v;
        }
        return v;
    }

    /** 车型标识 ro.product.model（= Build.MODEL；MG4=ah4，MG4X=zs3em_mce）。 */
    static String model() {
        String m = android.os.Build.MODEL;
        return m == null ? "" : m.trim();
    }

    /** 车型：MG4 / MG4X（按 Build.MODEL 判：ah4 → MG4，zs3em_mce → MG4X）；其它车型返回原值。 */
    static String type() {
        String m = model();
        String l = m.toLowerCase();
        if (l.startsWith("zs3")) {
            return "MG4X";
        }
        if (l.startsWith("ah4")) {
            return "MG4";
        }
        return m;
    }

    /** 直接读只读属性；app 域在 MG4X 上通常得到空串。 */
    private static String serialnoProp() {
        return prop("ro.serialno");
    }

    /** 只读 property，取不到返回空串。 */
    private static String prop(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method gm = sp.getMethod("get", String.class);
            String s = (String) gm.invoke(null, key);
            return s == null ? "" : s.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 兜底：ANDROID_ID，无需权限。 */
    private static String androidId(Context ctx) {
        try {
            String id = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ANDROID_ID);
            return id == null ? "" : id.trim();
        } catch (Throwable t) {
            return "";
        }
    }
}
