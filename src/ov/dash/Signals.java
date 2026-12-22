package ov.dash;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 信号采集器：把 zone VehicleServer 的所有可读信号打成 JSON 交给前端。
 * 协议逆向自 com.yg.clusterwall.ZoneBinder / CardataClient。
 */
final class Signals {

    private static final String TAG = "OVDASH";

    /** key 里的 pos 分隔符："SEAT_TEMPE,0" → flag=SEAT_TEMPE, pos=0 */
    private static final char POS_SEP = ',';
    /** 逗号后可带位置参数名："DOOR_OPEN_STATUS,door_position:0" → 参数名=door_position, pos=0 */
    private static final char PARAM_SEP = ':';
    private static final String DEFAULT_POS_PARAM = "hvac_position";

    /** 取 key 的原始 flag（逗号前）。没有逗号就返回原样。 */
    private static String baseFlag(String key) {
        if (key == null) {
            return null;
        }
        int i = key.indexOf(POS_SEP);
        return i < 0 ? key : key.substring(0, i);
    }

    /** 取 key 里的 pos。逗号后支持两种写法：
     *  "SEAT_TEMPE,0" → 0；"DOOR_OPEN_STATUS,door_position:0" → 冒号后的 0。
     *  没有逗号或解析失败返回 null。 */
    private static Integer posOf(String key) {
        if (key == null) {
            return null;
        }
        int i = key.indexOf(POS_SEP);
        if (i < 0 || i + 1 >= key.length()) {
            return null;
        }
        String tail = key.substring(i + 1);          /* 逗号后："0" 或 "door_position:0" */
        int c = tail.indexOf(PARAM_SEP);
        if (c >= 0) {
            tail = tail.substring(c + 1);           /* 有冒号：取冒号后的数字 */
        }
        try {
            return Integer.valueOf(tail);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 取位置参数名：逗号后有 "参数名:值" 就取参数名，否则默认 hvac_position。 */
    private static String posParamOf(String key) {
        if (key == null) {
            return DEFAULT_POS_PARAM;
        }
        int i = key.indexOf(POS_SEP);
        if (i < 0) {
            return DEFAULT_POS_PARAM;
        }
        String tail = key.substring(i + 1);
        int c = tail.indexOf(PARAM_SEP);
        return c > 0 ? tail.substring(0, c) : DEFAULT_POS_PARAM;
    }

    static final String DESC_CORE = "com.zone.api.coreservice.ICoreServiceManager";
    static final String DESC_POOL = "com.zone.api.vehicle.IBinderPool";
    static final String DESC_BMS = "com.zone.api.vehicle.function.bms.IBmsService";
    static final String DESC_COMMON = "com.zone.api.vehicle.function.vehicleCommon.IVehicleCommonService";
    static final String DESC_HVAC = "com.zone.api.vehicle.function.hvac.IHvacService";
    static final String DESC_LIGHT = "com.zone.api.vehicle.function.light.ILightService";
    static final String DESC_WINDOW = "com.zone.api.vehicle.function.window.IWindowService";
    static final String DESC_ADS = "com.zone.api.vehicle.function.ads.IAdsService";
    static final String DESC_AIR = "com.zone.api.vehicle.function.airoutlet.IAirOutletService";
    static final String DESC_BRAKE = "com.zone.api.vehicle.function.brake.IBrakeService";
    static final String DESC_DOOR = "com.zone.api.vehicle.function.doorlock.IDoorLockService";
    static final String DESC_MIRROR = "com.zone.api.vehicle.function.rearmirror.IRearMirrorService";
    static final String DESC_SEAT = "com.zone.api.vehicle.function.seat.ISeatService";
    static final String DESC_HUD = "com.zone.api.vehicle.function.hud.IHudService";
    static final String DESC_STEER = "com.zone.api.vehicle.function.steering.ISteeringService";

    static final int IDX_COMMON = 3;
    static final int IDX_HVAC = 5;
    static final int IDX_LIGHT = 6;
    static final int IDX_WINDOW = 8;
    static final int IDX_BMS = 10;
    static final int IDX_ADS = 0;
    static final int IDX_AIR = 1;
    static final int IDX_BRAKE = 2;
    static final int IDX_DOOR = 4;
    static final int IDX_MIRROR = 7;
    static final int IDX_SEAT = 9;
    static final int IDX_HUD = 11;
    static final int IDX_STEER = 12;

    private static final int TX_GET_POOL = 16;
    private static final int TX_QUERY = 1;
    private static final int TX_READ = 4;

    /** key -> {服务名, 原始信号名, 小数位}，输出给前端的字段名就是 key。 */

    private IBinder bms;
    private IBinder common;
    private IBinder hvac;
    private IBinder light;
    private IBinder window;
    private IBinder ads, air, brake, door, mirror, seat, hud, steer;

    /** keys.txt 里的动态字段：原始 key 名与所属服务。 */
    private String[] extraKeys = new String[0];
    private String[] extraSvcs = new String[0];

    /** 服务端推送过来的最新值，回调线程写、采集线程读。 */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> cache =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 保住监听器引用，否则会被 GC 回收导致回调断掉。 */
    private final java.util.List<Binder> listeners = new java.util.ArrayList<>();
    private volatile boolean subscribed;
    /** 调试用：服务端推送回调次数。 */
    static final java.util.concurrent.atomic.AtomicLong pushCount =
            new java.util.concurrent.atomic.AtomicLong();

    private static final String DESC_LISTENER = "com.zone.api.vehicle.common.listener.IDataChangeListener";
    private static final int TX_REGISTER = 1;
    private static final int TX_UNREGISTER = 2;
    private static final int TX_ON_DATA_CHANGED = 1;

    /** 推送钩子：服务端推来某个 flag 时调（binder 回调线程）。只用来发事件，别做重活。 */
    interface FlagHook {
        void onFlag(String flag);
    }
    volatile FlagHook flagHook;

    /** 推送缓存里的当前值（钩子里拼事件用） */
    Object cached(String key) {
        return cache.get(key);
    }

    /** 带 pos 的 key（如 DOOR_OPEN_STATUS + pos）的当前值，钩子里拼多路信号用 */
    Object cachedAt(String flag, int pos) {
        for (int i = 0; i < extraKeys.length; i++) {
            Integer p = posOf(extraKeys[i]);
            if (p != null && p == pos && flag.equals(baseFlag(extraKeys[i]))) {
                return cache.get(extraKeys[i]);
            }
        }
        return null;
    }

    /** 服务端数据变化回调。oneway 调用，不阻塞服务端。 */
    private final class DataListener extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != TX_ON_DATA_CHANGED) {
                return false;
            }
            try {
                data.enforceInterface(DESC_LISTENER);
                String flag = data.readString();
                if (data.readInt() != 0) {
                    data.readInt();                 // mCode
                    data.readString();              // mMessage
                    data.readString();              // className
                    Object val = data.readValue(null);
                    data.readValue(null);           // mExtra
                    if (flag != null && val != null) {
                        cache.put(flag, val);
                        /* 数组值直接拼是对象地址，只记长度 */
                        Object sv = val.getClass().isArray()
                                ? "[数组 len=" + java.lang.reflect.Array.getLength(val) + "]" : val;
                        EvtLog.add("P", flag + "=" + sv);
                        /* 带 pos 的 key（如 SEAT_TEMPE,0）推送只给原始 flag，
                           无法区分 pos，所以重新读一遍所有匹配该 flag 的 key */
                        for (int i = 0; i < extraKeys.length; i++) {
                            if (flag.equals(baseFlag(extraKeys[i])) && posOf(extraKeys[i]) != null) {
                                IBinder b = svc(extraSvcs[i]);
                                if (b == null) {
                                    continue;
                                }
                                Object pv = readExtra(b, desc(extraSvcs[i]), flag,
                                        posOf(extraKeys[i]), false, posParamOf(extraKeys[i]));
                                if (pv != null) {
                                    cache.put(extraKeys[i], pv);
                                }
                            }
                        }
                        /* 带 pos 的 key 先重读完，再叫钩子：钩子里读到的就是最新一组 */
                        FlagHook h = flagHook;
                        if (h != null) {
                            try {
                                h.onFlag(flag);
                            } catch (Throwable ignore) {
                                // 钩子异常不影响缓存
                            }
                        }
                        pushCount.incrementAndGet();
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "onDataChanged fail: " + t);
            }
            return true;
        }
    }

    /** keys.txt 的动态字段，按服务分组订阅。 */
    boolean subscribeAll() {
        java.util.Map<String, java.util.ArrayList<String>> bySvc = new java.util.HashMap<>();
        for (int i = 0; i < extraKeys.length; i++) {
            addFlag(bySvc, extraSvcs[i], extraKeys[i]);
        }
        boolean any = false;
        for (java.util.Map.Entry<String, java.util.ArrayList<String>> e : bySvc.entrySet()) {
            IBinder s = svc(e.getKey());
            if (s == null) {
                continue;
            }
            try {
                Binder l = new DataListener();
                Parcel d = Parcel.obtain();
                Parcel r = Parcel.obtain();
                try {
                    d.writeInterfaceToken(desc(e.getKey()));
                    d.writeStrongBinder(l);
                    d.writeStringList(e.getValue());
                    s.transact(TX_REGISTER, d, r, 0);
                    r.readException();
                } finally {
                    d.recycle();
                    r.recycle();
                }
                listeners.add(l);
                any = true;
                Log.e(TAG, "subscribed " + e.getKey() + " n=" + e.getValue().size());
            } catch (Throwable t) {
                Log.e(TAG, "subscribe " + e.getKey() + " fail: " + t);
            }
        }
        subscribed = any;
        return any;
    }

    private static void addFlag(java.util.Map<String, java.util.ArrayList<String>> map,
                                String svcName, String key) {
        if (svcName == null || key == null) {
            return;
        }
        java.util.ArrayList<String> l = map.get(svcName);
        if (l == null) {
            l = new java.util.ArrayList<>();
            map.put(svcName, l);
        }
        String flag = baseFlag(key);   // 订阅用原始 flag，逗号后的 pos 不发给服务端
        if (!l.contains(flag)) {
            l.add(flag);
        }
    }

    /** 订阅后先全量读一遍填缓存，否则服务端不推的 key 永远是空的。 */
    void primeCache() {
        int n = 0;
        for (int i = 0; i < extraKeys.length; i++) {
            IBinder b = svc(extraSvcs[i]);
            if (b == null) {
                continue;
            }
            Integer pos = posOf(extraKeys[i]);
            Object v = pos == null
                    ? read(b, desc(extraSvcs[i]), extraKeys[i])
                    : readExtra(b, desc(extraSvcs[i]), baseFlag(extraKeys[i]), pos, false,
                            posParamOf(extraKeys[i]));
            if (v != null) {
                cache.put(extraKeys[i], v);
                n++;
            }
        }
        Log.e(TAG, "primeCache filled=" + n + " subscribed=" + subscribed);
    }

    /** 优先取推送缓存；已订阅且 primeCache 跑过，就不再回退到同步读。 */
    private Object valueOf(String svcName, String key) {
        if (subscribed) {
            return cache.get(key);
        }
        IBinder b = svc(svcName);
        if (b == null) {
            return null;
        }
        Integer pos = posOf(key);
        return pos == null
                ? read(b, desc(svcName), key)
                : readExtra(b, desc(svcName), baseFlag(key), pos, false, posParamOf(key));
    }

    boolean bind(String pkg) {
        IBinder core = core();
        IBinder pool = pool(core, pkg);
        if (pool == null) {
            Log.e(TAG, "pool null");
            return false;
        }
        common = query(pool, IDX_COMMON, DESC_COMMON);
        hvac = query(pool, IDX_HVAC, DESC_HVAC);
        light = query(pool, IDX_LIGHT, DESC_LIGHT);
        window = query(pool, IDX_WINDOW, DESC_WINDOW);
        bms = query(pool, IDX_BMS, DESC_BMS);
        ads = query(pool, IDX_ADS, DESC_ADS);
        air = query(pool, IDX_AIR, DESC_AIR);
        brake = query(pool, IDX_BRAKE, DESC_BRAKE);
        door = query(pool, IDX_DOOR, DESC_DOOR);
        mirror = query(pool, IDX_MIRROR, DESC_MIRROR);
        seat = query(pool, IDX_SEAT, DESC_SEAT);
        hud = query(pool, IDX_HUD, DESC_HUD);
        steer = query(pool, IDX_STEER, DESC_STEER);
        Log.e(TAG, "signals bound bms=" + (bms != null) + " common=" + (common != null)
                + " hvac=" + (hvac != null) + " light=" + (light != null));
        return bms != null;
    }

    /** 从 files/keys.txt 加载动态字段，每行 KEY|service。 */
    void loadExtra(java.io.File dir) {
        java.io.File f = new java.io.File(dir, "keys.txt");
        if (!f.exists()) {
            Log.e(TAG, "loadExtra: keys.txt not found");
            return;
        }
        java.util.List<String> ks = new java.util.ArrayList<>();
        java.util.List<String> ss = new java.util.ArrayList<>();
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.length() == 0 || line.startsWith("#")) {
                        continue;
                    }
                    int p = line.indexOf('|');
                    if (p <= 0) {
                        continue;
                    }
                    ks.add(line.substring(0, p).trim());
                    /* 第 3 段是中文备注（可选），服务名取到下一个 | 为止 */
                    String rest = line.substring(p + 1);
                    int q = rest.indexOf('|');
                    ss.add((q < 0 ? rest : rest.substring(0, q)).trim());
                }
            } finally {
                br.close();
            }
        } catch (Throwable t) {
            Log.e(TAG, "loadExtra fail: " + t);
        }
        extraKeys = ks.toArray(new String[0]);
        extraSvcs = ss.toArray(new String[0]);
        Log.e(TAG, "extra keys loaded=" + extraKeys.length);
    }

    /** 采集全部信号，返回 JSON。取不到的值不出现在 JSON 里。 */
    JSONObject collect(LocationManager lm, Context ctx) {
        JSONObject o = new JSONObject();
        try {
            float alt = altitude(lm);
            if (!Float.isNaN(alt)) {
                o.put("alt", round(alt, 0));
            }
            putGps(o, lm);
        } catch (Throwable ignore) {
            // GPS 不可用
        }
        for (int i = 0; i < extraKeys.length; i++) {
            try {
                Object v = valueOf(extraSvcs[i], extraKeys[i]);
                if (v == null) {
                    continue;                    /* SDK 明确说没数据，字段不出现在 JSON 里 */
                }
                float fv = f(v);
                if (Float.isNaN(fv) || Float.isInfinite(fv)) {
                    continue;                    /* 非数值当无数据，别让 NaN 把 put 抛异常 */
                }
                /* 一定要 Float.valueOf() 装箱：JSONObject 没有 put(String,float) 重载，
                 * 直接传 float 会被拓宽成 double 去匹配 put(String,double)，
                 * 存进去是 Double，输出就变成 88.9000015258789 了。 */
                /* 字段名里的逗号换成下划线：keys.txt 用 "SEAT_TEMPE,0" 编码 pos，
                   JSON 输出成 "SEAT_TEMPE_0"，前端取字段更方便 */
                /* 字段名：逗号换成下划线。带 pos 的 key 用 baseFlag + "_" + pos，
                   这样 "DOOR_OPEN_STATUS,door_position:0" 输出成干净的 "DOOR_OPEN_STATUS_0"，
                   不把参数名带进字段名。 */
                Integer outPos = posOf(extraKeys[i]);
                String outKey = outPos == null ? extraKeys[i]
                        : baseFlag(extraKeys[i]) + "_" + outPos;
                o.put(outKey, Float.valueOf(fv));
            } catch (Throwable ignore) {
                // 单个字段失败不影响其他
            }
        }
        // 媒体信息：优先用车机媒体中心（蓝牙场景只有它有歌名），退化到 MediaSession
        try {
            String mt = MediaCenterReader.title;
            String ma = MediaCenterReader.artist;
            String mal = MediaCenterReader.album;
            if (mt == null || mt.isEmpty()) {
                mt = MediaListener.title;
            }
            if (ma == null || ma.isEmpty()) {
                ma = MediaListener.artist;
            }
            if (mal == null || mal.isEmpty()) {
                mal = MediaListener.album;
            }
            if (mt != null && !mt.isEmpty()) {
                o.put("mediaTitle", mt);
            }
            if (ma != null && !ma.isEmpty()) {
                o.put("mediaArtist", ma);
            }
            if (mal != null && !mal.isEmpty()) {
                o.put("mediaAlbum", mal);
            }
            if (MediaCenterReader.kind != null && !MediaCenterReader.kind.isEmpty()) {
                o.put("mediaSource", MediaCenterReader.kind);
            }
            int st = MediaListener.playing;
            if (st == 0 && ctx != null) {
                /* 网易云这类车机 app 只往私有 MediaCenter 写数据，
                 * 不注册标准 MediaSession（实测 sessions 里只有一个 state=-1 的空壳），
                 * 拿不到 PlaybackState 时退一步问系统：现在有没有音乐在放 */
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null && am.isMusicActive()) {
                    st = 3;                       /* PlaybackState.STATE_PLAYING */
                }
            }
            o.put("mediaPlaying", st);
            /* 播放进度（毫秒），歌词行高亮用 */
            o.put("mediaPos", MediaCenterReader.progress);
        } catch (Throwable ignore) {
            // JSON 构造失败不影响其他字段
        }
        try {
            /* 设备标识与车型信息：都从只读 system property 取，无权限要求。
               Build.SERIAL 在 Android 11 需特权，统一用 SystemProperties.get。 */
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method gm = sp.getMethod("get", String.class);
            String sn = (String) gm.invoke(null, "ro.serialno");
            if (sn != null && !sn.isEmpty()) {
                o.put("deviceId", sn);
            }
            String model = (String) gm.invoke(null, "ro.product.model");
            if (model != null && !model.isEmpty()) {
                o.put("deviceModel", model);
            }
            String build = (String) gm.invoke(null, "ro.build.display.id");
            if (build != null && !build.isEmpty()) {
                o.put("deviceBuild", build);
            }
            String date = (String) gm.invoke(null, "ro.build.date");
            if (date != null && !date.isEmpty()) {
                o.put("deviceDate", date);
            }
        } catch (Throwable ignore) {
            // 读不到就不放这些字段
        }
        try {
            o.put("_ts", System.currentTimeMillis());
        } catch (Throwable ignore) {
            // 不可能失败
        }
        return o;
    }

    /** 写无线充电面板开关：transact 7，参数 1=开 0=关。 */
    static int wcSet(String pkg, int v) {
        IBinder b = pool(core(), pkg, "WirelessChargeService");
        if (b == null) {
            return -998;
        }
        android.os.Parcel d = android.os.Parcel.obtain();
        android.os.Parcel r = android.os.Parcel.obtain();
        try {
            d.writeInterfaceToken("com.zone.api.wirelesscharge.IWirelessChargeBinder");
            d.writeInt(v);
            b.transact(7, d, r, 0);
            r.readException();
            return 0;
        } catch (Throwable t) {
            Log.e(TAG, "wcSet fail: " + t);
            return -999;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    void probePool(String pkg) {
        IBinder pool = pool(core(), pkg);
        if (pool == null) {
            Log.e(TAG, "probe: pool null");
            return;
        }
        Log.e(TAG, "probe: scanning idx 0..39");
        for (int i = 0; i < 40; i++) {
            IBinder b = query(pool, i, null);
            if (b == null) {
                continue;
            }
            String desc;
            try {
                desc = b.getInterfaceDescriptor();
            } catch (Throwable t) {
                desc = "err:" + t;
            }
            Log.e(TAG, "probe idx=" + i + " desc=" + desc);
        }
        Log.e(TAG, "probe: done");
    }

    /** 调试：对每个候选 key 遍历全部子服务，找出能读到值的那个。 */
    void scanKeys(String pkg, String[] keys, java.io.File out) {
        IBinder pool = pool(core(), pkg);
        if (pool == null) {
            Log.e(TAG, "scan: pool null");
            return;
        }
        final int N = 13;
        IBinder[] svcs = new IBinder[N];
        String[] descs = new String[N];
        for (int i = 0; i < N; i++) {
            IBinder b = query(pool, i, null);
            svcs[i] = b;
            try {
                descs[i] = b == null ? null : b.getInterfaceDescriptor();
            } catch (Throwable t) {
                descs[i] = null;
            }
        }
        StringBuilder sb = new StringBuilder();
        int hit = 0;
        for (String k : keys) {
            /* key 可能是 "SEAT_TEMPE,0" 这种带 pos 的写法：拆成 flag + pos，
               用 readExtra 带 extra 读；直接串传进去服务端不认，而且也没带 pos */
            String flag = baseFlag(k);
            Integer pos = posOf(k);
            for (int i = 0; i < N; i++) {
                if (svcs[i] == null || descs[i] == null) {
                    continue;
                }
                Object v = pos == null
                        ? read(svcs[i], descs[i], flag)
                        : readExtra(svcs[i], descs[i], flag, pos, false);
                if (v == null) {
                    continue;
                }
                sb.append(k).append('|').append(i).append('|')
                        .append(shortName(descs[i])).append('|')
                        .append(f(v)).append('\n');
                hit++;
                break;
            }
        }
        Log.e(TAG, "scan done hits=" + hit + " total=" + keys.length);
        java.io.Writer w = null;
        try {
            w = new java.io.FileWriter(out);
            w.write(sb.toString());
        } catch (Throwable t) {
            Log.e(TAG, "scan write fail: " + t);
        } finally {
            if (w != null) {
                try {
                    w.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static String shortName(String desc) {
        if (desc == null) {
            return "?";
        }
        String[] p = desc.split("\\.");
        return p.length >= 2 ? p[p.length - 2] : desc;
    }

    private static void putNum(JSONObject o, String key, Object v) {
        if (!(v instanceof Number)) {
            return;
        }
        float f = ((Number) v).floatValue();
        if (Float.isNaN(f) || Float.isInfinite(f)) {
            return;
        }
        try {
            /* 同上：必须装箱成 Float，否则会被拓宽成 double 再序列化，
             * hdop 又变回 5.599999904632568 */
            o.put(key, Float.valueOf(f));
        } catch (Throwable ignore) {
            // 单个字段失败不影响其他
        }
    }

    private static double round(float f, int dp) {
        double p = Math.pow(10, dp);
        return Math.round(f * p) / p;
    }

    private IBinder svc(String name) {
        switch (name) {
            case "bms":
                return bms;
            case "common":
            case "vehicleCommon":
                return common;
            case "hvac":
                return hvac;
            case "light":
                return light;
            case "window":
                return window;
            case "ads":
                return ads;
            case "doorlock":
                return door;
            case "seat":
                return seat;
            case "hud":
                return hud;
            case "steering":
                return steer;
            case "brake":
                return brake;
            case "airoutlet":
                return air;
            case "rearmirror":
                return mirror;
            default:
                return null;
        }
    }

    private String desc(String name) {
        switch (name) {
            case "bms":
                return DESC_BMS;
            case "common":
            case "vehicleCommon":
                return DESC_COMMON;
            case "hvac":
                return DESC_HVAC;
            case "light":
                return DESC_LIGHT;
            case "window":
                return DESC_WINDOW;
            case "ads":
                return DESC_ADS;
            case "doorlock":
                return DESC_DOOR;
            case "seat":
                return DESC_SEAT;
            case "hud":
                return DESC_HUD;
            case "steering":
                return DESC_STEER;
            case "brake":
                return DESC_BRAKE;
            case "airoutlet":
                return DESC_AIR;
            case "rearmirror":
                return DESC_MIRROR;
            default:
                return DESC_COMMON;
        }
    }

    /**
     * 高度。车机上没有可用的高度信号 —— 以前试的 8 个候选 key
     * (ALTITUDE/GPS_ALTITUDE/VEHICLE_ALTITUDE/...) 实测全部读不到，
     * data.json 里一个都没出现过，所以只走 GPS。
     */
    float altitude(LocationManager lm) {
        if (lm == null) {
            return Float.NaN;
        }
        try {
            Location best = null;
            for (String p : new String[]{"gps", "network"}) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && l.hasAltitude() && (best == null || l.getTime() > best.getTime())) {
                    best = l;
                }
            }
            return best != null ? (float) best.getAltitude() : Float.NaN;
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    /** GPS 全量信息。一次 getLastKnownLocation 快照，不持续定位。 */
    private void putGps(JSONObject o, LocationManager lm) {
        if (lm == null) {
            return;
        }
        Location best = null;
        boolean denied = false;
        try {
            for (String p : new String[]{"gps", "network"}) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) {
                    best = l;
                }
            }
        } catch (SecurityException se) {
            denied = true;               /* 真没权限，和「有权限但没定上位」不是一回事 */
        } catch (Throwable t) {
            return;
        }
        try {
            /* 权限和定位状态分开给：权限被收回才提示去授权，
             * 有权限只是还没定上位就只说等待，否则地库里也会喊「打开设置页授权」 */
            o.put("gpsPerm", !denied);
            o.put("gpsFix", best != null);
            if (best == null) {
                return;
            }
            o.put("lat", round((float) best.getLatitude(), 6));
            o.put("lon", round((float) best.getLongitude(), 6));
            if (best.hasSpeed()) {
                o.put("gpsSpeed", round(best.getSpeed() * 3.6f, 1));   // m/s → km/h
            }
            if (best.hasBearing()) {
                o.put("bearing", round(best.getBearing(), 0));
            }
            if (best.hasAccuracy()) {
                o.put("hAcc", round(best.getAccuracy(), 0));
            }
            if (best.hasVerticalAccuracy()) {
                o.put("vAcc", round(best.getVerticalAccuracyMeters(), 0));
            }
            // GPS 时间来自卫星，和系统时钟有偏差，可能为负，取绝对值
            long age = (System.currentTimeMillis() - best.getTime()) / 1000;
            o.put("gpsAge", Math.abs(age));
            Bundle ex = best.getExtras();
            if (ex != null) {
                // extras 里的类型不确定，统一按 Number 处理，避免 ClassCastException 把整个 GPS 块拖死
                putNum(o, "sats", ex.get("satellites"));
                putNum(o, "cn0", ex.get("meanCn0"));
                putNum(o, "gpsStatus", ex.get("gpsStatus"));
                putNum(o, "hdop", ex.get("hdop"));
            }
        } catch (Throwable ignore) {
            // GPS 字段失败不影响其他
        }
    }

    // ---------------- binder ----------------

    private static IBinder core() {
        try {
            return (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class)
                    .invoke(null, "service.coreservicemanagerservice");
        } catch (Throwable t) {
            return null;
        }
    }

    private static IBinder pool(IBinder core, String pkg) {
        return pool(core, pkg, "VehicleServerService");
    }

    /** 核心服务按名字分发 binder，服务名不止 VehicleServerService。 */
    private static IBinder pool(IBinder core, String pkg, String name) {
        if (core == null) {
            return null;
        }
        android.os.Parcel d = android.os.Parcel.obtain();
        android.os.Parcel r = android.os.Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC_CORE);
            d.writeString(pkg);
            d.writeString(name);
            d.writeString("");
            core.transact(TX_GET_POOL, d, r, 0);
            r.readException();
            return r.readStrongBinder();
        } catch (Throwable t) {
            return null;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static IBinder query(IBinder pool, int idx, String desc) {
        if (pool == null) {
            return null;
        }
        android.os.Parcel d = android.os.Parcel.obtain();
        android.os.Parcel r = android.os.Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC_POOL);
            d.writeInt(idx);
            pool.transact(TX_QUERY, d, r, 0);
            r.readException();
            return r.readStrongBinder();
        } catch (Throwable t) {
            return null;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    static Object read(IBinder svc, String desc, String key) {
        return readExtra(svc, desc, key, null, false);
    }

    /** 兼容旧调用：位置参数名默认 hvac_position（空调那些）。 */
    static Object readExtra(IBinder svc, String desc, String key, Integer pos, boolean asInt) {
        return readExtra(svc, desc, key, pos, asInt, DEFAULT_POS_PARAM);
    }

    /**
     * 读某个 flag，可带位置 extra：extra 塞 {"posParam": pos}。
     * pos=null 时和原 read() 完全一样。
     * posParam 由 keys.txt 的逗号后 "参数名:值" 决定（如 door_position），默认 hvac_position。
     * asInt=true 时用 Integer 占位（IntResult 用），否则 Float（FloatResult 用）。
     */
    static Object readExtra(IBinder svc, String desc, String key, Integer pos, boolean asInt,
                            String posParam) {
        if (svc == null) {
            return null;
        }
        android.os.Parcel d = android.os.Parcel.obtain();
        android.os.Parcel r = android.os.Parcel.obtain();
        try {
            d.writeInterfaceToken(desc);
            d.writeString(key);
            d.writeInt(1);
            d.writeInt(2000);
            d.writeString(null);
            d.writeString(asInt
                    ? "com.zone.api.vehicle.common.result.IntResult"
                    : "com.zone.api.vehicle.common.result.FloatResult");
            d.writeValue(asInt ? Integer.valueOf(0) : Float.valueOf(0f));
            if (pos == null) {
                d.writeValue(null);
            } else {
                java.util.HashMap<String, Object> extra = new java.util.HashMap<>();
                extra.put(posParam == null ? DEFAULT_POS_PARAM : posParam, pos);
                d.writeValue(extra);
            }
            svc.transact(TX_READ, d, r, 0);
            r.readException();
            int ret = r.readInt();
            int has = r.readInt();
            if (ret != 2000 || has == 0) {
                return null;
            }
            r.readInt();
            r.readString();
            r.readString();
            return r.readValue(Signals.class.getClassLoader());
        } catch (Throwable t) {
            Log.e(TAG, "readExtra " + key + " pos=" + pos + " fail: " + t);
            return null;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** Number -> float，非数值返回 NaN。 */
    static float f(Object o) {
        return o instanceof Number ? ((Number) o).floatValue() : Float.NaN;
    }

    private Signals() {
    }

    static Signals create() {
        return new Signals();
    }
}
