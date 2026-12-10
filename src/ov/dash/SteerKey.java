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
     */
    private static final int[] KEY_CODES = {507, 523};

    /** 按键回调：flag 是自定义键当前的功能值（-1 = 未设置/无功能） */
    interface KeyCb {
        void onKey(int keyCode, int flag, boolean down);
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

    /**
     * 注册回调。第二个参数是 List&lt;EventPolicy&gt;，空列表 = 不监听任何键，
     * 所以每个键手写一个元素：mCode=键码、mType=3、mPriority=0x0FFFFFFF、mFlag=-1，
     * 后三个就是 EventPolicy(int) 构造器的默认值。
     */
    private static void register() {
        IBinder b = svc;
        if (b == null) {
            return;
        }
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.writeStrongBinder(CB);
            d.writeInt(KEY_CODES.length);   // 列表长度
            for (int code : KEY_CODES) {
                d.writeInt(1);              // 元素非空
                d.writeInt(code);           // mCode
                d.writeInt(3);              // mType
                d.writeInt(0x0FFFFFFF);     // mPriority
                d.writeInt(-1);             // mFlag
            }
            d.writeInt(0);
            boolean ok = b.transact(4, d, r, 0);
            r.readException();
            Log.e(TAG, "steer register -> " + ok + " codes=507,523");
        } catch (Throwable t) {
            Log.e(TAG, "steer register fail: " + t);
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
                /* AIDL 的 Parcelable 参数：先写一个 int 表示非空，再 writeToParcel */
                KeyEvent ev = data.readInt() != 0 ? KeyEvent.CREATOR.createFromParcel(data) : null;
                data.readInt();
                int flag = code == 2 ? data.readInt() : -1;
                if (ev != null) {
                    Log.e(TAG, "steer key code=" + ev.getKeyCode()
                            + " action=" + ev.getAction() + " flag=" + flag);
                    KeyCb cb = onKey;
                    if (cb != null) {
                        cb.onKey(ev.getKeyCode(), flag, ev.getAction() == KeyEvent.ACTION_DOWN);
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "steer cb fail: " + t);
            }
            return true;
        }
    };
}
