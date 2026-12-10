package ov.dash;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * 车机媒体中心数据源。
 *
 * 走车厂私有 AIDL：bind com.zone.service.mediacenter.MediaCenterService，
 * transact(21) 一次返回 播放源 + 歌名 + 歌手 + 专辑 + 时长。
 *
 * 只被动调用（由 MediaListener 的事件触发），自身不轮询。
 */
final class MediaCenterReader {

    private static final String TAG = "OVDASH";
    private static final String PKG = "com.zone.service.mediacenter";
    private static final String CLS = "com.zone.service.mediacenter.MediaCenterService";
    private static final String DESC = "com.zone.api.mediacenter.IMediaService";
    /** 歌词回调接口，transact(26) getCurMusicLrc 的第二个参数。 */
    private static final String LYRIC_DESC =
            "com.zone.api.mediacenter.callback.kuwo.IMusicLycListener";
    /** 持续监听回调：transact(15) 注册，服务端主动推进度和歌词。 */
    private static final String CTRL_DESC =
            "com.zone.api.mediacenter.callback.IMediaControllerListener";

    static volatile String title = "";
    static volatile String artist = "";
    static volatile String album = "";
    /** 播放源：bt / radio / local ... */
    static volatile String kind = "";
    static volatile long durationMs;

    /** 当前歌曲歌词行，服务端回调内容原样保存（LRC 原文或已拆好的行）。 */
    static volatile List<String> lyrics = new ArrayList<>();
    /** 每行对应的毫秒时间戳，与 lyrics 一一对应。 */
    static volatile List<Long> lyricTimes = new ArrayList<>();
    /** 回调里的 resultCode，0/2000 一般代表成功。 */
    static volatile int lyricCode = -1;
    /** 歌词就绪通知，由 DashService 设置（切主线程推 JS）。 */
    static volatile Runnable onLyricReady;
    /** 当前播放进度（秒），从 MediaDataItem.mPlayedSecs 精确取出。 */
    static volatile int playedSecs = -1;
    /** 当前播放进度，由 onProgressChanged 推送（单位待测）。 */
    static volatile int progress = -1;
    /** 已请求过歌词的歌名，避免同一首反复请求。 */
    private static volatile String lyricFor = "";
    private static volatile long lyricLastReq;
    /** 上次拿到的歌词是否有效（含非空行）。服务端异步加载，首次可能全是空。 */
    private static volatile boolean lyricOk;

    private static Context ctx;
    private static volatile IBinder svc;
    private static volatile boolean binding;
    private static long lastBind;

    private static final ServiceConnection CONN = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName cn, IBinder b) {
            svc = b;
            binding = false;
            Log.e(TAG, "mediacenter connected");
            registerCallback();
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName cn) {
            svc = null;
            binding = false;
        }
    };

    private MediaCenterReader() {
    }

    /** 歌词回调：receivedMusicLrc(int, List<String>)，唯一方法，code=1。 */
    private static final IBinder LYRIC_BINDER = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == 1) {
                data.enforceInterface(LYRIC_DESC);
                int ret = data.readInt();
                /*
                 * AIDL 声明 List<String>，实际传的是 List<LrcContent>。
                 * LrcContent = { String mContent; long mTime; }，走 writeTypedList：
                 *   int N, 每个元素 int(1) + writeString + writeLong
                 * 用 createStringArrayList 会错位（每 3 个槽才碰对一次文本），所以手动读。
                 */
                int n = data.readInt();
                ArrayList<String> texts = new ArrayList<>();
                ArrayList<Long> times = new ArrayList<>();
                if (n > 0 && n < 5000) {
                    for (int i = 0; i < n; i++) {
                        int marker = data.readInt();
                        if (marker == 0) {
                            continue;
                        }
                        String c = data.readString();
                        long t = data.readLong();
                        texts.add(c == null ? "" : c);
                        times.add(t);
                    }
                }
                ArrayList<String> list = texts;
                lyricTimes = times;
                lyricCode = ret;
                lyrics = list == null ? new ArrayList<String>() : list;
                lyricOk = lyricValid(lyrics);
                Runnable cb = onLyricReady;
                if (cb != null) {
                    try {
                        cb.run();
                    } catch (Throwable ignore) {
                        // 推送异常不影响数据本身
                    }
                }
                return true;
            }
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable t) {
                return false;
            }
        }
    };

    /**
     * 读 writeTypedList 的 List<LrcContent>：int N，每个元素 int(1)+writeString+writeLong。
     * 返回文本行，时间戳写进 lyricTimes。
     */
    private static List<String> readLrcList(Parcel data) {
        ArrayList<String> texts = new ArrayList<>();
        ArrayList<Long> times = new ArrayList<>();
        int n = data.readInt();
        if (n > 0 && n < 5000) {
            for (int i = 0; i < n; i++) {
                int marker = data.readInt();
                if (marker == 0) {
                    continue;
                }
                String c = data.readString();
                long t = data.readLong();
                texts.add(c == null ? "" : c);
                times.add(t);
            }
        }
        lyricTimes = times;
        return texts;
    }

    /**
     * 持续监听：transact(15) 注册后，服务端主动推播放进度和歌词。
     * 接口有 47 个回调，这里只接需要的三个，其余一律吞掉（必须返回 true）。
     */
    private static final IBinder CTRL_BINDER = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                if (code == 1) {
                    /* onProgressChanged(int)：播放进度 */
                    data.enforceInterface(CTRL_DESC);
                    progress = data.readInt();
                    return true;
                }
                if (code == 24) {
                    /* receivedMusicLrc(int, int, List<LrcContent>) */
                    data.enforceInterface(CTRL_DESC);
                    int c1 = data.readInt();
                    data.readInt();          /* 第二个 int 暂未用到 */
                    lyrics = readLrcList(data);
                    lyricOk = lyricValid(lyrics);
                    lyricCode = c1;
                    Runnable cb = onLyricReady;
                    if (cb != null) {
                        try {
                            cb.run();
                        } catch (Throwable ignore) {
                            // 推送异常不影响数据
                        }
                    }
                    return true;
                }
                if (code == 25) {
                    /* closeLyric() */
                    lyrics = new ArrayList<>();
                    lyricTimes = new ArrayList<>();
                    return true;
                }
            } catch (Throwable t) {
                Log.e(TAG, "ctrl cb fail code=" + code + ": " + t);
            }
            return true;
        }
    };

    /** 注册持续监听（transact 15）。bind 成功后调。 */
    static void registerCallback() {
        IBinder b = svc;
        if (b == null) {
            return;
        }
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.writeStrongBinder(CTRL_BINDER);
            b.transact(15, d, r, 0);
            r.readException();
            Log.e(TAG, "ctrl register ok");
        } catch (Throwable t) {
            Log.e(TAG, "ctrl register fail: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    static void init(Context c) {
        ctx = c.getApplicationContext();
        ensureBound();
    }

    private static void ensureBound() {
        if (ctx == null || svc != null || binding) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBind < 5000) {
            return;
        }
        lastBind = now;
        binding = true;
        try {
            Intent i = new Intent(DESC);
            i.setClassName(PKG, CLS);
            boolean ok = ctx.bindService(i, CONN, Context.BIND_AUTO_CREATE);
            Log.e(TAG, "mediacenter bind ret=" + ok);
            if (!ok) {
                binding = false;
            }
        } catch (Throwable t) {
            binding = false;
            Log.e(TAG, "mediacenter bind fail: " + t);
        }
    }

    /** 拉一次当前媒体信息。只在 MediaListener 的事件回调里调。 */
    static void refresh() {
        ensureBound();
        IBinder b = svc;
        if (b == null) {
            return;
        }
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            b.transact(21, d, r, 0);
            r.readException();
            /* MediaDataItem 从这里开始，原样留给 transact(26) 用 */
            int itemStart = r.dataPosition();
            int count = r.readInt();
            String k = r.readString();
            kind = k == null ? "" : k;
            if (count == 0) {
                title = "";
                artist = "";
                album = "";
                durationMs = 0;
                return;
            }
            List<String> strs = new ArrayList<>();
            long num = 0;
            // 服务端按顺序塞字符串，纯数字的是时长/频率
            while (r.dataPosition() < r.dataSize() && strs.size() < 200) {
                int pos = r.dataPosition();
                try {
                    String s = r.readString();
                    if (s == null || s.isEmpty()) {
                        continue;
                    }
                    if (s.matches("\\d{1,12}")) {
                        long v = Long.parseLong(s);
                        if (v > 1000) {
                            num = v;
                        }
                    } else if (s.matches("[0-9a-fA-F-]{30,}")) {
                        // UUID / 内部 mediaId，不是显示内容
                    } else {
                        strs.add(s);
                    }
                } catch (Throwable t) {
                    // 遇到非字符串字段，跳过 4 字节继续
                    r.setDataPosition(pos);
                    try {
                        int raw = r.readInt();
                        if (raw > 1000) {
                            num = raw;
                        }
                    } catch (Throwable ignore) {
                        break;
                    }
                }
            }
            if (strs.size() > 0) {
                title = strs.get(0);
            }
            if (strs.size() > 1) {
                artist = strs.get(1);
            }
            if (strs.size() > 2) {
                album = strs.get(2);
            }
            durationMs = num;
            /* 精确取播放进度：marker + 7 个 String 之后紧跟着 mPlayedSecs */
            try {
                int savePos = r.dataPosition();
                r.setDataPosition(itemStart);
                if (r.readInt() != 0) {
                    for (int i = 0; i < 7; i++) {
                        r.readString();
                    }
                    playedSecs = r.readInt();
                }
                r.setDataPosition(savePos);
            } catch (Throwable ignore) {
                // 结构异常不影响媒体主流程
            }
            Log.e(TAG, "mc -> " + title + " / " + artist + " / " + album
                    + " kind=" + kind + " n=" + strs.size());

            /* 换歌了就拉一次歌词；服务端异步加载，没拿到内容就隔 3 秒重试 */
            long now = System.currentTimeMillis();
            boolean need = !title.equals(lyricFor) || !lyricOk;
            if (count != 0 && !title.isEmpty() && need
                    && now - lyricLastReq > 3000) {
                lyricFor = title;
                lyricLastReq = now;
                fetchLyric(b, r, itemStart);
            }
        } catch (Throwable t) {
            Log.e(TAG, "mc refresh fail: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** 歌词至少要 8 行才算加载完 —— 服务端异步拉取，初期只有作词/作曲几条元信息。 */
    private static boolean lyricValid(List<String> l) {
        if (l == null) {
            return false;
        }
        int n = 0;
        for (int i = 0; i < l.size(); i++) {
            String s = l.get(i);
            if (s != null && !s.isEmpty()) {
                n++;
                if (n >= 8) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 拉当前歌曲歌词：transact(26) getCurMusicLrc(MediaDataItem, IMusicLycListener)。
     *
     * MediaDataItem 不手工拆解 —— transact(21) 返回里那一段的字节结构和服务端要的
     * 完全一致（都是 writeTypedObject），appendFrom 原样搬过去即可。
     */
    private static void fetchLyric(IBinder b, Parcel r21, int start) {
        int len = r21.dataSize() - start;
        if (len <= 0) {
            Log.e(TAG, "lyric skip: item empty");
            return;
        }
        Parcel d = Parcel.obtain();
        Parcel rep = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC);
            d.appendFrom(r21, start, len);
            d.writeStrongBinder(LYRIC_BINDER);
            boolean ok = b.transact(26, d, rep, 0);
            rep.readException();
            Log.e(TAG, "lyric req ok=" + ok + " itemLen=" + len);
        } catch (Throwable t) {
            Log.e(TAG, "lyric req fail: " + t);
        } finally {
            d.recycle();
            rep.recycle();
        }
    }
}
