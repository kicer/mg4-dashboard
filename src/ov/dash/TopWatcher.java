package ov.dash;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

/**
 * 前台应用监听。只关心 TYPE_WINDOW_STATE_CHANGED 的包名，
 * 不读窗口内容（canRetrieveWindowContent=false）。
 *
 * 作用：替代 UsageStatsManager 轮询，切应用瞬间就能知道。
 */
public class TopWatcher extends AccessibilityService {

    private static final String TAG = "OVDASH";
    /** 只在设置页的节点树里找目标，避免误点桌面上的同名文字 */
    private static final String SETTINGS_PKG = "com.zone.hmi.settings";

    /** 当前前台包名，DashService 直接读这个字段。 */
    static volatile String topPkg;
    /** 供 DashService 的 ACTION_MEDIA 日志使用，值等同 topPkg。 */
    static volatile String topAppPkg;
    /** 同理，只用于日志。 */
    static volatile boolean hasAppWindow;
    /** 无障碍服务是否已连上。false 时 DashService 退回轮询。 */
    static volatile boolean connected;
    /** 事件到达时的回调，由 DashService 注册。 */
    static volatile Runnable onChange;
    /** 服务实例：同进程直接调 click()，比 input 命令（1.2s）快得多。 */
    static volatile TopWatcher instance;

    /* ---- 排查字段：/json 直接读，确认前台判定是否被换挡弹窗污染 ---- */
    /** topPkg 的来源：a11y（事件接受） / init（启动初值）。 */
    static volatile String topSrc = "init";
    /** topPkg 最近一次更新时间戳。 */
    static volatile long topAt;
    /** 最近一次事件时的窗口快照 JSON（不带外层大括号），没有窗口列表时为 "[]"。 */
    static volatile String topWins = "[]";
    /** 最近一次被忽略的事件：pkg|cls|bounds，没有则为 ""。 */
    static volatile String topLastRej = "";
    /** 接受 / 忽略计数。 */
    static volatile int topAccCnt, topRejCnt;
    /** 窗口判定阈值：覆盖屏比例低于它视为极小悬浮窗，不更新前台。
     *  5%：CarVoice「添加语音」那种 591x360 的 dialog ≈11% 能认出；真·小悬浮窗才挡。 */
    private static final float WIN_MIN_COVER = 0.05f;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        instance = this;
        Log.e(TAG, "a11y connected");
        fire();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        connected = false;
        instance = null;   // 解绑后旧实例不可用，否则健康检查会误判「活着」
        Log.e(TAG, "a11y unbound");
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev == null || ev.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence cs = ev.getPackageName();
        if (cs == null) {
            return;
        }
        String p = cs.toString();
        // 永远不把 ov.dash 当成前台 app：设置页的显隐由 Main.visible 单独处理
        if (getPackageName().equals(p)) {
            return;
        }
        String cls = ev.getClassName() == null ? "?" : ev.getClassName().toString();

        /* ---- 事件触发 + 查询当下状态：不看事件包名，直接找「主屏当前前台」。
           找主屏(display 0)上 type=应用窗口 且获得焦点的窗口：
           └ 找到 → 它就是前台；包名读得出来就用它，读不出来("?")用事件包名兜底
           └ 没找到 → 主屏没有前台应用窗口（副屏事件/幻影事件/浮层过渡）→ topPkg=null
           事件包名 p 只用于日志。 ---- */
        String winDesc = "";
        String found = null;         // 主屏前台窗口包名，读不到时为 null
        String smallPkg = null;      // 被面积阈值拒的小窗的包（若不是同一个 app 就不管它）
        int evWinId = ev.getWindowId();   // 事件自己那根窗口
        boolean evWinSeen = false;        // 它在窗口列表里吗
        boolean evWinMain = false;        // 它在 display 0 吗
        try {
            java.util.List<AccessibilityWindowInfo> wins = getWindows();
            if (wins != null) {
                /* 快照存给 /json：pkg|type|focused|displayId|bounds，最多 8 个 */
                StringBuilder snap = new StringBuilder("[");
                int n = 0;
                for (AccessibilityWindowInfo w : wins) {
                    if (n >= 8) break;
                    /* AccessibilityWindowInfo.getPackageName() 在 Android 11 才有，
                       车机 API 30 实际有，但为了保险还是从根节点拿；拿不到就当 "?" */
                    String wp = "?";
                    try {
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root != null) {
                            CharSequence rcs = root.getPackageName();
                            if (rcs != null) wp = rcs.toString();
                        }
                    } catch (Throwable ignore) {}
                    android.graphics.Rect b = new android.graphics.Rect();
                    w.getBoundsInScreen(b);
                    boolean focused = w.isFocused();
                    int type = w.getType();
                    if (w.getId() == evWinId) {
                        evWinSeen = true;
                        evWinMain = w.getDisplayId() == 0;
                    }
                    if (n > 0) snap.append(',');
                    snap.append("{\"pkg\":\"").append(wp).append("\",\"type\":").append(type)
                            .append(",\"f\":").append(focused ? 1 : 0)
                            .append(",\"d\":").append(w.getDisplayId())
                            .append(",\"b\":[").append(b.left).append(',').append(b.top)
                            .append(',').append(b.right).append(',').append(b.bottom).append("]}");
                    n++;
                    /* 前台判定：主屏 + 应用窗口 + 持有焦点。包名读不出来("?")时
                       用事件包名兜底 —— 窗口本身是最可靠的事实。 */
                    if (type != AccessibilityWindowInfo.TYPE_APPLICATION || !focused
                            || w.getDisplayId() != 0) {
                        continue;
                    }
                    int area = Math.max(0, b.width()) * Math.max(0, b.height());
                    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                    int full = dm.widthPixels * dm.heightPixels;
                    float cover = full > 0 ? (float) area / full : 0f;
                    winDesc = b.width() + "x" + b.height() + " cover=" + (Math.round(cover * 100)) + "%";
                    /* bounds 全 0 = 窗口刚建、还没 layout，量不到面积 —— 不能当「小窗」拒掉。
                       实测 pilotview 全屏时偶发 0×0，被拒就变成 topPkg=null → 浮层盖到它上面。
                       type + focused + display 0 已经够证明它是前台了。 */
                    boolean sizeUnknown = b.width() <= 0 || b.height() <= 0;
                    if (sizeUnknown || cover >= WIN_MIN_COVER) {
                        found = "?".equals(wp) ? p : wp;
                    } else {
                        smallPkg = "?".equals(wp) ? p : wp;
                    }
                }
                snap.append(']');
                topWins = snap.toString();
            }
        } catch (Throwable t) {
            winDesc = "err:" + t;
        }

        /* ---- 副屏/找不到的窗口事件直接忽略，不动 topPkg ----
           getWindows() 只列主屏窗口（实测），所以副屏窗口根本不在列表里；
           这类事件不代表主屏前台变了。不拦的话：副屏 pilotview 每几秒发一次事件，
           它的窗口夺走焦点后主屏找不到 focused 应用窗口 → 走下面 NO-FG 把 topPkg
           置 null → isOnDesktop 当「未知=桌面」→ 浮层盖到还在全屏的地图上。 */
        if (evWinSeen ? !evWinMain : found == null) {
            topRejCnt++;
            String why = evWinSeen ? "not-main-display" : "win-not-listed";
            topLastRej = p + "|" + cls + "|" + why;
            Log.e(TAG, "a11y ev pkg=" + p + " cls=" + cls + " → SKIP " + why);
            return;
        }

        /* ---- 同一个 app 的小窗（子面板/弹层）：前台没变，沿用 topPkg ----
           实测相册点左上角「切换模式」弹个 116×292 子面板（cover=2%），它拿焦点后
           found=null → 旧逻辑置 null → 浮层盖到全屏相册上。
           只有「小窗的包 == 当前 topPkg」才沿用；别的 app 的浮窗走下面 NO-FG，
           照旧置 null → onDesktop=true → 浮层显示，不会出现「小浮窗挂着我再也出不来」。 */
        if (found == null && smallPkg != null && smallPkg.equals(topPkg)) {
            topRejCnt++;
            topLastRej = p + "|" + cls + "|keep " + winDesc;
            Log.e(TAG, "a11y ev pkg=" + p + " cls=" + cls + " → KEEP " + winDesc);
            return;
        }

        if (found == null) {
            /* 主屏当前没有前台应用窗口：幻影事件/浮层过渡，归为「未知」。
               topPkg 置 null —— isOnDesktop 对 null 显示（默认态），不猜测不沿用旧值。
               （副屏事件已在上面拦掉了，走到这里的都是主屏窗口自己发的事件。） */
            winDesc = winDesc.isEmpty() ? "no-fg" : winDesc;
            topRejCnt++;
            topLastRej = p + "|" + cls + "|" + winDesc;
            Log.e(TAG, "a11y ev pkg=" + p + " cls=" + cls + " → NO-FG " + winDesc);
            if (topPkg != null) {
                topPkg = null;
                topAt = System.currentTimeMillis();
            }
            fire();
            return;
        }
        topAccCnt++;
        topLastRej = "";
        Log.e(TAG, "a11y ev pkg=" + p + " cls=" + cls + " → ACCEPT " + winDesc);
        topPkg = found;
        topSrc = "a11y";
        topAt = System.currentTimeMillis();
        topAppPkg = found;
        hasAppWindow = !found.equals("com.zone.hmi.launcher");
        fire();
    }

    /** 主屏当前 focused 应用窗口的包名；读不出/不存在时返回 null。
     *  供 DashService 判断设置页 Activity 是否真的在前台（reboot 可能恢复
     *  它的 task 却不显示，visible=true 但焦点不在它身上）。 */
    static String mainFocusedApp() {
        TopWatcher inst = instance;
        if (inst == null || !connected) {
            return null;
        }
        try {
            java.util.List<AccessibilityWindowInfo> wins = inst.getWindows();
            if (wins == null) {
                return null;
            }
            for (AccessibilityWindowInfo w : wins) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !w.isFocused()
                        || w.getDisplayId() != 0) {
                    continue;
                }
                try {
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root != null) {
                        CharSequence rcs = root.getPackageName();
                        if (rcs != null) {
                            return rcs.toString();
                        }
                    }
                } catch (Throwable ignore) {}
                return "?";
            }
        } catch (Throwable ignore) {}
        return null;
    }

    /**
     * 轮询等待目标出现并点击。
     * 支持两种目标：
     *   普通文字  —— 按文字找（会被合并节点漏掉，能用 id 就别用文字）
     *   @viewId  —— 按 view-id 找，最可靠；@id#n 取第 n 个（同一 id 多节点时）
     * 只认设置页的树，否则会拿到桌面的树把桌面上的同名文字点掉。
     */
    boolean click(String target, int timeoutMs) {
        if (!connected) {
            Log.e(TAG, "click: a11y not connected");
            return false;
        }
        long t0 = System.currentTimeMillis();
        int loops = 0;
        boolean byId = target.startsWith("@");
        String viewId = null;
        int nth = 0;
        if (byId) {
            String spec = target.substring(1);
            int h = spec.lastIndexOf('#');
            if (h > 0) {
                try {
                    nth = Integer.parseInt(spec.substring(h + 1));
                } catch (Throwable ignore) {
                    nth = 0;
                }
                spec = spec.substring(0, h);
            }
            viewId = SETTINGS_PKG + ":id/" + spec;
        }
        long deadline = t0 + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            loops++;
            try {
                java.util.List<AccessibilityWindowInfo> wins = getWindows();
                if (wins != null) {
                    for (AccessibilityWindowInfo w : wins) {
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root == null || !SETTINGS_PKG.contentEquals(root.getPackageName())) {
                            continue;
                        }
                        AccessibilityNodeInfo hit = byId
                                ? findById(root, viewId, nth) : findClickable(root, target);
                        if (hit != null) {
                            boolean ok = hit.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            if (!ok) {
                                /* 有些行容器声明了 clickable 但不响应无障碍点击，
                                   真正的开关在它的子节点里 */
                                AccessibilityNodeInfo inner = firstClickable(hit, 0);
                                if (inner != null) {
                                    ok = inner.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                }
                            }
                            Log.e(TAG, "click " + target + " -> " + ok + " loops=" + loops
                                    + " cost=" + (System.currentTimeMillis() - t0) + "ms");
                            return ok;
                        }
                    }
                }
                Thread.sleep(40);
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                Log.e(TAG, "click fail: " + t);
                break;
            }
        }
        Log.e(TAG, "click timeout: " + target + " loops=" + loops);
        return false;
    }

    /**
     * 按 view-id 找节点。命中后向上找 4 层内的 clickable 祖先——
     * 设置页有些控件把 clickable 放在外层容器上，节点本身点不动。
     *
     * 注意 view-id 的选择：
     *   - 优先用控件专属 id（如 outer_door_lock_wrap_1），最稳
     *   - 驾驶体验页的「单踏板控制」没有专属 id，可点容器是 RecyclerView 的
     *     通用 id `item`，且该页只有这一个 item，所以用 @item#0。
     *     如果那个页面以后多出别的列表项，#0 会指错，此时需重新找专属 id。
     */
    private AccessibilityNodeInfo findById(AccessibilityNodeInfo root, String viewId, int nth) {
        java.util.List<AccessibilityNodeInfo> ns;
        try {
            ns = root.findAccessibilityNodeInfosByViewId(viewId);
        } catch (Throwable t) {
            Log.e(TAG, "findById fail: " + t);
            return null;
        }
        if (ns == null || ns.size() <= nth) {
            return null;
        }
        AccessibilityNodeInfo n = ns.get(nth);
        Log.e(TAG, "findById " + viewId.substring(viewId.indexOf('/') + 1)
                + "#" + nth + " size=" + ns.size() + " text=" + n.getText());
        for (int i = 0; i < 4 && n != null; i++) {
            if (n.isClickable()) {
                return n;
            }
            n = n.getParent();
        }
        return null;
    }

    /** 子树里第一个可点节点。行容器自己声明 clickable 却点不动时，
     *  真正的开关是它的子节点。 */
    private AccessibilityNodeInfo firstClickable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 4) {
            return null;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) {
                continue;
            }
            if (c.isClickable()) {
                return c;
            }
            AccessibilityNodeInfo d = firstClickable(c, depth + 1);
            if (d != null) {
                return d;
            }
        }
        return null;
    }

    /** findByText 是模糊匹配（"高" 会把 "极高" 带出来），先精确比对再向上找可点祖先。 */
    private AccessibilityNodeInfo findClickable(AccessibilityNodeInfo root, String text) {
        java.util.List<AccessibilityNodeInfo> ns = root.findAccessibilityNodeInfosByText(text);
        if (ns == null) {
            return null;
        }
        for (AccessibilityNodeInfo n : ns) {
            CharSequence t = n.getText();
            if (t == null || !text.contentEquals(t)) {
                continue;
            }
            AccessibilityNodeInfo p = n;
            for (int i = 0; i < 6 && p != null; i++) {
                if (p.isClickable()) {
                    return p;
                }
                p = p.getParent();
            }
        }
        return null;
    }

    private void fire() {
        Runnable r = onChange;
        if (r != null) {
            try {
                r.run();
            } catch (Throwable t) {
                Log.e(TAG, "a11y fire fail: " + t);
            }
        }
    }

    @Override
    public void onInterrupt() {
        // 不需要打断处理
    }
}
