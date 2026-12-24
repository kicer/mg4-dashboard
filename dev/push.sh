#!/bin/bash
# 编译 ovdash.apk → 连接车机 → 安装 → 启动 ov.dash → 回桌面
# 用法：dev/push.sh
#   车机地址不同：PHONE=192.168.43.25:5555 dev/push.sh
set -e
PHONE=${PHONE:-192.168.43.25:5555}
cd "$(dirname "$0")/.."

echo "== 编译 =="
./build.sh

echo "== 连接 $PHONE =="
adb connect "$PHONE"

echo "== 安装 =="
adb -s "$PHONE" install -r -i com.zone.hmi.appstore ovdash.apk

echo "== 启动并回桌面 =="
adb -s "$PHONE" shell am start -n ov.dash/.Main >/dev/null
sleep 3
adb -s "$PHONE" shell input keyevent KEYCODE_HOME

echo "== 状态 =="
curl -s -m 8 "http://${PHONE%%:*}:8090/health" || true
echo
echo "完成"
