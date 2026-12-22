// 把包的 installer 清成 null（从车机菜单里撤掉），配合 dev/set-installer.sh hide 用。
// 为什么不用 pm set-installer：它不接受 null（Unknown installer package: null）。
// 车机上跑：CLASSPATH=/data/local/tmp/clr.dex app_process /system/bin ClearInstaller <包名>
// 重新编译：javac --release 8 ClearInstaller.java && d8 --min-api 30 ClearInstaller.class
import java.lang.reflect.Method;

public class ClearInstaller {
    public static void main(String[] args) throws Exception {
        String pkg = args[0];
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Object binder = sm.getMethod("getService", String.class).invoke(null, "package");
        Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
        Object pm = stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
        Class<?> iface = Class.forName("android.content.pm.IPackageManager");
        Method m = iface.getMethod("setInstallerPackageName", String.class, String.class);
        m.invoke(pm, pkg, null);
        System.out.println("OK cleared installer: " + pkg);
    }
}
