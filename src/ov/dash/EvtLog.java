package ov.dash;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * 调试日志：内存环形缓冲，不落盘，重启即清。GET /log 导出。
 *   P = 服务端订阅推送（flag=值）
 *   E = 推给页面的页面事件（d<display> + js 原文）
 * 只在 binder 回调线程 / 主线程各一次数组写，没有 IO，不阻塞推送。
 */
final class EvtLog {
    private static final int N = 5000;      /* 6 次/s 实测约 14 分钟窗口 */
    private static final String[] RING = new String[N];
    private static final SimpleDateFormat FMT = new SimpleDateFormat("MM-dd HH:mm:ss.SSS");
    private static int head, size;

    private EvtLog() {
    }

    static void add(String kind, String text) {
        synchronized (EvtLog.class) {
            RING[head] = FMT.format(new Date()) + " " + kind + " " + text;
            head = (head + 1) % N;
            if (size < N) {
                size++;
            }
        }
    }

    /** 按时间顺序拼出全部内容，每行一条。 */
    static String dump() {
        synchronized (EvtLog.class) {
            StringBuilder sb = new StringBuilder(size * 64);
            for (int i = 0; i < size; i++) {
                sb.append(RING[(head - size + i + N) % N]).append('\n');
            }
            return sb.toString();
        }
    }
}
