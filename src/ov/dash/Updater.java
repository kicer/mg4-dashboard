package ov.dash;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 自升级。
 *
 * 车机 ROM 不允许普通 app 走 PackageInstaller（会话能建、commit 也返回成功，
 * 但系统完全不处理）。而 adbd 的 shell 用户带 INSTALL_PACKAGES 权限，所以借它：
 * 内置一个最小 adb 客户端（AdbShell）连 127.0.0.1:5555，用 shell 身份执行
 * pm install --user 0 -i com.zone.hmi.appstore -r。
 * -i 必须带 —— launcher 只认 installer=appstore 的包，否则图标不显示。
 *
 * 流程：下载固定地址的 APK → 读它自己的 versionCode 比对 → adb 安装 → 重启后对账。
 */
final class Updater {

    private static final String TAG = "OVDASH";

    /** 发版 tag 固定为 v2.x.x，附件替换即升级（ov.dash 与 carcmd 同仓库 release）。 */
    static final String URL_BASE =
            "https://git.foresh.com/kicer/mg4-dashboard/releases/download/v2.x.x/";
    /** 发版按新 tag 打包；检查更新先查 API 最新 release 的 ovdash.apk，失败/缺附件回退 URL_BASE。 */
    static final String URL_RELEASES_LATEST =
            "https://git.foresh.com/api/v1/repos/kicer/mg4-dashboard/releases/latest";
    static final String URL_OVDASH = URL_BASE + "ovdash.apk";
    static final String URL_CARCMD = URL_BASE + "carcmd.apk";
    static final String PKG_CARCMD = "ov.carcmd";

    /** 下载地址带设备标识：uuid = deviceBuild（ro.build.display.id），
     *  did = deviceId（ro.serialno 优先，读不到回退 ANDROID_ID，见 DeviceId）。 */
    private static String withIds(Context ctx, String url) {
        String uuid = DeviceId.buildId();
        String did = DeviceId.get(ctx);
        return url + (url.indexOf('?') < 0 ? "?" : "&") + "uuid=" + uuid + "&did=" + did;
    }

    interface Cb {
        void on(String text, boolean bad);
    }

    private Updater() {
    }

    /** 后台线程：下载、比对、交给 xadb 安装。cb 可为 null（广播触发时只打日志）。 */
    static void check(final Context ctx, final Cb cb) {
        say(cb, "正在检查更新…", false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                /* 前置条件：没网下载不了；adbd 没起也装不了。任一不满足就直接报错。 */
                if (!online(ctx)) {
                    say(cb, "无网络连接，无法检查更新", true);
                    return;
                }
                if (!AdbShell.reachable()) {
                    say(cb, "adbd 没开无线调试，请在车机上开启无线 adb", true);
                    return;
                }
                String url = latestAssetUrl("ovdash.apk", URL_OVDASH);
                Log.e(TAG, "update url=" + url);
                File out = new File(ctx.getCacheDir(), "update.apk");
                String err = download(withIds(ctx, url), out, cb, "下载更新包");
                if (err != null) {
                    say(cb, "下载失败：" + err, true);
                    return;
                }
                PackageInfo apk = ctx.getPackageManager()
                        .getPackageArchiveInfo(out.getAbsolutePath(), 0);
                if (apk == null) {
                    say(cb, "APK 解析失败", true);
                    return;
                }
                int cur = 0;
                try {
                    cur = ctx.getPackageManager()
                            .getPackageInfo(ctx.getPackageName(), 0).versionCode;
                } catch (Throwable ignore) {
                    // 取不到当 0
                }
                Log.e(TAG, "update check: remote=" + apk.versionCode
                        + " (" + apk.versionName + ") local=" + cur);
                if (apk.versionCode <= cur) {
                    out.delete();
                    say(cb, "已是最新 v" + apk.versionName, false);
                    return;
                }
                say(cb, "发现 v" + apk.versionName + "，正在安装…", false);
                installFile(ctx, out, apk.versionName, true,
                        DashService.config() == null ? null
                                : DashService.config().installInstaller);
            }
        }, "ovdash-update").start();
    }

    /** 下载并安装 CarCmd；装别的包不杀本进程，expectVer 传 null 跳过自更新对账。 */
    static void installCarCmd(final Context ctx, final Cb cb) {
        say(cb, "正在检查车机控制组件…", false);
        new Thread(new Runnable() {
            public void run() {
                if (!online(ctx)) { say(cb, "无网络连接", true); return; }
                if (!AdbShell.reachable()) {
                    say(cb, "adbd 没开无线调试", true);
                    return;
                }
                File out = new File(ctx.getCacheDir(), "carcmd.apk");
                String url = latestAssetUrl("carcmd.apk", URL_CARCMD);
                Log.e(TAG, "carcmd url=" + url);
                String err = download(withIds(ctx, url), out, cb, "下载车机控制");
                if (err != null) { say(cb, "下载失败：" + err, true); return; }
                PackageInfo apk = ctx.getPackageManager()
                        .getPackageArchiveInfo(out.getAbsolutePath(), 0);
                if (apk == null) { say(cb, "APK 解析失败", true); return; }

                int cur = -1;
                try {
                    cur = ctx.getPackageManager().getPackageInfo(PKG_CARCMD, 0).versionCode;
                } catch (Throwable ignore) {
                    // 没装
                }
                Log.e(TAG, "carcmd: remote=" + apk.versionCode + " (" + apk.versionName
                        + ") local=" + cur);
                /* 本地没装（cur<0）无条件装；已装则只在远端更新时装。
                   卸载后重装走前者，不看旧版本号。 */
                if (cur >= 0 && cur >= apk.versionCode) {
                    out.delete();
                    /* 版本已是最新但服务可能没起（如刚卸载重装/重启后）→ 拉起一次 */
                    try {
                        AdbShell.exec(ctx, "am start-foreground-service -n ov.carcmd/ov.carcmd.CarCmdService", 5000);
                    } catch (Throwable ignore) {}
                    say(cb, "车机控制已是最新，已启动", false);
                    return;
                }
                say(cb, "正在安装车机控制 v" + apk.versionName + "…", false);
                String res = installFile(ctx, out, null, true,
                        DashService.config() == null ? null
                                : DashService.config().installInstaller);
                if (res != null && res.contains("Success")) {
                    out.delete();
                    // 新装/更新后主动拉起一次（后台启动受限，用 adb 通道最稳）
                    try {
                        AdbShell.exec(ctx, "am start-foreground-service -n ov.carcmd/ov.carcmd.CarCmdService", 5000);
                    } catch (Throwable ignore) {}
                    say(cb, "安装成功 v" + apk.versionName + "，已启动", false);
                } else {
                    say(cb, "安装失败：" + (res == null ? "无输出" : res.trim()), true);
                }
            }
        }, "carcmd-install").start();
    }

    /* ---------------- 更多应用（扩展 tab 通用下载安装） ---------------- */

    /** 查询已安装版本：{"installed":true/false,"version":"1.0.0"}。 */
    static String moreAppStatus(Context ctx, String pkg) {
        boolean ok = false;
        String ver = "";
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(pkg, 0);
            ok = true;
            ver = pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable ignore) {
            // 未安装
        }
        try {
            JSONObject o = new JSONObject();
            o.put("installed", ok);
            o.put("version", ver);
            return o.toString();
        } catch (Throwable t) {
            return "{\"installed\":false,\"version\":\"\"}";
        }
    }

    /** 下载指定 APK，按 versionCode 比对后安装（与 installCarCmd 同流程）。 */
    static void moreAppInstall(final Context ctx, final String pkg, final String url,
                               final String name, final Cb cb) {
        say(cb, "正在检查 " + name + "…", false);
        new Thread(new Runnable() {
            public void run() {
                if (!online(ctx)) { say(cb, "无网络连接", true); return; }
                if (!AdbShell.reachable()) {
                    say(cb, "adbd 没开无线调试", true);
                    return;
                }
                File out = new File(ctx.getCacheDir(), "more_" + pkg.replaceAll("[^A-Za-z0-9_]", "_") + ".apk");
                String err = download(withIds(ctx, url), out, cb, "下载 " + name);
                if (err != null) { say(cb, "下载失败：" + err, true); return; }
                PackageInfo apk = ctx.getPackageManager().getPackageArchiveInfo(out.getAbsolutePath(), 0);
                if (apk == null) { say(cb, "APK 解析失败", true); out.delete(); return; }
                int cur = -1;
                try {
                    cur = ctx.getPackageManager().getPackageInfo(pkg, 0).versionCode;
                } catch (Throwable ignore) {
                    // 未安装
                }
                Log.e(TAG, "moreApp " + pkg + ": remote=" + apk.versionCode
                        + " (" + apk.versionName + ") local=" + cur);
                if (cur >= 0 && cur >= apk.versionCode) {
                    out.delete();
                    say(cb, name + " 已是最新 v" + apk.versionName, false);
                    return;
                }
                say(cb, "正在安装 " + name + " v" + apk.versionName + "…", false);
                String res = installFile(ctx, out, null, true,
                        DashService.config() == null ? null
                                : DashService.config().installInstaller);
                if (res != null && res.contains("Success")) {
                    out.delete();
                    String extra = Perms.lastGrantSummary();
                    say(cb, name + " 安装成功 v" + apk.versionName
                            + (extra.isEmpty() ? "" : "，" + extra), false);
                } else {
                    say(cb, "安装失败：" + (res == null ? "无输出" : res.trim()), true);
                }
            }
        }, "moreapp-install").start();
    }

    /* ---------------- Live2D 扩展 ---------------- */

    /** Live2D 支持包的下载地址（3 个 js + 自带 mark 模型）。 */
    static final String URL_LIVE2D = URL_BASE + "live2d.zip";
    /** 扩展目录：运行时和模型都在这里，不随 APK 走。 */
    static final String LIVE2D_DIR = "/sdcard/Download/ov.dash/live2d";
    static final String LIVE2D_LIB = LIVE2D_DIR + "/lib";
    static final String LIVE2D_MODEL = LIVE2D_DIR + "/model";
    private static final String[] LIVE2D_JS = {
            "live2dcubismcore.min.js", "pixi.min.js", "pixi-live2d-display.min.js"};

    /** 运行时三个 js 是不是齐了。 */
    static boolean live2dReady() {
        for (String n : LIVE2D_JS) {
            if (!new File(LIVE2D_LIB, n).isFile()) {
                return false;
            }
        }
        return true;
    }

    private static void collectModels(File dir, JSONArray a, int depth) {
        File[] fs = dir.listFiles();
        if (fs == null) {
            return;
        }
        for (File f : fs) {
            if (f.isDirectory()) {
                if (depth > 0) {
                    collectModels(f, a, depth - 1);
                }
            } else if (f.getName().endsWith(".model3.json")) {
                a.put(f.getAbsolutePath());
            }
        }
    }

    /** 设置页用：{"ready":true/false}。 */
    /** Live2D 运行库最低版本：lib/version.txt 里的整数。
     *  v1 = 4.x 时代（没有这个文件）；v2 = 换成 Cubism Core 5（支持 moc3 v5）。 */
    static final int LIVE2D_MIN_VER = 2;

    /** 本地运行库版本：读 live2d/lib/version.txt，没有/坏了当 v1（老包）。 */
    static int live2dVer() {
        try {
            File f = new File(LIVE2D_LIB, "version.txt");
            if (!f.isFile()) {
                return 1;
            }
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new FileInputStream(f), "UTF-8"));
            try {
                String line = r.readLine();
                int v = line == null ? 0 : Integer.parseInt(line.trim());
                return v > 0 ? v : 1;
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return 1;
        }
    }

    static String live2dStatus() {
        JSONObject o = new JSONObject();
        try {
            boolean ready = live2dReady();
            int ver = ready ? live2dVer() : 0;
            o.put("ready", ready);
            o.put("ver", ver);
            o.put("minVer", LIVE2D_MIN_VER);
            o.put("needUpdate", ready && ver < LIVE2D_MIN_VER);
        } catch (Throwable ignore) {
            // ignore
        }
        return o.toString();
    }

    /** 下载并解压 Live2D 支持包（3 个 js + mark 模型）到 live2d/。 */
    static void installLive2D(final Context ctx, final Cb cb) {
        say(cb, "正在下载 Live2D 支持包…", false);
        new Thread(new Runnable() {
            public void run() {
                if (!online(ctx)) {
                    say(cb, "无网络连接", true);
                    return;
                }
                File out = new File(ctx.getCacheDir(), "live2d.zip");
                String url = latestAssetUrl("live2d.zip", URL_LIVE2D);
                Log.e(TAG, "live2d url=" + url);
                String err = download(withIds(ctx, url), out, cb, "下载 Live2D 支持包");
                if (err != null) {
                    say(cb, "下载失败：" + err, true);
                    return;
                }
                try {
                    int n = unzip(out, new File(LIVE2D_DIR));
                    out.delete();
                    /* 首次安装：config.live2d 空的话，自动启用包里那个模型 */
                    autoEnableLive2D(ctx);
                    say(cb, "Live2D 支持包已就绪（" + n + " 个文件）", false);
                    /* 页面重载一次才会去加载运行时（之前失败过的话也只有这样才能重试） */
                    ctx.sendBroadcast(new Intent(DashService.ACTION_RELOAD)
                            .setPackage(ctx.getPackageName()));
                } catch (Throwable t) {
                    say(cb, "解压失败：" + t, true);
                }
            }
        }, "live2d-install").start();
    }

    /** config.live2d 为空时，拿 model/ 下扫到的第一个模型自动启用。 */
    static void autoEnableLive2D(Context ctx) {
        try {
            File cf = new File(Paths.root(ctx), "config.json");
            Config c = Config.load(cf);
            if (c.live2d != null && !c.live2d.isEmpty()) {
                return;
            }
            JSONArray a = new JSONArray();
            collectModels(new File(LIVE2D_MODEL), a, 3);
            if (a.length() == 0) {
                return;
            }
            c.live2d = a.optString(0);
            c.save(cf);
            ctx.sendBroadcast(new Intent(DashService.ACTION_CONFIG).setPackage(ctx.getPackageName()));
        } catch (Throwable ignore) {
            // ignore
        }
    }

    /** 从 zip 导入模型：解到 model/<zip 名>/，返回里面的 model3.json 路径（失败返回空串）。 */
    static String importModelZip(String zipPath) {
        try {
            File zip = new File(zipPath);
            if (!zip.isFile()) {
                return "";
            }
            String name = zip.getName();
            if (name.toLowerCase().endsWith(".zip")) {
                name = name.substring(0, name.length() - 4);
            }
            File dst = new File(LIVE2D_MODEL, name);
            unzip(zip, dst);
            JSONArray a = new JSONArray();
            collectModels(dst, a, 3);
            return a.length() > 0 ? a.optString(0) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /** 把 zip 解到 dst，返回文件数。只允许落在 dst 内（防 zip slip）。 */
    static int unzip(File zip, File dst) throws Exception {
        String root = dst.getCanonicalPath() + File.separator;
        int n = 0;
        ZipInputStream zi = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip)));
        try {
            ZipEntry e;
            byte[] b = new byte[8192];
            while ((e = zi.getNextEntry()) != null) {
                File f = new File(dst, e.getName());
                if (!f.getCanonicalPath().startsWith(root)) {
                    continue;
                }
                if (e.isDirectory()) {
                    f.mkdirs();
                    continue;
                }
                File p = f.getParentFile();
                if (p != null) {
                    p.mkdirs();
                }
                FileOutputStream fo = new FileOutputStream(f);
                try {
                    int r;
                    while ((r = zi.read(b)) > 0) {
                        fo.write(b, 0, r);
                    }
                } finally {
                    fo.close();
                }
                n++;
            }
        } finally {
            zi.close();
        }
        return n;
    }

    /**
     * 自己试着把 adbd 的 TCP 监听打开，用车机自带无线 adb 那套命令序列：
     * sys.usb.config none → service.adb.tcp.port 5555 → sys.usb.config adb。
     * 中间那步会触发 init 重启 adbd。属性写不进去（SELinux 拒绝）就只能靠用户手动开。
     */
    // ---------------- 线上清单 / 主题安装 ----------------

    /** GET 一个 JSON 文本（自动带 uuid/did）；没网 / 非 200 / 超时一律返回 null，不扰民。 */
    static String marketGet(Context ctx, String base, String path) {
        if (base == null || base.trim().isEmpty()) {
            return null;
        }
        HttpURLConnection c = null;
        try {
            String b = base.trim();
            while (b.endsWith("/")) {
                b = b.substring(0, b.length() - 1);
            }
            String url = withIds(ctx, b + "/" + path);
            Log.e(TAG, "market: " + url);
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
            c.setInstanceFollowRedirects(true);
            if (c.getResponseCode() != 200) {
                return null;
            }
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && bo.size() < 2 * 1024 * 1024) {
                bo.write(buf, 0, n);
            }
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            Log.e(TAG, "market fail: " + t);
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** 下载并安装主题 zip：sha256 校验 → 解到 themes/<id>/（黑名单过滤）。成功回 null。 */
    static String installTheme(Context ctx, String id, String url, String sha256, Cb cb) {
        return installZip(ctx, id, url, sha256, cb, new File(Paths.backupDir(), "themes"),
                "manifest.json", null, "主题");
    }

    /** 下载并安装一个萌宠模型 zip：解到 live2d/model/<id>/（黑名单同主题）。 */
    static String installPet(Context ctx, String id, String url, String sha256, Cb cb) {
        return installZip(ctx, id, url, sha256, cb, new File(LIVE2D_DIR, "model"),
                null, ".model3.json", "模型");
    }

    /** 通用：下载 zip → 校 sha256 → 解到 root/<id>/（先解到 .tmp-<id> 再换名）。
     *  needFile 非空要求解压后有这个文件；needExt 非空要求在两层内能找到该后缀。 */
    private static String installZip(Context ctx, String id, String url, String sha256, Cb cb,
                                     File root, String needFile, String needExt, String what) {
        if (id == null || id.isEmpty() || id.indexOf('/') >= 0 || id.contains("..")
                || id.startsWith(".")) {
            return what + " id 非法";
        }
        if (url == null || url.isEmpty()) {
            return "没有下载地址";
        }
        File zip = new File(ctx.getCacheDir(), "pkg-" + id + ".zip");
        try {
            String err = download(withIds(ctx, url), zip, cb, "下载" + what);
            if (err != null) {
                return err;
            }
            if (sha256 != null && !sha256.trim().isEmpty()
                    && !sha256.trim().equalsIgnoreCase(sha256Of(zip))) {
                return "sha256 不匹配";
            }
            File dst = new File(root, id);
            File tmp = new File(root, ".tmp-" + id);
            root.mkdirs();
            deleteRec(tmp);
            if (!tmp.mkdirs()) {
                return "建目录失败: " + tmp;
            }
            int n = unzipTheme(zip, tmp);
            if (needFile != null && !new File(tmp, needFile).isFile()) {
                deleteRec(tmp);
                return "zip 里没有 " + needFile;
            }
            if (needExt != null && findExt(tmp, needExt, 2) == null) {
                deleteRec(tmp);
                return "zip 里没有 " + needExt;
            }
            deleteRec(dst);
            if (!tmp.renameTo(dst)) {
                deleteRec(tmp);
                return "安装失败（改名）";
            }
            say(cb, "已安装 " + id + "（" + n + " 个文件）", false);
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        } finally {
            zip.delete();
        }
    }

    /** 在 dir 下 depth 层内找第一个以 ext 结尾的文件，没有返回 null。 */
    private static File findExt(File dir, String ext, int depth) {
        File[] fs = dir.listFiles();
        if (fs == null) {
            return null;
        }
        for (int i = 0; i < fs.length; i++) {
            if (fs[i].isFile() && fs[i].getName().endsWith(ext)) {
                return fs[i];
            }
        }
        if (depth <= 0) {
            return null;
        }
        for (int i = 0; i < fs.length; i++) {
            if (fs[i].isDirectory()) {
                File f = findExt(fs[i], ext, depth - 1);
                if (f != null) {
                    return f;
                }
            }
        }
        return null;
    }

    /** 解主题 zip：拒绝对路径/.. 与黑名单名（配置/库/keys/themes 自身），只允许落在 dst 内。 */
    private static int unzipTheme(File zip, File dst) throws Exception {
        String root = dst.getCanonicalPath() + File.separator;
        int n = 0;
        ZipInputStream zi = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)));
        try {
            ZipEntry e;
            byte[] b = new byte[8192];
            while ((e = zi.getNextEntry()) != null) {
                String name = e.getName();
                if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("..")) {
                    continue;
                }
                if (themeBadName(name)) {
                    continue;
                }
                File f = new File(dst, name);
                if (!f.getCanonicalPath().startsWith(root)) {
                    continue;
                }
                if (e.isDirectory()) {
                    f.mkdirs();
                    continue;
                }
                File p = f.getParentFile();
                if (p != null) {
                    p.mkdirs();
                }
                FileOutputStream fo = new FileOutputStream(f);
                try {
                    int r;
                    while ((r = zi.read(b)) > 0) {
                        fo.write(b, 0, r);
                    }
                } finally {
                    closeQuietly(fo);
                }
                n++;
            }
        } finally {
            closeQuietly(zi);
        }
        return n;
    }

    /** 主题 zip 里不允许出现的文件名（任一层目录）：确认/库/钥匙/themes/隐藏文件。 */
    private static boolean themeBadName(String name) {
        String[] segs = name.split("/");
        for (int i = 0; i < segs.length; i++) {
            String s = segs[i];
            if (s.isEmpty() || s.equals(".")) {
                continue;
            }
            if (s.startsWith(".")) {
                return true;
            }
            if (s.equals("themes") || s.equals("config.json") || s.equals("keys.txt")
                    || s.startsWith("ovdash.db")) {
                return true;
            }
        }
        return false;
    }

    /** 文件 sha256（小写十六进制）。 */
    private static String sha256Of(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                md.update(b, 0, n);
            }
        } finally {
            closeQuietly(in);
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d.length; i++) {
            sb.append(Integer.toHexString((d[i] & 0xff) | 0x100).substring(1));
        }
        return sb.toString();
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] fs = f.listFiles();
        if (fs != null) {
            for (int i = 0; i < fs.length; i++) {
                deleteRec(fs[i]);
            }
        }
        f.delete();
    }

    /**
     * 当前有没有能上网的网络。不限定 WiFi —— 车机有 4G 模块，
     * 没连热点时走蜂窝一样能下载。
     */
    private static boolean online(Context ctx) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true;                 /* 拿不到就别拦着 */
            }
            android.net.Network n = cm.getActiveNetwork();
            if (n == null) {
                return false;
            }
            android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null
                    && c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable t) {
            Log.e(TAG, "online fail: " + t);
            return true;
        }
    }

    private static void say(Cb cb, String text, boolean bad) {
        Log.e(TAG, "update: " + text);
        if (cb != null) {
            cb.on(text, bad);
        }
    }

    /**
     * 统一取址：API 优先（/releases/latest 按附件名找），找不到或失败回退 fallback url。
     * 三个下载点（ovdash / carcmd / live2d）都走这里；发新版若带上对应附件即自动生效，
     * 不带则自动回退 v2.x.x 的固定地址。
     */
    static String latestAssetUrl(String assetName, String fallback) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(URL_RELEASES_LATEST).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(8000);
            if (c.getResponseCode() != 200) {
                return fallback;
            }
            StringBuilder sb = new StringBuilder();
            InputStream in = c.getInputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
            in.close();
            JSONObject rel = new JSONObject(sb.toString());
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) {
                for (int j = 0; j < assets.length(); j++) {
                    JSONObject a = assets.getJSONObject(j);
                    if (assetName.equals(a.optString("name"))) {
                        String u = a.optString("browser_download_url", "");
                        if (u.length() > 0) return u;
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "latestAssetUrl " + assetName + " fail: " + t);
        } finally {
            if (c != null) c.disconnect();
        }
        return fallback;
    }

    private static String download(String url, File out, Cb cb, String label) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code != 200) {
                return "HTTP " + code;
            }
            InputStream in = c.getInputStream();
            FileOutputStream fos = new FileOutputStream(out);
            try {
                byte[] b = new byte[8192];
                int n;
                long done = 0, lastNotify = 0;
                long total = c.getContentLengthLong();
                while ((n = in.read(b)) > 0) {
                    fos.write(b, 0, n);
                    done += n;
                    /* 每 128KB 回传一次进度，4G 慢速下 toast 也能不断刷新 */
                    if (cb != null && done - lastNotify >= 128 * 1024) {
                        String pct = total > 0 ? (" " + (done * 100 / total) + "%") : "";
                        say(cb, label + pct, false);
                        lastNotify = done;
                    }
                }
            } finally {
                closeQuietly(in);
                closeQuietly(fos);
            }
            Log.e(TAG, "update: downloaded " + out.length() + " bytes");
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** 装之前写下目标版本，下次启动对账用。 */
    private static final String PENDING = "/sdcard/Download/ovdash-pending.txt";
    /** pm install 的输出现写到这，再单独 cat 回来（见 installFile 注释）。
     *  必须落在 /data/local/tmp：pm 只是 cmd 的壳，cmd 会把自己的 stdout/stderr fd 通过 binder
     *  交给 system_server；重定向到 /sdcard（FUSE）时该 fd 传递被 SELinux 拒，
     *  整个事务失败，只会拿到“Failure calling service package: Failed transaction (2147483646)”。 */
    private static final String LOG = "/data/local/tmp/.ovinstall.log";

    /**
     * 走内置 adb：APK 先落到 /sdcard/Download（保持原文件名），再让 shell 身份 pm install。
     * 同步返回命令输出，调用方自己看里面有没有 Success。
     *
     * 装的是本应用时 pm install 会立刻杀掉本进程，所以这种情况下这个返回值
     * 永远到不了调用方，HTTP 连接会直接断开 —— 前端据此判断「在重启」。
     */
    static String installFile(Context ctx, File apk, String expectVer,
                              boolean keepIcon, String installer) {
        return installFile(ctx, apk, expectVer, keepIcon, installer, true);
    }

    /**
     * @param grant 装成功后按该包自己申请的权限自动补（所有 APK 安装路径都汇到这里，
     *              所以写在这一层：更多应用 / carcmd / 广播 / 控制台上传都自动带上）。
     *              装 ov.dash 自己时进程会被 pm install 杀掉，走不到补权限那段。
     */
    static String installFile(Context ctx, File apk, String expectVer,
                              boolean keepIcon, String installer, boolean grant) {
        try {
            File dst = new File("/sdcard/Download", apk.getName());
            Paths.copyFile(apk, dst);
            if (expectVer != null) {
                /* 手动上传的包装完不知道版本，跳过对账 */
                writeText(new File(PENDING), expectVer);
            }
            /* keepIcon=false 时不带 -i：installer 会变成 shell，桌面图标可能不出现 */
            /* 文件名可能带空格和括号（浏览器重名会加 “ (1)”），shell 里必须引起来，
             * 不然 (1) 被当成子 shell 语法，整条 pm install 根本不会执行 */
            String quoted = "'" + dst.getAbsolutePath().replace("'", "'\\''") + "'";
            String inst = keepIcon && installer != null && !installer.isEmpty()
                    ? "-i " + installer + " " : "";
            /* 机型不同安装流程不同，一开始就分开：
             * MG4X：先拷到 /data/local/tmp 再装 —— APK 留在 /sdcard 时 system_server 读 FUSE 被
             *         SELinux 拒（avc denied read fuse），pm install 只会报 Can't open file
             * MG4 ：直接用 /sdcard/Download 里的文件装（一直能用，不动） */
            String cmd;
            if ("MG4X".equals(DeviceId.type())) {
                String tmp = "/data/local/tmp/" + dst.getName();
                String qtmp = "'" + tmp.replace("'", "'\\''") + "'";
                /* 头尾都 rm：装自身时 pm install 会杀本进程，尾部那条经常执行不到，
                 * 上一次的残留 APK 靠头部这条清掉 */
                cmd = "rm -f " + qtmp + "; (cp " + quoted + " " + qtmp + " && pm install --user 0 "
                        + inst + "-r " + qtmp + ") > '" + LOG + "' 2>&1; rm -f " + qtmp;
            } else {
                cmd = "pm install --user 0 " + inst + "-r " + quoted
                        + " > '" + LOG + "' 2>&1";
            }
            Log.e(TAG, "update: " + cmd);
            try {
                /* 输出不要了：adbd 的 shell 流里 Success 经常在第二帧，
                 * exec() 收到 A_CLSE 就返回，拿不全；重定向到文件再读更稳 */
                AdbShell.exec(ctx, cmd, 60000);
            } catch (Throwable ignore) {
                // 装本应用时进程会在这里被 pm install 杀掉
            }
            String out;
            try {
                out = AdbShell.exec(ctx, "cat '" + LOG + "'", 5000);
            } catch (Throwable t) {
                out = "";
            }
            Log.e(TAG, "update result: " + out);
            if (grant && out != null && out.contains("Success")) {
                grantAfterInstall(ctx, apk);
            }
            return out;
        } catch (Throwable t) {
            /* 装自己时会走到这里：进程被 pm install 杀掉，socket 断开是预期行为 */
            Log.e(TAG, "update: install 结束: " + t);
            return "异常：" + t;
        }
    }

    /** 装完补权限：包名从 APK 自己解析，不靠调用方传（装自己就跳过）。 */
    private static void grantAfterInstall(Context ctx, File apk) {
        try {
            PackageInfo pi = ctx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            String pkg = pi == null ? null : pi.packageName;
            if (pkg == null || pkg.isEmpty() || pkg.equals(ctx.getPackageName())) {
                return;
            }
            Log.e(TAG, "install grant " + pkg + ": " + Perms.grantFor(ctx, pkg));
        } catch (Throwable t) {
            Log.e(TAG, "install grant fail: " + t);
        }
    }

    /** 重启后对账：预期版本 == 当前版本 → 装成功，否则失败。 */
    static void checkPending(Context ctx) {
        File f = new File(PENDING);
        if (!f.exists()) {
            return;
        }
        String want = "";
        try {
            byte[] b = new byte[(int) f.length()];
            FileInputStream fis = new FileInputStream(f);
            try {
                int off = 0;
                while (off < b.length) {
                    int n = fis.read(b, off, b.length - off);
                    if (n <= 0) {
                        break;
                    }
                    off += n;
                }
            } finally {
                fis.close();
            }
            want = new String(b, "UTF-8").trim();
        } catch (Throwable t) {
            Log.e(TAG, "pending read fail: " + t);
        }
        f.delete();

        String now = "";
        try {
            now = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable ignore) {
            // 取不到就算了
        }
        if (want.isEmpty()) {
            return;
        }
        if (want.equals(now)) {
            Log.e(TAG, "升级成功：" + want);
        } else {
            Log.e(TAG, "升级失败：期望 " + want + "，实际 " + now);
        }
    }

    private static void writeText(File f, String text) {
        try {
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(text.getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            Log.e(TAG, "write " + f + " fail: " + t);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) {
                c.close();
            }
        } catch (Throwable ignore) {
            // ignore
        }
    }
}
