#!/bin/bash
# 车机 launcher 只列「installer == com.zone.hmi.appstore 且带 LAUNCHER 入口」的包。
# 用这个脚本把任意系统 app 拉进 / 撤出应用菜单（只改包管理器的安装来源字段，不重装、
# 不动 APK 和签名）。
#
# 用法：
#   ./set-installer.sh show <包名>     拉进菜单（pm set-installer <pkg> com.zone.hmi.appstore）
#   ./set-installer.sh hide <包名>     撤出菜单（installer 还原成 null）
#
# 为什么 hide 不走 pm set-installer：它不接受 null（报 Unknown installer package: null，
# 把 null 当包名去校验）。所以用 ClearInstaller.dex，靠 app_process 以 shell 身份反射调
# IPackageManager.setInstallerPackageName(pkg, null)。改完就把车机上的临时 dex 删掉。
#
# 改完 launcher 要重新拉一次应用列表：
#   adb shell am force-stop com.zone.hmi.launcher
#   adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME
set -e

OP="$1"
PKG="$2"
[ -z "$OP" ] || [ -z "$PKG" ] && { echo "用法: $0 show|hide <包名>"; exit 1; }
HERE="$(cd "$(dirname "$0")" && pwd)"

case "$OP" in
  show)
    adb shell "pm set-installer $PKG com.zone.hmi.appstore" >/dev/null
    ;;
  hide)
    adb push "$HERE/ClearInstaller.dex" /data/local/tmp/clr.dex >/dev/null
    adb shell "CLASSPATH=/data/local/tmp/clr.dex app_process /system/bin ClearInstaller $PKG"
    adb shell "rm -f /data/local/tmp/clr.dex"     # 别在车机上留东西
    ;;
  *)
    echo "用法: $0 show|hide <包名>"; exit 1
    ;;
esac

adb shell "pm list packages -i | grep $PKG"
