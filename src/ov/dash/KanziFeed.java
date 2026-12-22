package ov.dash;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 调试用：往 kanziservice 的 DataService（IDataInterface）灌 kanzi 数据模型的值。
 *  setData* 是「发布 → fan-out 给注册过的监听者」，第 1 个参数传空串 = 广播给全部。
 *  transaction code 从 com.zone.service.pilotview.d（Stub）的 onTransact 解出。 */
final class KanziFeed {
    private static final String TAG = "OVDASH";
    private static final String PKG = "com.zone.service.pilotkanziservice";
    private static final String ACTION = "com.zone.service.pilotview.aidl.DataService";
    private static final String DESC = "com.zone.service.pilotview.IDataInterface";
    private static final int TX_INT = 1, TX_BOOL = 2, TX_DOUBLE = 3, TX_STRING = 4;

    private static IBinder binder;

    private static synchronized IBinder bind(Context ctx) throws Exception {
        if (binder != null && binder.isBinderAlive()) {
            return binder;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final IBinder[] got = new IBinder[1];
        ServiceConnection sc = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) {
                got[0] = s;
                latch.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName n) {
            }
        };
        Intent it = new Intent(ACTION);
        it.setPackage(PKG);
        if (!ctx.bindService(it, sc, Context.BIND_AUTO_CREATE)) {
            throw new IllegalStateException("bindService=false");
        }
        if (!latch.await(3, TimeUnit.SECONDS) || got[0] == null) {
            try { ctx.unbindService(sc); } catch (Throwable ignore) { }
            throw new IllegalStateException("bind timeout");
        }
        binder = got[0];
        return binder;
    }

    /** t: i=int, f=double, b=bool, s=string；key 形如 Cluster.PilotView.Lane.CruiseLaneStatus */
    static String set(Context ctx, String key, String t, String v) {
        try {
            IBinder b = bind(ctx);
            Parcel in = Parcel.obtain();
            Parcel out = Parcel.obtain();
            int code;
            try {
                in.writeInterfaceToken(DESC);
                in.writeString("");        /* 空 = 广播给所有注册过的 listener */
                in.writeString(key);
                if ("i".equals(t)) {
                    code = TX_INT;
                    in.writeInt((int) Double.parseDouble(v));
                } else if ("b".equals(t)) {
                    code = TX_BOOL;
                    in.writeInt("1".equals(v) || "true".equals(v) ? 1 : 0);
                } else if ("f".equals(t)) {
                    code = TX_DOUBLE;
                    in.writeDouble(Double.parseDouble(v));
                } else {
                    code = TX_STRING;
                    in.writeString(v);
                }
                b.transact(code, in, out, 0);
                out.readException();
            } finally {
                in.recycle();
                out.recycle();
            }
            return "{\"ok\":true}";
        } catch (Throwable e) {
            Log.e(TAG, "kanzi feed fail: " + e);
            return "{\"ok\":false,\"error\":\"" + e.toString().replace('"', '\'') + "\"}";
        }
    }
}
