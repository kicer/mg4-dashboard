package ov.dash;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.HttpURLConnection;
import java.net.URLDecoder;
import java.net.URLEncoder;

/**
 * 只读 HTTP 接口，给外部工具取数据用。
 * 只支持 GET + Connection: close，单线程串行处理：请求都是几十字节，1Hz 轮询足够。
 * 绑定 0.0.0.0 而不是具体网卡 IP，WiFi 断开重连都不需要重新 bind。
 */
final class HttpFeed {

    private static final String TAG = "OVDASH";

    /** 数据来源。由服务实现，这里只管收发，不碰采集逻辑。 */
    interface Provider {
        /** 最近一次采集的完整 JSON，可能为 null（还没采到）。 */
        String json();
    }

    private final int port;
    private final Provider src;
    private ServerSocket ss;
    private Thread thread;
    private volatile boolean running;

    static final String CARCMD_BASE = "http://127.0.0.1:8091";

    /** 最近一次安装后自动补权限的结果（/grantlog 读）。static：runCmd 每次新建实例也能看到。 */
    private static volatile String grantLog = "";

    private final File cacheDir;
    private final Context ctx;

    HttpFeed(int port, File cacheDir, Context ctx, Provider src) {
        this.port = port;
        this.cacheDir = cacheDir;
        this.ctx = ctx;
        this.src = src;
    }

    /** 端口被占等失败只返回 false，调用方记日志即可，不能影响采集和浮层。 */
    boolean start() {
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", port));
        } catch (Throwable t) {
            Log.e(TAG, "http bind fail " + port + ": " + t);
            closeQuietly();
            return false;
        }
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "ovdash-http");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    void stop() {
        running = false;
        closeQuietly();
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void closeQuietly() {
        try {
            if (ss != null) {
                ss.close();
            }
        } catch (Throwable ignore) {
            // 已经关了
        }
        ss = null;
    }

    private void loop() {
        while (running) {
            Socket s;
            try {
                s = ss.accept();
            } catch (Throwable t) {
                if (running) {
                    Log.e(TAG, "http accept fail: " + t);
                }
                return;
            }
            try {
                s.setSoTimeout(3000);   /* 半开连接 3 秒踢掉，不会被一个卡住的浏览器拖死 */
                handle(s);
            } catch (Throwable t) {
                // 单个连接出错不影响服务
            } finally {
                try {
                    s.close();
                } catch (Throwable ignore) {
                    // 已关闭
                }
            }
        }
    }

    private void handle(Socket s) throws IOException {
        InputStream in = s.getInputStream();
        String line = readLine(in, 2048);
        if (line == null || line.isEmpty()) {
            return;
        }
        /* 请求头必须读完：带着未读数据 close 会让内核发 RST，
           客户端可能连已经发出的响应体一起丢掉（实测 /health 只剩头） */
        java.util.Map<String, String> hdr = readHeaders(in, 8192);

        String[] p = line.split(" ");
        if (p.length < 2) {
            return;
        }
        String method = p[0];
        String path = p[1];
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) {
            query = path.substring(q + 1);
            path = path.substring(0, q);
        }

        if ("OPTIONS".equals(method)) {
            /* CORS 预检：file:// 页面 fetch POST 到 8090 时浏览器可能先发 OPTIONS */
            send(s, 204, "text/plain; charset=utf-8", "",
                    "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                  + "Access-Control-Allow-Headers: Content-Type\r\n"
                  + "Access-Control-Max-Age: 86400\r\n");
            return;
        }

        if ("/install".equals(path)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 上传 APK");
                return;
            }
            handleInstall(s, query, in, hdr);
            return;
        }

        if ("/run".equals(path)) {
            /* 统一命令入口：POST form，带 cmd + 老 act/aidl 参数。
               后端分发：carcmd 在走语义注入，不在/失败回退 act/aidl，页面无感。 */
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST");
                return;
            }
            byte[] rb = readBody(s, in, hdr, 1);
            String form = rb == null ? "" : new String(rb, "UTF-8");
            send(s, 200, "application/json; charset=utf-8", dispatchRun(form, false));
            return;
        }

        if ("/reload".equals(path)) {
            /* 外部工具（许愿树）改完文件后叫我们重读配置 + 重建页面：
               ACTION_RELOAD → DashService.reloadAll()，里面会 Config.load(cfgFile) */
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST");
                return;
            }
            ctx.sendBroadcast(new Intent(DashService.ACTION_RELOAD).setPackage(ctx.getPackageName()));
            send(s, 200, "application/json; charset=utf-8", "{\"ok\":true,\"action\":\"reload\"}");
            return;
        }

        /* 文件浏览：服务就在车机上，直接读本地文件系统，不用 adb */
        if (path.startsWith("/files/")) {
            handleFiles(s, path.substring(7), query, method, in, hdr);
            return;
        }

        if (!"GET".equals(method)) {
            send(s, 405, "text/plain; charset=utf-8", "只支持 GET");
            return;
        }

        if ("/".equals(path)) {
            sendAsset(s, "index.html", "text/html; charset=utf-8");
        } else if ("/keys.txt".equals(path)) {
            /* 字段分类表，手机端控制台按它分组显示；直接读 assets 里的同一份 */
            sendAsset(s, "keys.txt", "text/plain; charset=utf-8");
        } else if ("/apps".equals(path)) {
            send(s, 200, "application/json; charset=utf-8", appsJson());
        } else if ("/appperms".equals(path)) {
            /* 只读：某个包申请的权限 + 当前状态（控制台「权限」按钮用，不补、不用 adb） */
            send(s, 200, "application/json; charset=utf-8",
                    Perms.listFor(ctx, param(query, "pkg")));
        } else if ("/moreapp/url".equals(path)) {
            /* 扩展 tab 的「更多应用」取最新 release 附件地址：
               WebView 是 file://，直连外网会被 CORS/网络策略拦，统一由本机 8090 代取。 */
            String api = param(query, "api");
            String asset = param(query, "asset");
            send(s, 200, "application/json; charset=utf-8",
                    moreAppUrl(api, asset));
        } else if ("/json".equals(path)) {
            String body = pick(src.json(), query);
            send(s, 200, "application/json; charset=utf-8", body == null ? "{}" : body);
        } else if ("/trips".equals(path)) {
            TripStore ts = DashService.trips();
            int page = intParam(query, "page", 1);
            int size = intParam(query, "size", 20);
            send(s, 200, "application/json; charset=utf-8",
                    ts == null ? "{\"total\":0,\"rows\":[]}" : ts.trips(page, size));
        } else if (path.startsWith("/trips/")) {
            TripStore ts = DashService.trips();
            long id = 0;
            try {
                id = Long.parseLong(path.substring(7).trim());
            } catch (Throwable ignore) {
                // 非法 id 走 0，查询返回空
            }
            int step = intParam(query, "step", 5);
            send(s, 200, "application/json; charset=utf-8",
                    ts == null ? "{}" : ts.detail(id, step));
        } else if ("/stats".equals(path)) {
            TripStore ts = DashService.trips();
            int days = intParam(query, "days", 30);
            send(s, 200, "application/json; charset=utf-8",
                    ts == null ? "{\"rows\":[]}" : ts.stats(days));
        } else if ("/log".equals(path)) {
            /* 调试日志（内存环形，不落盘）：直接当文件下载 */
            send(s, 200, "text/plain; charset=utf-8", EvtLog.dump(),
                    "Content-Disposition: attachment; filename=\"ovdash-log.txt\"\r\n");
        } else if ("/act".equals(path)) {
            /* 通用动作：可选启动 + 按文字点目标；找不到就按 nav 导航后再试。
               不回结果，前端从 onData 推送里看状态变化 */
            final String target = param(query, "t");
            if (target == null || target.isEmpty()) {
                send(s, 400, "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"need t\"}");
                return;
            }
            doAct(ctx, param(query, "x"), param(query, "a"),
                    target, param(query, "nav"));
            send(s, 200, "application/json; charset=utf-8", "{\"ok\":true}");
        } else if ("/wallpaper".equals(path)) {
            /* 桌面壁纸：/wallpaper?dir=next|prev 或 /wallpaper?code=09 */
            String code = param(query, "code");
            send(s, 200, "application/json; charset=utf-8",
                    (code != null && !code.isEmpty())
                            ? Wallpaper.set(ctx, code)
                            : Wallpaper.step(ctx, "prev".equals(param(query, "dir")) ? "prev" : "next"));
        } else if ("/kanzi".equals(path)) {
            /* 调试：往 kanziservice 的 kanzi 数据模型灌值，看 3D 场景反应。
               /kanzi?k=Cluster.PilotView.Lane.CruiseLaneStatus&t=i&v=1 */
            String k = param(query, "k");
            if (k == null || k.isEmpty()) {
                send(s, 400, "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"need k\"}");
                return;
            }
            send(s, 200, "application/json; charset=utf-8",
                    KanziFeed.set(ctx, k, param(query, "t"), param(query, "v")));
        } else if ("/aidlset".equals(path)) {
            /* 走 AIDL 直写，比点设置页 UI 快得多。目前只有无线充电面板开关。 */
            doAidl(ctx, param(query, "k"), param(query, "v"));
            send(s, 200, "application/json; charset=utf-8", "{\"ok\":true}");
        } else if ("/config".equals(path)) {
            File f = new File(Paths.root(ctx), "config.json");
            if (!f.exists()) {
                send(s, 404, "application/json; charset=utf-8", "{}");
                return;
            }
            try {
                java.io.FileInputStream fis = new java.io.FileInputStream(f);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = fis.read(b)) > 0) {
                        bo.write(b, 0, n);
                    }
                } finally {
                    fis.close();
                }
                send(s, 200, "application/json; charset=utf-8",
                        new String(bo.toByteArray(), "UTF-8"));
            } catch (Throwable t) {
                send(s, 500, "text/plain; charset=utf-8", String.valueOf(t));
            }
        } else if ("/db".equals(path)) {
            sendDb(s);
        } else if ("/health".equals(path)) {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("ts", System.currentTimeMillis());
                o.put("ver", verName());
                o.put("ip", localIp());
                /* adb 通道：升级和装包都靠它 */
                o.put("adb", AdbShell.reachable());
                /* 权限是否全部就绪 */
                o.put("perm", Perms.ok());
                /* 行程库是否可用 */
                TripStore ts = DashService.trips();
                o.put("trip", ts != null && ts.isOpen());
                send(s, 200, "application/json; charset=utf-8", o.toString());
            } catch (Throwable t) {
                send(s, 500, "text/plain; charset=utf-8", String.valueOf(t));
            }
        } else if ("/carcmd".equals(path)) {
            send(s, 200, "application/json; charset=utf-8", carcmdStatusJson(ctx));
        } else if ("/grantlog".equals(path)) {
            /* 安装后自动补权限的结果：安装是后台线程，前端轮询这里拿 */
            send(s, 200, "application/json; charset=utf-8",
                    grantLog.isEmpty() ? "{\"ok\":false,\"reason\":\"没有记录\"}" : grantLog);
        } else {
            send(s, 404, "text/plain; charset=utf-8", "没有这个接口，可用：/json /health /carcmd /run /install");
        }
    }

    /** POST /install：收一个 APK（裸二进制或 multipart 都行），交给内置 adb 装。 */
    private void handleInstall(Socket s, String query, InputStream in, java.util.Map<String, String> hdr)
            throws IOException {
        /* 上传大包：每次 read 最多等 60s（默认 3s，WiFi 抖动就断） */
        try { s.setSoTimeout(60000); } catch (Throwable ignore) {}
        int len = 0;
        try {
            len = Integer.parseInt(hdr.containsKey("content-length")
                    ? hdr.get("content-length").trim() : "0");
        } catch (Throwable ignore) {
            // 当 0 处理
        }
        if (len <= 0) {
            send(s, 400, "text/plain; charset=utf-8", "没有请求体");
            return;
        }
        if (len > 512L * 1024 * 1024) {
            send(s, 413, "text/plain; charset=utf-8", "太大（上限 512MB）");
            return;
        }
        /* curl 上传大文件会先发 Expect: 100-continue 等回应，不答会白等 1 秒 */
        String expect = hdr.get("expect");
        if (expect != null && expect.toLowerCase().contains("100-continue")) {
            OutputStream eo = s.getOutputStream();
            eo.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
            eo.flush();
        }

        /* 文件名先定（后面要边收边写） */
        String nm = param(query, "name");
        if (nm == null || nm.trim().isEmpty()) nm = "upload.apk";
        nm = nm.replace('\\', '/');
        int nsl = nm.lastIndexOf('/');
        if (nsl >= 0) nm = nm.substring(nsl + 1);
        if (!nm.toLowerCase().endsWith(".apk")) {
            send(s, 400, "text/plain; charset=utf-8", "只接受 .apk 文件");
            return;
        }
        File f = new File(cacheDir, nm);
        /* 流式落盘：不把整个 APK 读进内存（大包会 OOM，也拖不住 3s 读超时） */
        long got;
        String bnd = boundaryOf(hdr.get("content-type"));
        try {
            if (bnd != null) {
                got = streamMultipartToFile(in, len, f, bnd);
            } else {
                got = streamRawToFile(in, len, f);
            }
        } catch (Throwable t) {
            f.delete();
            send(s, 500, "text/plain; charset=utf-8", "接收失败：" + t);
            return;
        }
        if (got <= 1024) {
            f.delete();
            /* multipart 会裁掉头尾，got 本来就小于 len，不能拿它判"不完整" */
            String why = (bnd == null && got < len) ? "请求体不完整" : "没找到 APK 数据";
            send(s, 400, "text/plain; charset=utf-8", why);
            return;
        }
        /* 严格校验：能解析出包名才是真 APK，否则 png 改名成 .apk 也会溜进来 */
        android.content.pm.PackageInfo pi;
        try {
            pi = ctx.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
        } catch (Throwable t) {
            pi = null;
        }
        if (pi == null || pi.packageName == null || pi.packageName.isEmpty()) {
            f.delete();
            send(s, 400, "text/plain; charset=utf-8", "不是有效的 APK：解析不出包名");
            return;
        }
        final boolean keepIcon = !"0".equals(param(query, "icon"));
        final String installer = DashService.config() == null ? null
                : DashService.config().installInstaller;
        final String pkgName = pi.packageName;
        Log.e(TAG, "http install: " + pkgName + " " + got
                + "B name=" + nm + " icon=" + keepIcon + " installer=" + installer);
        /* 收完立刻响应，安装放后台：本服务是单线程串行处理，同步等 pm install
         * 会把页面每秒的 /json 轮询全堵住，浏览器等不及就断连（前端误报"连接断开"）。 */
        /* 先起安装线程再回响应：send 若因客户端断开抛异常，安装也不会丢 */
        /* 装完自动补权限（控制台「安装后自动补齐权限」勾选框）：默认关，
         * 只有客户端显式带 grant=1 才做，别的调用方（自动升级等）不受影响 */
        final boolean autoGrant = "1".equals(param(query, "grant"));
        final File af = f;
        final long fsize = got;
        new Thread(new Runnable() {
            @Override public void run() {
                if (autoGrant) {
                    /* 先置 pending：同一包重装时前端不会把上一次的结果当本次的 */
                    grantLog = "{\"ok\":false,\"pending\":true,\"pkg\":\"" + pkgName + "\"}";
                }
                String out = Updater.installFile(ctx, af, null, keepIcon, installer, autoGrant);
                if (!autoGrant) {
                    return;
                }
                /* 权限是 installFile 里补的，这里只取结果；装失败就没补 */
                if (out == null || !out.contains("Success")) {
                    grantLog = "{\"ok\":false,\"pkg\":\"" + pkgName
                            + "\",\"reason\":\"安装未成功，未补权限\"}";
                    return;
                }
                String g = Perms.lastGrant();
                grantLog = g.isEmpty()
                        ? "{\"ok\":false,\"pkg\":\"" + pkgName + "\",\"reason\":\"没有补权限\"}"
                        : g;
            }
        }, "http-install").start();
        try {
            send(s, 200, "application/json; charset=utf-8",
                    "{\"ok\":true,\"status\":\"installing\",\"pkg\":\"" + pkgName + "\""
                            + ",\"size\":" + fsize + "}");
        } catch (Throwable ignore) {
            /* 客户端已断开（装主程序时会这样），不影响后台安装 */
        }
    }

    /* ================= 文件浏览 ================= */

    private static final String FILES_HOME = "/sdcard/Download";

    /** 删除保护：这些目录本身不允许删（规范化后比较，/sdcard 会被解成 /storage/emulated/0） */
    private static final String[] FILES_GUARD = {
            "/", "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0",
            "/storage/self", "/storage/self/primary", "/mnt", "/system", "/vendor",
            "/data", "/data/media", "/data/media/0", "/sdcard/Download/../..",
    };

    private void handleFiles(Socket s, String op, String query, String method,
                             InputStream in, java.util.Map<String, String> hdr) throws IOException {
        if ("list".equals(op)) {
            filesList(s, query);
        } else if ("get".equals(op)) {
            filesGet(s, query);
        } else if ("put".equals(op)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 上传");
                return;
            }
            filesPut(s, query, in, hdr);
        } else if ("del".equals(op)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 删除");
                return;
            }
            filesDel(s, query);
        } else if ("mkdir".equals(op)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 新建");
                return;
            }
            filesMkdir(s, query);
        } else {
            send(s, 404, "text/plain; charset=utf-8", "未知的文件操作");
        }
    }

    /** GET /files/list?path= —— 列目录；传进来的是文件就告诉前端去下载 */
    private void filesList(Socket s, String query) throws IOException {
        String p = param(query, "path");
        if (p == null || p.isEmpty()) {
            p = FILES_HOME;
        }
        File dir = new File(p);
        /* /storage 与 /storage/emulated 目录本身 app 无读权限（drwx--x--- shell:everybody），
           listFiles 返回 null；卷目录（/storage/emulated/0、/storage/<UUID>）可读，
           这里用 StorageManager 枚举卷合成这两层的目录项 */
        if ("/storage".equals(p) || "/storage/emulated".equals(p)) {
            sendJson(s, volumeListing(p));
            return;
        }
        if (!dir.exists()) {
            sendJson(s, "{\"ok\":false,\"error\":\"路径不存在\"}");
            return;
        }
        if (!dir.isDirectory()) {
            sendJson(s, "{\"ok\":true,\"isDir\":false,\"path\":\"" + jsonEsc(p) + "\"}");
            return;
        }
        File[] fs = dir.listFiles();
        if (fs == null) {
            sendJson(s, "{\"ok\":false,\"error\":\"没有访问权限（Android 11 起 data/obb 受限）\"}");
            return;
        }
        java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean da = a.isDirectory(), db = b.isDirectory();
                if (da != db) {
                    return da ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        boolean trunc = fs.length > 500;
        int n = Math.min(fs.length, 500);
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"ok\":true,\"isDir\":true,\"path\":\"").append(jsonEsc(p)).append('"');
        File par = dir.getParentFile();
        sb.append(",\"parent\":");
        sb.append(par == null ? "null" : "\"" + jsonEsc(par.getAbsolutePath()) + "\"");
        sb.append(",\"truncated\":").append(trunc);
        sb.append(",\"entries\":[");
        String base = p.endsWith("/") ? p : p + "/";
        for (int i = 0; i < n; i++) {
            File f = fs[i];
            if (i > 0) {
                sb.append(',');
            }
            boolean d = f.isDirectory();
            sb.append("{\"name\":\"").append(jsonEsc(f.getName()))
              .append("\",\"path\":\"").append(jsonEsc(base + f.getName()))
              .append("\",\"type\":\"").append(d ? "dir" : "file").append('"');
            if (!d) {
                sb.append(",\"size\":").append(f.length());
            }
            sb.append(",\"mtime\":").append(f.lastModified());
            sb.append('}');
        }
        sb.append("]}");
        sendJson(s, sb.toString());
    }

    /** 合成 /storage 与 /storage/emulated 的目录项（这两个目录 app 读不了，卷目录可读） */
    private String volumeListing(String p) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":true,\"isDir\":true,\"path\":\"").append(jsonEsc(p)).append('\"');
        sb.append(",\"parent\":");
        sb.append("/storage".equals(p) ? "\"/\"" : "\"/storage\"");
        sb.append(",\"truncated\":false,\"entries\":[");
        int n = 0;
        try {
            if ("/storage".equals(p)) {
                sb.append("{\"name\":\"emulated\",\"path\":\"/storage/emulated\",\"type\":\"dir\",\"mtime\":0}");
                n++;
                android.os.storage.StorageManager sm = (android.os.storage.StorageManager)
                        ctx.getSystemService(Context.STORAGE_SERVICE);
                if (sm != null) {
                    for (android.os.storage.StorageVolume v : sm.getStorageVolumes()) {
                        File d = v.getDirectory();
                        if (d == null || d.getAbsolutePath().startsWith("/storage/emulated")) {
                            continue;
                        }
                        sb.append(',').append("{\"name\":\"").append(jsonEsc(d.getName()))
                          .append("\",\"path\":\"").append(jsonEsc(d.getAbsolutePath()))
                          .append("\",\"type\":\"dir\",\"mtime\":").append(d.lastModified()).append('}');
                        n++;
                    }
                }
            } else {
                sb.append("{\"name\":\"0\",\"path\":\"/storage/emulated/0\",\"type\":\"dir\",\"mtime\":0}");
                n++;
            }
        } catch (Throwable ignore) {
            // 拿不到卷列表就返回已有项
        }
        sb.append("]}");
        return sb.toString();
    }

    /** GET /files/get?path= —— 直接吐文件流，支持中文文件名 */
    private void filesGet(Socket s, String query) throws IOException {
        String p = param(query, "path");
        File f = p == null ? null : new File(p);
        if (f == null || !f.isFile() || !f.canRead()) {
            send(s, 404, "text/plain; charset=utf-8", "文件不存在或不可读");
            return;
        }
        String raw = f.getName();
        String name = java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20");
        /* filename= 是给不认 RFC 5987 的旧客户端的 ASCII 兜底（非 ASCII 字符换下划线），
         * filename*= 才是完整文件名。只给 filename* 的话手机会拿到 get.bin */
        String ascii = raw.replaceAll("[^\\x20-\\x7e]", "_").replace("\"", "_");
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: application/octet-stream\r\n");
        h.append("Content-Length: ").append(f.length()).append("\r\n");
        h.append("Content-Disposition: attachment; filename=\"").append(ascii)
         .append("\"; filename*=UTF-8''").append(name).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");   /* 外部网页也能直接 fetch */
        h.append("Cache-Control: no-store\r\n");
        h.append("Connection: close\r\n\r\n");
        OutputStream out = s.getOutputStream();
        out.write(h.toString().getBytes("UTF-8"));
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] b = new byte[32768];
            int r;
            while ((r = fis.read(b)) > 0) {
                out.write(b, 0, r);
            }
        } finally {
            try {
                fis.close();
            } catch (Throwable ignore) {
                // 关不掉也不影响已发出去的数据
            }
        }
        out.flush();
    }

    /** POST /files/put?path=<目录>&name=<文件名> —— 上传单个文件到指定目录 */
    private void filesPut(Socket s, String query, InputStream in, java.util.Map<String, String> hdr)
            throws IOException {
        try { s.setSoTimeout(60000); } catch (Throwable ignore) {}
        String dirPath = param(query, "path");
        String name = param(query, "name");
        if (dirPath == null || name == null || name.isEmpty()) {
            sendJson(s, "{\"ok\":false,\"error\":\"缺少 path 或 name\"}");
            return;
        }
        /* 只取 basename，防止名字里带 ../ 写到别处 */
        name = name.replace('\\', '/');
        int sl = name.lastIndexOf('/');
        if (sl >= 0) {
            name = name.substring(sl + 1);
        }
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            sendJson(s, "{\"ok\":false,\"error\":\"文件名不合法\"}");
            return;
        }
        File dir = new File(dirPath);
        /* 目录不存在就建出来，省得调用方先 mkdir 一次 */
        if (!dir.isDirectory() && !dir.mkdirs()) {
            sendJson(s, "{\"ok\":false,\"error\":\"目标不是目录\"}");
            return;
        }
        long len = 0;
        try {
            len = Long.parseLong(hdr.containsKey("content-length")
                    ? hdr.get("content-length").trim() : "0");
        } catch (Throwable ignore) {
            // 当 0 处理
        }
        if (len <= 0) {
            sendJson(s, "{\"ok\":false,\"error\":\"没有请求体\"}");
            return;
        }
        if (len > 512L * 1024 * 1024) {
            sendJson(s, "{\"ok\":false,\"error\":\"太大（上限 512MB）\"}");
            return;
        }
        File dst = new File(dir, name);
        /* 流式落盘：不再把整个文件读进内存（大文件会 OOM） */
        long got;
        try {
            String ctype = hdr.get("content-type");
            String bnd = boundaryOf(ctype);
            if (bnd != null) {
                got = streamMultipartToFile(in, len, dst, bnd);
            } else {
                got = streamRawToFile(in, len, dst);
            }
        } catch (Throwable t) {
            dst.delete();
            sendJson(s, "{\"ok\":false,\"error\":\"写入失败：" + jsonEsc(String.valueOf(t)) + "\"}");
            return;
        }
        if (got <= 0) {
            dst.delete();
            sendJson(s, "{\"ok\":false,\"error\":\"没收到文件数据\"}");
            return;
        }
        Log.e(TAG, "files put " + dst + " " + got + "B");
        /* 写完后扫进 MediaStore：FUSE 共享存储下没有索引的文件，别的应用（carcmd）读不了 */
        try {
            android.media.MediaScannerConnection.scanFile(
                    ctx, new String[]{dst.getAbsolutePath()}, null, null);
        } catch (Throwable ignore) {
            // 扫描失败不影响上传本身
        }
        sendJson(s, "{\"ok\":true,\"size\":" + got + "}");
        /* 2D 宠物的 pet.png 只在页面初始化时读一次（?v=时间戳）。
           但 Live2D 生效中 2D 根本不画，没必要重建 WebView（会清曲线）；
           只有当前用内置 2D 宠物（live2d 为空）才 reload。 */
        if ("pet.png".equals(name)) {
            Config c = DashService.config();
            if (c == null || c.live2d == null || c.live2d.isEmpty()) {
                ctx.sendBroadcast(new Intent(DashService.ACTION_RELOAD).setPackage(ctx.getPackageName()));
            }
        }
    }

    /** POST /files/del?path= —— 删文件或整个目录，命中保护名单直接拒绝 */
    private void filesDel(Socket s, String query) throws IOException {
        String p = param(query, "path");
        if (p == null || p.isEmpty()) {
            sendJson(s, "{\"ok\":false,\"error\":\"缺少 path\"}");
            return;
        }
        File f = new File(p);
        String canon;
        try {
            canon = f.getCanonicalPath();
        } catch (Throwable t) {
            canon = f.getAbsolutePath();
        }
        for (String guard : FILES_GUARD) {
            if (canon.equals(guard)) {
                sendJson(s, "{\"ok\":false,\"error\":\"系统目录不允许删除\"}");
                return;
            }
        }
        if (!f.exists()) {
            sendJson(s, "{\"ok\":false,\"error\":\"路径不存在\"}");
            return;
        }
        boolean ok = deleteTree(f);
        Log.e(TAG, "files del " + canon + " -> " + ok);
        sendJson(s, ok ? "{\"ok\":true}"
                : "{\"ok\":false,\"error\":\"删除失败，可能无权限\"}");
    }

    /** POST /files/mkdir?path=<父目录>&name=<文件夹名> */
    private void filesMkdir(Socket s, String query) throws IOException {
        String dirPath = param(query, "path");
        String name = param(query, "name");
        if (dirPath == null || name == null || name.trim().isEmpty()) {
            sendJson(s, "{\"ok\":false,\"error\":\"缺少 path 或 name\"}");
            return;
        }
        name = name.trim().replace('\\', '/');
        int sl = name.lastIndexOf('/');
        if (sl >= 0) {
            name = name.substring(sl + 1);
        }
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            sendJson(s, "{\"ok\":false,\"error\":\"名字不合法\"}");
            return;
        }
        File parent = new File(dirPath);
        if (!parent.isDirectory()) {
            sendJson(s, "{\"ok\":false,\"error\":\"当前不是目录\"}");
            return;
        }
        File dst = new File(parent, name);
        if (dst.exists()) {
            sendJson(s, "{\"ok\":false,\"error\":\"已经有同名的了\"}");
            return;
        }
        boolean ok = dst.mkdirs();
        Log.e(TAG, "files mkdir " + dst + " -> " + ok);
        sendJson(s, ok ? "{\"ok\":true}"
                : "{\"ok\":false,\"error\":\"新建失败，可能无权限\"}");
    }

    private static boolean deleteTree(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) {
                    deleteTree(c);
                }
            }
        }
        return f.delete();
    }

    /** 按 Content-Length 读完请求体；处理 Expect: 100-continue，超限返回 null */
    private static byte[] readBody(Socket s, InputStream in, java.util.Map<String, String> hdr,
                                   int maxMb) throws IOException {
        int len;
        try {
            len = Integer.parseInt(hdr.containsKey("content-length")
                    ? hdr.get("content-length").trim() : "0");
        } catch (Throwable t) {
            len = 0;
        }
        if (len <= 0 || len > maxMb * 1024 * 1024) {
            return null;
        }
        String expect = hdr.get("expect");
        if (expect != null && expect.toLowerCase().contains("100-continue")) {
            OutputStream eo = s.getOutputStream();
            eo.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
            eo.flush();
        }
        byte[] body = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(body, off, len - off);
            if (n <= 0) {
                break;
            }
            off += n;
        }
        return off < len ? null : body;
    }

    /** 提前触发 DataManager 连接：服务启动就调一次，设置页打开时就不用等 */
    static void dmWarmUp() {
        try {
            Class<?> c = Class.forName("com.zone.api.datamanager.DataManager");
            c.getMethod("init").invoke(null);
            Log.e(TAG, "dm warmUp connected=" + c.getMethod("getServiceConnectState").invoke(null));
        } catch (Throwable t) {
            Log.e(TAG, "dm warmUp fail: " + t);
        }
    }

    /**
     * 给设置页用的：把自定义键的映射写成指定值（页面传 值^0x80 让按键失效）。
     * 注意 DataManager 只是磁盘，midware 只在启动时读，所以写完要重启才生效。
     */
    static String dmSetValue(String key, int value) {
        try {
            Class<?> c = Class.forName("com.zone.api.datamanager.DataManager");
            c.getMethod("init").invoke(null);
            boolean conn = (Boolean) c.getMethod("getServiceConnectState").invoke(null);
            if (!conn) {
                return "DataManager 未连接，稍后再试";
            }
            Object r = c.getMethod("setInt", String.class, int.class).invoke(null, key, value);
            boolean ok = Boolean.TRUE.equals(r);
            Log.e(TAG, "dmSetValue " + key + "=" + value + " -> " + ok);
            return ok ? "已写入 " + value + "，重启后生效" : "写入失败";
        } catch (Throwable t) {
            Log.e(TAG, "dmSetValue fail: " + t);
            return "失败: " + t;
        }
    }

    /** 读 DataManager 的 int 值，读不到返回 null */
    static String dmGetValue(String key) {
        try {
            Class<?> c = Class.forName("com.zone.api.datamanager.DataManager");
            c.getMethod("init").invoke(null);
            boolean conn = (Boolean) c.getMethod("getServiceConnectState").invoke(null);
            if (!conn) {
                Log.e(TAG, "dmGetValue " + key + ": not connected");
                return null;
            }
            Object t = c.getMethod("getInt", String.class).invoke(null, key);
            /* 字段名不能硬取：dataValue / ret 在混淆后的类里位置不保证，
               遍历一次拿名字最稳 */
            String ret = null;
            String val = null;
            for (java.lang.reflect.Field f : t.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                String n = f.getName();
                if ("ret".equals(n)) {
                    ret = String.valueOf(f.get(t));
                } else if ("dataValue".equals(n)) {
                    val = String.valueOf(f.get(t));
                }
            }
            Log.e(TAG, "dmGetValue " + key + " ret=" + ret + " val=" + val);
            return val;
        } catch (Throwable t) {
            Log.e(TAG, "dmGetValue fail " + key + ": " + t);
            return null;
        }
    }

    private static void sendJson(Socket s, String body) throws IOException {
        send(s, 200, "application/json; charset=utf-8", body);
    }

    /** JSON 字符串转义：文件名里可能有引号、反斜杠、换行 */
    private static String jsonEsc(String v) {
        if (v == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(v.length() + 8);
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.toString();
    }

    /** 裸二进制流式写盘（8KB 缓冲，不占内存）。返回实际写入字节数。 */
    private static long streamRawToFile(InputStream in, long len, File dst) throws IOException {
        java.io.FileOutputStream fos = new java.io.FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            long off = 0;
            while (off < len) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, len - off));
                if (n <= 0) break;
                fos.write(buf, 0, n);
                off += n;
            }
            return off;
        } finally {
            try { fos.close(); } catch (Throwable ignore) {}
        }
    }

    /**
     * multipart 流式写盘：先跳过 part 头（到 \r\n\r\n），把剩余字节全部写到磁盘，
     * 写完再从文件尾部找 \r\n--boundary 把尾巴截掉。
     * 这样内存只用 8KB，不随文件大小增长（原来是整个 body 读进内存）。
     */
    private static long streamMultipartToFile(InputStream in, long len, File dst, String boundary)
            throws IOException {
        /* ① 跳过 part 头 */
        long skip = 0;
        int state = 0;
        int b;
        while (state < 4 && skip < len && (b = in.read()) >= 0) {
            skip++;
            if (b == '\r' && (state == 0 || state == 2)) state++;
            else if (b == '\n' && (state == 1 || state == 3)) state++;
            else state = (b == '\r') ? 1 : 0;
        }
        if (state < 4) return -1;
        /* ② 剩余全部落盘 */
        long written = streamRawToFile(in, len - skip, dst);
        /* ③ 从尾部截掉 \r\n--boundary... */
        byte[] end = ("\r\n--" + boundary).getBytes("UTF-8");
        java.io.RandomAccessFile raf = null;
        try {
            raf = new java.io.RandomAccessFile(dst, "rw");
            long flen = raf.length();
            int back = (int) Math.min(flen, end.length + 8L);
            byte[] tail = new byte[back];
            raf.seek(flen - back);
            raf.readFully(tail);
            for (int i = back - end.length; i >= 0; i--) {
                boolean match = true;
                for (int k = 0; k < end.length; k++) {
                    if (tail[i + k] != end[k]) { match = false; break; }
                }
                if (match) {
                    long cut = flen - back + i;
                    raf.setLength(cut);
                    return cut;
                }
            }
            return written >= 0 ? raf.length() : written;
        } catch (Throwable t) {
            return written;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignore) {}
        }
    }

    /** 从 content-type 里取 multipart boundary。 */
    private static String boundaryOf(String ctype) {
        if (ctype == null) return null;
        String ct = ctype.toLowerCase();
        if (!ct.startsWith("multipart/")) return null;
        int bi = ct.indexOf("boundary=");
        if (bi < 0) return null;
        String b = ctype.substring(bi + 9).trim();
        if (b.startsWith("\"")) b = b.substring(1, b.length() - 1);
        return b;
    }

    /** 读请求头到 map（key 小写），最多 max 字节。 */
    private static java.util.Map<String, String> readHeaders(InputStream in, int max) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        int total = 0;
        try {
            while (total < max) {
                String l = readLine(in, max - total);
                if (l == null || l.isEmpty()) {
                    break;
                }
                total += l.length() + 2;
                int i = l.indexOf(':');
                if (i > 0) {
                    m.put(l.substring(0, i).trim().toLowerCase(), l.substring(i + 1).trim());
                }
            }
        } catch (Throwable ignore) {
            // 客户端提前断开
        }
        return m;
    }

    private String verName() {
        try {
            return ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 手机能连的那块网卡的地址；没连返回空串。 */
    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String n = ni.getName().toLowerCase();
                if (!n.startsWith("wlan") && !n.startsWith("ap") && !n.startsWith("swlan")) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignore) {
            // 没网
        }
        return "";
    }

    /** 直接吐一个打包进 APK 的页面。 */
    private void sendAsset(Socket s, String name, String type) {
        try {
            InputStream in = ctx.getAssets().open(name);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    bo.write(b, 0, n);
                }
            } finally {
                in.close();
            }
            send(s, 200, type, new String(bo.toByteArray(), "UTF-8"));
        } catch (Throwable t) {
            Log.e(TAG, "sendAsset fail: " + t);
            try {
                send(s, 500, "text/plain; charset=utf-8", "页面读取失败");
            } catch (Throwable ignore) {
                // 客户端已断开
            }
        }
    }

    /** /json?keys=A,B —— 只返回指定字段。 */
    private static String pick(String json, String query) {
        String keys = param(query, "keys");
        if (json == null || keys == null || keys.isEmpty()) {
            return json;
        }
        try {
            JSONObject all = new JSONObject(json);
            JSONObject out = new JSONObject();
            for (String k : keys.split(",")) {
                k = k.trim();
                if (!k.isEmpty() && all.has(k)) {
                    out.put(k, all.opt(k));
                }
            }
            return out.toString();
        } catch (Throwable t) {
            return json;
        }
    }

    private static int intParam(String query, String name, int def) {
        String v = param(query, name);
        if (v == null || v.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 下载 sqlite：先 VACUUM 一份快照，避免读到写到一半的页。 */
    private void sendDb(Socket s) {
        TripStore ts = DashService.trips();
        if (ts == null || !ts.isOpen()) {
            try {
                send(s, 503, "text/plain; charset=utf-8", "行程库未打开");
            } catch (Throwable ignore) {
                // 客户端已断开
            }
            return;
        }
        File snap = new File(cacheDir, "ovdash-snap.db");
        if (!ts.snapshot(snap)) {
            try {
                send(s, 500, "text/plain; charset=utf-8", "快照失败");
            } catch (Throwable ignore) {
                // ignore
            }
            return;
        }
        InputStream in = null;
        try {
            long len = snap.length();
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: " + len + "\r\n"
                    + "Content-Disposition: attachment; filename=ovdash.db\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes("UTF-8"));
            in = new FileInputStream(snap);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (Throwable t) {
            Log.e(TAG, "db download fail: " + t);
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignore) {
                // ignore
            }
            snap.delete();
        }
    }

    /** 代 WebView 查 releases API，返回 {"ok":true,"url":"..."} 或 {"ok":false,"reason":"..."}。 */
    static String moreAppUrl(String api, String asset) {
        if (api == null || !api.startsWith("https://git.foresh.com/api/v1/repos/")) {
            return "{\"ok\":false,\"reason\":\"api not allowed\"}";
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(api).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(10000);
            if (c.getResponseCode() != 200) {
                return "{\"ok\":false,\"reason\":\"HTTP " + c.getResponseCode() + "\"}";
            }
            StringBuilder sb = new StringBuilder();
            InputStream in = c.getInputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
            in.close();
            /* 兼容 /releases（数组）和 /releases/latest（对象），取第一个 release */
            String json = sb.toString().trim();
            JSONObject rel = json.startsWith("[")
                    ? new JSONArray(json).optJSONObject(0) : new JSONObject(json);
            if (rel == null) return "{\"ok\":false,\"reason\":\"empty releases\"}";
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) {
                for (int j = 0; j < assets.length(); j++) {
                    JSONObject a = assets.getJSONObject(j);
                    if (asset != null && asset.equals(a.optString("name"))) {
                        String u = a.optString("browser_download_url", "");
                        if (u.length() > 0) {
                            String tag = rel.optString("tag_name", "");
                            String ver = tag.startsWith("v") ? tag.substring(1) : tag;
                            return new JSONObject().put("ok", true)
                                    .put("url", u).put("version", ver).toString();
                        }
                    }
                }
            }
            return "{\"ok\":false,\"reason\":\"asset not found\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"reason\":" + JSONObject.quote(String.valueOf(t)) + "}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** CarCmd 状态：installed / version / running（running=8091 /ping 可达）。供设置页和 /carcmd 用。 */
    static String carcmdStatusJson(Context ctx) {
        boolean installed = false;
        String ver = null;
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo("ov.carcmd", 0);
            installed = true;
            ver = pi.versionName;
        } catch (Throwable ignore) {
        }
        boolean running = carcmdPing();
        return "{\"installed\":" + installed
                + ",\"version\":" + (ver == null ? "null" : "\"" + ver + "\"")
                + ",\"running\":" + running + "}";
    }

    private static boolean carcmdPing() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(CARCMD_BASE + "/ping")
                    .openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(400);
            conn.setReadTimeout(800);
            return conn.getResponseCode() == 200;
        } catch (Throwable t) {
            return false;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) {}
        }
    }

    /** 无障碍点 UI 动作（新线程即发即忘）。抽出来供 /act 和 /run 回退共用。 */
    private static void doAct(final Context ctx, final String action, final String act,
                              final String target, final String nav) {
        new Thread(new Runnable() {
            public void run() {
                boolean queued = false;
                try {
                    if (act != null && !act.isEmpty()) {
                        String cmd = "am start --activity-no-animation";
                        if (action != null && !action.isEmpty()) cmd += " -a " + action;
                        AdbShell.exec(ctx, cmd + " -n " + act, 6000);
                    }
                    TopWatcher w = TopWatcher.instance;
                    if (w == null) {
                        Log.e(TAG, "act: a11y not ready");
                        return;
                    }
                    /* 不阻塞：页面冷启动多慢都行，节点出现就点；新的 act 会顶掉旧的。
                       回桌面放到「动作结束（成功/放弃）」的回调里，别刚发起就把设置踢走。 */
                    java.util.List<String> seq = new java.util.ArrayList<String>();
                    if (nav != null && !nav.isEmpty()) {
                        for (String n : nav.split(",")) {
                            if (n != null && !n.isEmpty()) seq.add(n);
                        }
                    }
                    if (target != null && !target.isEmpty()) seq.add(target);
                    w.startAct(seq.toArray(new String[0]), new Runnable() {
                        public void run() {
                            if (act == null || act.isEmpty()) return;
                            try {
                                AdbShell.exec(ctx, "am start -a android.intent.action.MAIN"
                                        + " -c android.intent.category.HOME", 4000);
                            } catch (Throwable ignore) {}
                        }
                    });
                    queued = true;
                } catch (Throwable t) {
                    Log.e(TAG, "act fail: " + t);
                } finally {
                    /* 没交给 TopWatcher（没实例/异常）才在这里收尾，行为跟以前一致 */
                    if (!queued && act != null && !act.isEmpty()) {
                        try {
                            AdbShell.exec(ctx, "am start -a android.intent.action.MAIN"
                                    + " -c android.intent.category.HOME", 4000);
                        } catch (Throwable ignore) {}
                    }
                }
            }
        }, "ovdash-act").start();
    }

    /** AIDL 直写（新线程即发即忘）。目前只有无线充电。 */
    private static void doAidl(final Context ctx, final String k, final String v) {
        new Thread(new Runnable() {
            public void run() {
                int r;
                try {
                    if ("wirelesscharging".equals(k)) {
                        r = Signals.wcSet(ctx.getPackageName(), "1".equals(v) ? 1 : 0);
                    } else {
                        r = -997;
                    }
                } catch (Throwable t) { r = -999; }
                Log.e(TAG, "aidlset " + k + "=" + v + " -> " + r);
                if (r == 0) playClick(ctx);
            }
        }, "ovdash-aidl").start();
    }

    /** 播放系统点击音（carcmd 成功 / AIDL 成功共用）。 */
    private static void playClick(Context ctx) {
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.playSoundEffect(android.media.AudioManager.FX_KEY_CLICK);
        } catch (Throwable ignore) {}
    }

    /** dash.run 桥：复用 /run 的分发逻辑，页面不再走 HTTP。quiet=true 不播点击音。 */
    static String runCmd(Context ctx, String form, boolean quiet) {
        return new HttpFeed(0, null, ctx, null).dispatchRun(form == null ? "" : form, quiet);
    }

    /** 已安装应用列表：包名 + 中文名 + 当前 installer，供控制台「应用管理」用 */
    private String appsJson() {
        PackageManager pm = ctx.getPackageManager();
        /* 不传 flag 时部分包的 applicationInfo/loadLabel 会抛异常被跳过；
           带上 GET_META_DATA 并降级用包名，保证一个不漏 */
        java.util.List<PackageInfo> list = pm.getInstalledPackages(PackageManager.GET_META_DATA);
        JSONArray arr = new JSONArray();
        for (PackageInfo p : list) {
            String label = p.packageName;
            try {
                if (p.applicationInfo != null) {
                    CharSequence l = p.applicationInfo.loadLabel(pm);
                    if (l != null && l.length() > 0) label = l.toString();
                }
            } catch (Throwable ignore) {
            }
            String installer = "";
            try {
                installer = pm.getInstallerPackageName(p.packageName);
            } catch (Throwable ignore) {
            }
            JSONObject o = new JSONObject();
            try {
                o.put("pkg", p.packageName);
                o.put("label", label);
                o.put("installer", installer == null ? "" : installer);
                o.put("system", (p.applicationInfo != null
                        && (p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0));
            } catch (Throwable ignore) {
            }
            arr.put(o);
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("apps", arr);
        } catch (Throwable ignore) {
        }
        return out.toString();
    }

    /** 打开应用：包名白名单，monkey 起 MAIN Activity（不要求 app 有 LAUNCHER） */
    private String openCmd(String pkg) {
        if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) {
            return "{\"ok\":false,\"reason\":\"bad package\"}";
        }
        String a = "monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1";
        try {
            String r = AdbShell.exec(ctx, a, 6000);
            Log.e(TAG, "open " + pkg + ": " + (r == null ? "" : r.trim()));
            return "{\"ok\":true,\"pkg\":\"" + pkg + "\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"reason\":\"open fail\"}";
        }
    }

    /** 固定语义命令：给指定包设置 installer 让它显示到桌面，包名严格白名单 */
    private String installerCmd(String pkg) {
        if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) {
            return "{\"ok\":false,\"reason\":\"bad package\"}";
        }
        String a = "pm set-installer " + pkg + " com.zone.hmi.appstore";
        try {
            String r = AdbShell.exec(ctx, a, 6000);
            Log.e(TAG, "installer " + pkg + ": " + (r == null ? "" : r.trim()));
            return "{\"ok\":true,\"pkg\":\"" + pkg + "\"}";
        } catch (Throwable t) {
            Log.e(TAG, "installer fail: " + t);
            return "{\"ok\":false,\"reason\":\"" + String.valueOf(t).replace('"', ' ') + "\"}";
        }
    }

    /** 非智驾领航：受 pilotEnabled 总开关约束，拉起副屏 pilotview/ClusterSR */
    private String pilotCmd() {
        Config c = DashService.config();
        if (c == null || !c.pilotEnabled) {
            return "{\"ok\":false,\"reason\":\"pilot disabled\"}";
        }
        String a = "am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR";
        try {
            String r = AdbShell.exec(ctx, a, 12000);
            Log.e(TAG, "pilot: " + (r == null ? "" : r.trim()));
            return "{\"ok\":true,\"via\":\"pilot\"}";
        } catch (Throwable t) {
            Log.e(TAG, "pilot fail: " + t);
            return "{\"ok\":false,\"reason\":\"pilot fail\"}";
        }
    }

    /** /run 统一分发：carcmd 优先，失败回退 act/aidl。返回统一 JSON。quiet=true 不播点击音。 */
    private String dispatchRun(String form, boolean quiet) {
        String installer = param(form, "installer");
        if (installer != null && !installer.isEmpty()) {
            return installerCmd(installer);
        }
        /* 按 APK 自己申请的清单补权限（装完老包后手动补，固定语义+包名白名单） */
        String grant = param(form, "grant");
        if (grant != null && !grant.isEmpty()) {
            return Perms.grantFor(ctx, grant);
        }
        String open = param(form, "open");
        if (open != null && !open.isEmpty()) {
            return openCmd(open);
        }
        String bc = param(form, "broadcast");
        if (bc != null && !bc.isEmpty()) {
            return broadcastCmd(bc, param(form, "args"));
        }
        /* 非智驾领航：固定命令模板，起副屏 ClusterSR，不开放任意 shell */
        if (param(form, "pilot") != null) {
            return pilotCmd();
        }
        /* 重建 launcher 应用列表缓存（固定命令，不开放任意 shell） */
        if (param(form, "refreshLauncher") != null) {
            return refreshLauncherCmd();
        }
        /* 桌面壁纸左右切（主屏滑动手势走这里，不依赖 HTTP 服务开没开） */
        String wp = param(form, "wallpaper");
        if (wp != null && !wp.isEmpty()) {
            return Wallpaper.step(ctx, "prev".equals(wp) ? "prev" : "next");
        }
        String cmd = param(form, "cmd");
        // ① 有 cmd 先试 carcmd
        if (cmd != null && !cmd.isEmpty()) {
            String r = forwardToCarCmd(form);
            if (isCarCmdOk(r)) {
                if (!quiet) playClick(ctx);   // 走 carcmd 没有菜单音，补一个点击反馈（同 doAidl）
                // 成功：把 carcmd 的 reply 拿出来，标注 via=carcmd
                try {
                    JSONObject o = new JSONObject(r);
                    o.put("via", "carcmd");
                    return o.toString();
                } catch (Throwable ignore) {
                    return "{\"ok\":true,\"via\":\"carcmd\"}";
                }
            }
            Log.w(TAG, "carcmd miss/offline, fallback. resp=" + r);
        }
        // ② 回退：aidl（k/v）或 act（t/x/a/nav）
        String k = param(form, "k");
        if (k != null && !k.isEmpty()) {
            doAidl(ctx, k, param(form, "v"));
            return "{\"ok\":true,\"via\":\"aidl\",\"fallback\":true}";
        }
        String t = param(form, "t");
        if (t != null && !t.isEmpty()) {
            doAct(ctx, param(form, "x"), param(form, "a"),
                    t, param(form, "nav"));
            return "{\"ok\":true,\"via\":\"act\",\"fallback\":true}";
        }
        return "{\"ok\":false,\"reason\":\"carcmd unavailable and no fallback params\"}";
    }

    /** 重启 launcher 让其重新扫描已安装应用（pm install 后菜单有时不刷新）。 */
    private String refreshLauncherCmd() {
        try {
            AdbShell.exec(ctx, "am force-stop com.zone.hmi.launcher", 5000);
            AdbShell.exec(ctx, "monkey -p com.zone.hmi.launcher 1", 5000);
            return "{\"ok\":true,\"via\":\"refreshLauncher\"}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"reason\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    /**
     * 通用广播：am broadcast -a <action> [args]。
     * action 和 args 都过白名单，禁止 shell 元字符，防止注入。
     */
    private String broadcastCmd(String action, String args) {
        action = action == null ? "" : action.trim();
        args = args == null ? "" : args.trim();
        /* 允许字母数字和 . / _ : - = + 以及空格（args 的参数分隔符），其余一律拒绝 */
        if (!action.matches("[A-Za-z0-9_./:+-]+") || !args.matches("[A-Za-z0-9_./:+= -]*")) {
            return "{\"ok\":false,\"reason\":\"bad broadcast args\"}";
        }
        String a = "am broadcast -a " + action + (args.isEmpty() ? "" : " " + args);
        try {
            String r = AdbShell.exec(ctx, a, 6000);
            Log.e(TAG, "broadcast " + a + ": " + (r == null ? "" : r.trim()));
            return "{\"ok\":true,\"via\":\"broadcast\",\"action\":\"" + action + "\"}";
        } catch (Throwable t) {
            Log.e(TAG, "broadcast fail: " + t);
            return "{\"ok\":false,\"reason\":\"" + String.valueOf(t).replace('"', ' ') + "\"}";
        }
    }

    /** carcmd 返回是否算成功执行（ok=true 且不是 no match） */
    private static boolean isCarCmdOk(String r) {
        if (r == null) return false;
        try {
            JSONObject o = new JSONObject(r);
            if (!o.optBoolean("ok", false)) return false;
            String reason = o.optString("reason", "");
            return !"no match".equals(reason);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 让 carcmd 播一句 TTS（8091 /say）。即发即忘，失败静默 —— 跟页面的 VOICE.say 等价。 */
    static void sayCarCmd(final String text) {
        if (text == null || text.isEmpty()) return;
        try { carCmdGet("/say?text=" + URLEncoder.encode(text, "UTF-8")); }
        catch (Throwable ignore) {}
    }

    /** 让 carcmd 用车外喇叭播 U 盘音频（8091 /cv?play=）：loop=循环播放，直到 /cv?stop=1。即发即忘，失败静默。 */
    static void hornCarCmd(final String path, boolean loop) {
        if (path == null || path.isEmpty()) return;
        try { carCmdGet("/cv?play=" + URLEncoder.encode(path, "UTF-8") + (loop ? "&loop=1" : "")); }
        catch (Throwable ignore) {}
    }

    /** 停掉车外喇叭（8091 /cv?stop=1）：离开 R 档时断开循环播放。即发即忘，失败静默。 */
    static void hornStopCarCmd() {
        carCmdGet("/cv?stop=1");
    }

    /** 共用的即发即忘 GET（8091），失败静默；新线程发，不阻塞调用方。 */
    private static void carCmdGet(final String pathAndQuery) {
        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(CARCMD_BASE + pathAndQuery);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(600);
                    conn.setReadTimeout(1500);
                    conn.getResponseCode();
                } catch (Throwable t) {
                    Log.w(TAG, "carCmdGet fail: " + t);
                } finally {
                    if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) {}
                }
            }
        }).start();
    }

    /** 转发命令到 CarCmd（CARCMD_BASE）。carcmd 不在/超时一律快速返回，绝不影响 8090 其他接口。 */
    private static String forwardToCarCmd(String query) {
        HttpURLConnection conn = null;
        try {
            // 对外只放行 cmd/value；hex/service/json/timeout 是 carcmd 内部调试参数，不从这里透传
            StringBuilder qs = new StringBuilder();
            String[] keys = {"cmd", "value"};
            boolean first = true;
            for (String k : keys) {
                String v = param(query, k);
                if (v == null) continue;
                qs.append(first ? "?" : "&").append(k).append('=')
                        .append(URLEncoder.encode(v, "UTF-8"));
                first = false;
            }
            URL url = new URL(CARCMD_BASE + "/run" + qs.toString());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(600);
            conn.setReadTimeout(4000);
            int code = conn.getResponseCode();
            InputStream in = code < 400 ? conn.getInputStream() : conn.getErrorStream();
            String body = readAll(in);
            if (body == null || body.isEmpty()) {
                return "{\"ok\":false,\"reason\":\"carcmd empty reply\",\"code\":" + code + "}";
            }
            return body;
        } catch (Throwable t) {
            Log.w(TAG, "forwardToCarCmd fail: " + t);
            return "{\"ok\":false,\"reason\":\"carcmd offline\"}";
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) {}
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static String param(String query, String name) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            if (i <= 0 || !name.equals(kv.substring(0, i))) {
                continue;
            }
            String v = kv.substring(i + 1);
            try {
                return URLDecoder.decode(v, "UTF-8");
            } catch (Throwable t) {
                return v;
            }
        }
        return null;
    }

    /** 读到空行为止，丢弃剩余请求头。 */
    private static void drainHeaders(InputStream in, int max) {
        int total = 0;
        try {
            while (total < max) {
                String l = readLine(in, max - total);
                if (l == null) {
                    return;
                }
                total += l.length() + 2;
                if (l.isEmpty()) {
                    return;
                }
            }
        } catch (Throwable ignore) {
            // 客户端提前断开，不影响已发出的响应
        }
    }

    /** 只读一行请求行就够，多余的头不解析。 */
    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c = -1;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                b.write(c);
            }
            if (b.size() > max) {
                break;
            }
        }
        if (c < 0 && b.size() == 0) {
            return null;
        }
        return new String(b.toByteArray(), "UTF-8");
    }

    private static void send(Socket s, int code, String type, String body) throws IOException {
        send(s, code, type, body, "");
    }

    private static void send(Socket s, int code, String type, String body, String extra)
            throws IOException {
        byte[] data = body == null ? new byte[0] : body.getBytes("UTF-8");
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(data.length).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");   /* 外部网页也能直接 fetch */
        h.append("Cache-Control: no-store\r\n");
        h.append(extra);
        h.append("Connection: close\r\n\r\n");
        OutputStream out = s.getOutputStream();
        out.write(h.toString().getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 302:
                return "Found";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            default:
                return "Error";
        }
    }
}
