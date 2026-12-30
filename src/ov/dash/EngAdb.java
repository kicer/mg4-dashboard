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

/**
 * 车机的 adb 开关在工程模式服务里（不是 setprop）：
 * bind EngineeringModeService → IEngineeringMode.getService("settings") 拿 ISettingsManager
 * → ISettingsManager.setAdbStatus(1)（transact 6，get 是 7）。
 * 照 MG4X 工具箱的原版逻辑：最多 12 次，每次下发后回读 getAdbStatus，一致算成功，
 * 否则 sleep 300ms 重试。任何一步失败都只返回 false（打日志），调用方继续走原来的逻辑。
 */
final class EngAdb {
    private static final String TAG = "OVDASH";
    private static final String PKG = "com.zone.hmi.engineeringmode";
    private static final String SVC = "com.zone.service.engineeringmode.EngineeringModeService";
    private static final String D_ENG = "com.zone.api.engineeringmode.IEngineeringMode";
    private static final String D_SET = "com.zone.api.engineeringmode.ISettingsManager";
    private static final int TRY_MAX = 12;      /* 原版：最多 12 次 */
    private static final int TRY_GAP_MS = 300;  /* 原版：每次间隔 300ms */

    private EngAdb() {
    }

    /** 开 adb（= set(ctx, true)）。 */
    static boolean enable(Context ctx) {
        return set(ctx, true);
    }

    /** 关 adb（= set(ctx, false)）；MG4X 上会把 USB 角色切回主机（U 盘回来）。 */
    static boolean disable(Context ctx) {
        return set(ctx, false);
    }

    /** 通过工程模式设 adb 开关；成功返回 true。最多等 8 秒绑定。 */
    static boolean set(Context ctx, boolean on) {
        final IBinder[] got = new IBinder[1];
        final CountDownLatch latch = new CountDownLatch(1);
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName n, IBinder b) {
                got[0] = b;
                latch.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName n) {
                // 绑上之后的断开用不到，忽略
            }
        };
        boolean bound = false;
        try {
            Intent it = new Intent().setComponent(new ComponentName(PKG, SVC));
            bound = ctx.bindService(it, conn, Context.BIND_AUTO_CREATE);
            Log.e(TAG, "eng bind=" + bound);
            if (!bound) {
                return false;
            }
            if (!latch.await(8, TimeUnit.SECONDS) || got[0] == null) {
                Log.e(TAG, "eng bind 超时/回调 null");
                return false;
            }
            IBinder settings = getService(got[0], "settings");
            if (settings == null) {
                Log.e(TAG, "eng getService(settings)=null");
                return false;
            }
            boolean ok = setAdbStatusRetry(settings, on);
            Log.e(TAG, "eng setAdbStatus(" + on + ") -> " + ok);
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "eng adb fail: " + t);
            return false;
        } finally {
            if (bound) {
                try {
                    ctx.unbindService(conn);
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    /** IEngineeringMode.getService(name)，transact 1。 */
    private static IBinder getService(IBinder eng, String name) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_ENG);
            d.writeString(name);
            eng.transact(1, d, r, 0);
            r.readException();
            return r.readStrongBinder();
        } catch (Throwable t) {
            Log.e(TAG, "eng getService fail: " + t);
            return null;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** 照原版：最多 12 次，每次下发后回读 getAdbStatus，一致算成功，否则 sleep 300ms。 */
    private static boolean setAdbStatusRetry(IBinder settings, boolean on) {
        int want = on ? 1 : 0;
        for (int i = 1; i <= TRY_MAX; i++) {
            boolean tr = setAdbStatus(settings, on);
            int got = getAdbStatus(settings);
            Log.e(TAG, "eng setAdbStatus(" + on + ") 第 " + i + " 次 transact=" + tr
                    + " 回读=" + got);
            if (got == want) {
                return true;
            }
            try {
                Thread.sleep(TRY_GAP_MS);
            } catch (InterruptedException ignore) {
                // ignore
            }
        }
        return false;
    }

    /** ISettingsManager.getAdbStatus()，transact 7，返回 int（1=开 0=关，异常/-1 = 失败）。 */
    private static int getAdbStatus(IBinder settings) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_SET);
            settings.transact(7, d, r, 0);
            r.readException();
            return r.readInt();
        } catch (Throwable t) {
            Log.e(TAG, "eng getAdbStatus fail: " + t);
            return -1;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** ISettingsManager.setAdbStatus(on)，transact 6（getAdbStatus 是 7）。 */
    private static boolean setAdbStatus(IBinder settings, boolean on) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_SET);
            d.writeInt(on ? 1 : 0);
            boolean ok = settings.transact(6, d, r, 0);
            r.readException();
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "eng setAdbStatus fail: " + t);
            return false;
        } finally {
            d.recycle();
            r.recycle();
        }
    }
}
