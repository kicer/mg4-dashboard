package ov.dash;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.KeyEvent;

/**
 * 方向盘自定义键（★ 键）监听。
 *
 * 链路：bind com.zone.service.midwareservice/.inputext.InputExtService
 *      → transact(4) addKeyEventCallBack(IKeyEventCallback, List, int)
 *      → 服务端按键时回调 onKeyEvent / onKeyEventFlag
 *
 * 权限：zone.permission.inputext.INPUTEXT_KEY（normal，声明即可）。
 * 注：写映射的 INPUTEXT_SET 是 signature，拿不到；读事件不需要。
 */
final class SteerKey {
    private static final String TAG = "OVDASH";
    private static final String PKG = "com.zone.service.midwareservice";
    private static final String CLS = "com.zone.service.inputext.InputExtService";
    private static final String DESC = "com.zone.api.inputextmanager.IInputExtService";
    private static final String CB_DESC = "com.zone.api.inputextmanager.IKeyEventCallback";
    /**
     * 服务端回调里的键码是 keycode_app，不是 Keycode_Config.json 里的 keycode：
     * 507 = KEYCODE_SW_L_CUSTOM（左 ★），523 = KEYCODE_SW_R_CUSTOM（右 ★）。
     * 508/510 = 右←/→，512/513 = 右↑/↓，514 = 右 CENTER。
     * 这里只是候选全集，实际注册哪些由 Config.steerKeys 决定（off 的不注册）。
     */
    private static final int[] ALL = {507, 523, 508, 510, 512, 513, 514, 515};

    /** 当前模式："507"→ off / forward / consume，由 DashService 在配置重载后 apply。 */
    private static volatile java.util.Map<String, String> modes;
    /** 上次注册到服务端的键码，重注册时先按它 remove。 */
    private static volatile int[] registered;
    /** 摇杆键动态消费：true 时摇杆键（508/510/512/513/514）拦截，false 时透传。由页面控制。 */
    private static volatile boolean joystickConsume;

    /** 页面切换模式时调用，决定摇杆键消费还是透传。 */
    static void setJoystickConsume(boolean on) {
        joystickConsume = on;
    }

    /** 是否我们监听的键。不能用 Arrays.asList(int[]).contains(kc)，那会得到 List<int[]>。 */
    private static boolean isTargetKey(int kc) {
        for (int k : ALL) if (k == kc) return true;
        return false;
    }

    /** 按键回调：type 2=短按 3=长按（抬手语义） 4=长按（车厂补发的第二个 DOWN，带 LONG_PRESS）。 */
    interface KeyCb {
        void onKey(int keyCode, int type);
    }
    static volatile KeyCb onKey;

    private static Context ctx;
    private static volatile IBinder svc;

    private static final ServiceConnection CONN = new ServiceConnection() {
        public void onServiceConnected(ComponentName n, IBinder b) {
            svc = b;
            Log.e(TAG, "steer connected");
            register();
        }

        public void onServiceDisconnected(ComponentName n) {
            svc = null;
            Log.e(TAG, "steer disconnected");
        }
    };

    private SteerKey() {
    }

    static void init(Context c) {
        ctx = c.getApplicationContext();
        try {
            Intent i = new Intent();
            i.setClassName(PKG, CLS);
            boolean ok = ctx.bindService(i, CONN, 200);
            Log.e(TAG, "steer bind -> " + ok);
        } catch (Throwable t) {
            Log.e(TAG, "steer bind fail: " + t);
        }
    }

    /** 配置重载后调用：更新模式并重注册。enabled=false 时不监听任何键。bind 未完成时只记模式，连上后再 register。 */
    static void apply(boolean enabled, java.util.Map<String, String> m) {
        modes = enabled ? m : null;
        if (svc != null) {
            register();
        }
    }

    /**
     * 注册回调。第二个参数是 List&lt;EventPolicy&gt;，空列表 = 不监听任何键，
     * 所以每个键手写一个元素：mCode=键码、mType=3、mPriority=0x0F000000、mFlag=-1，
     * 后三个就是 EventPolicy(int) 构造器的默认值。
     * 注意 mPriority 不能填 0x0FFFFFFF（268435455）：服务端把该值当“透传级”，
     * 只回调 onKeyEventFlag（void 无返回），永远无法消费；低于它才走 onKeyEvent
     * 并能用返回值拦截。0x0F000000 = GRADE_15，是“可消费”里的最高档。
     * 全量 remove 旧集再 add 新集，服务端按 binder+code 去重，重复注册无副作用。
     */
    private static void register() {
        IBinder b = svc;
        if (b == null) {
            return;
        }
        java.util.ArrayList<Integer> want = new java.util.ArrayList<>();
        if (modes != null) {
            for (int code : ALL) {
                String m = modes.get(String.valueOf(code));
                if (!"off".equals(m)) {
                    want.add(code);
                }
            }
        }
        int[] to = new int[want.size()];
        for (int i = 0; i < want.size(); i++) {
            to[i] = want.get(i);
        }
        remove(b, registered);
        add(b, to);
        registered = to;
    }

    private static void add(IBinder b, int[] codes) {
        if (codes == null || codes.length == 0) {
            return;
        }
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.writeStrongBinder(CB);
            d.writeInt(codes.length);   // 列表长度
            for (int code : codes) {
                d.writeInt(1);              // 元素非空
                d.writeInt(code);           // mCode
                d.writeInt(3);              // mType
                d.writeInt(0x0F000000);     // mPriority（GRADE_15，可消费的最高档）
                d.writeInt(-1);             // mFlag
            }
            d.writeInt(0);
            boolean ok = b.transact(4, d, r, 0);
            r.readException();
            Log.e(TAG, "steer add -> " + ok + " codes=" + java.util.Arrays.toString(codes));
        } catch (Throwable t) {
            Log.e(TAG, "steer add fail: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static void remove(IBinder b, int[] codes) {
        if (codes == null || codes.length == 0) {
            return;
        }
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.writeStrongBinder(CB);
            d.writeInt(codes.length);
            for (int code : codes) {
                d.writeInt(1);
                d.writeInt(code);
                d.writeInt(3);
                d.writeInt(0x0F000000);
                d.writeInt(-1);
            }
            boolean ok = b.transact(5, d, r, 0);
            r.readException();
            Log.e(TAG, "steer remove -> " + ok + " codes=" + java.util.Arrays.toString(codes));
        } catch (Throwable t) {
            Log.e(TAG, "steer remove fail: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** 服务端回调入口：code 1 = onKeyEvent(KeyEvent)，code 2 = onKeyEventFlag(KeyEvent, int) */
    private static final IBinder CB = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != 1 && code != 2) {
                try {
                    return super.onTransact(code, data, reply, flags);
                } catch (Throwable t) {
                    return false;
                }
            }
            try {
                data.enforceInterface(CB_DESC);
                /* AIDL Parcelable 参数：先写一个 int 表示非空，再 writeToParcel。
                   code 1 = onKeyEvent(KeyEvent)：只有 [1][KeyEvent]；
                   code 2 = onKeyEventFlag(KeyEvent,int)：[1][KeyEvent][flag]。 */
                KeyEvent ev = data.readInt() != 0 ? KeyEvent.CREATOR.createFromParcel(data) : null;
                int flag = -1;
                if (code == 2) {
                    flag = data.readInt();
                }
                if (ev != null) {
                    Log.e(TAG, "steer key code=" + ev.getKeyCode()
                            + " action=" + ev.getAction() + " flag=" + flag
                            + " evFlags=" + ev.getFlags());
                    final int kc = ev.getKeyCode();
                    final int action = ev.getAction();
                    KeyCb cb = onKey;
                    boolean isTarget = isTargetKey(kc);
                    if (action == KeyEvent.ACTION_DOWN) {
                        /* 车厂长按 = 补发的第二个 DOWN（带 FLAG_LONG_PRESS），直接当 type=4；
                           第一个 DOWN 不推给页面。 */
                        if (isTarget && cb != null && (ev.getFlags() & KeyEvent.FLAG_LONG_PRESS) != 0) {
                            try { cb.onKey(kc, 4); } catch (Throwable t) { Log.e(TAG, "key4 " + t); }
                        }
                    } else if (action == KeyEvent.ACTION_UP && cb != null) {
                        /* 抬手：系统标 LONG_PRESS → type=3（页面不响应）；否则 type=2 短按 */
                        int type = (ev.getFlags() & KeyEvent.FLAG_LONG_PRESS) != 0 ? 3 : 2;
                        try { cb.onKey(kc, type); } catch (Throwable t) { Log.e(TAG, "key" + type + " " + t); }
                    }
                }
                /* 消费控制：code 1 是同步调用，服务端读返回值决定是否拦截；
                   AIDL 返回值前必须先 writeNoException，否则服务端 readException 会把
                   消费标记当异常码读，消费永不生效。code 2 是 oneway，reply 为 null 不写。 */
                if (code == 1) {
                    int kc = ev == null ? -1 : ev.getKeyCode();
                    boolean consume;
                    if (kc == 508 || kc == 510 || kc == 512 || kc == 513 || kc == 514) {
                        /* 摇杆键：由页面决定消费（拦截）还是透传 */
                        consume = joystickConsume;
                    } else {
                        /* 星星键等：按配置（consume 才消费） */
                        String m = modes == null ? null : modes.get(String.valueOf(kc));
                        consume = "consume".equals(m);
                    }
                    reply.writeNoException();
                    reply.writeInt(consume ? 1 : 0);
                }
            } catch (Throwable t) {
                Log.e(TAG, "steer cb fail: " + t);
                try {
                    if (code == 1) {
                        reply.writeNoException();
                        reply.writeInt(0);
                    }
                } catch (Throwable ignore) {
                }
            }
            return true;
        }
    };
}
