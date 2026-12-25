#!/bin/bash
# 按指定版本编译 ovdash.apk，并上传/替换 gitea release <tag> 下的 ovdash.apk
# 用法：./dev/release-apk.sh 2.3.3 [tag]     tag 默认 v<版本号>
set -e

VER="$1"
[ -z "$VER" ] && { echo "用法: $0 <版本号，如 2.3.3> [tag]"; exit 1; }
CODE=$(echo "$VER" | awk -F. '{printf "%d%d%02d", $1, $2, $3}')
[ "$CODE" -gt 0 ] 2>/dev/null || { echo "版本号格式不对: $VER"; exit 1; }
TAG="${2:-v$VER}"

cd "$(dirname "$0")/.."
MF=AndroidManifest.xml
P=$(security find-internet-password -s git.foresh.com -w 2>/dev/null)
[ -n "$P" ] || { echo "keychain 里没找到 git.foresh.com 密码"; exit 1; }

API=https://git.foresh.com/api/v1/repos/kicer/mg4-dashboard/releases
echo "== 版本 $VER (code $CODE, tag $TAG) =="

# 只改 manifest 里的版本号；versionName 变了才会同步页面资源到车机
sed -i '' -E "s/android:versionCode=\"[0-9]+\"/android:versionCode=\"$CODE\"/; \
              s/android:versionName=\"[0-9.]+\"/android:versionName=\"$VER\"/" "$MF"
grep -E 'versionCode|versionName' "$MF" | head -2

echo "== 编译 =="
./build.sh >/dev/null
~/workspace/android/sdk/build-tools/35.0.0/aapt2 dump badging ovdash.apk | head -1

# 找已有 release（按 tag），没有就创建
RID=$(curl -s -u "kicer:$P" "$API" | python3 -c "
import json,sys
tag='$TAG'
for r in json.load(sys.stdin):
    if r.get('tag_name')==tag: print(r['id']); break
")
if [ -z "$RID" ]; then
    echo "== 创建 release $TAG =="
    RID=$(curl -s -u "kicer:$P" -X POST -H 'Content-Type: application/json' \
        -d "{\"tag_name\":\"$TAG\",\"name\":\"$TAG\"}" \
        "$API" | python3 -c "import json,sys; print(json.load(sys.stdin).get('id',''))")
fi
[ -n "$RID" ] || { echo "创建/获取 release 失败"; exit 1; }
REPO="$API/$RID"
echo "== release id=$RID =="

echo "== 删旧 ovdash.apk 附件 =="
AID=$(curl -s -u "kicer:$P" "$REPO" | python3 -c "
import json,sys
for a in json.load(sys.stdin).get('assets',[]):
    if a['name']=='ovdash.apk': print(a['id']); break
")
[ -n "$AID" ] && curl -s -o /dev/null -w "  DELETE $AID -> %{http_code}\n" \
    -X DELETE -u "kicer:$P" "$REPO/assets/$AID"

echo "== 传新 ovdash.apk =="
curl -s -u "kicer:$P" -X POST -F "attachment=@ovdash.apk" \
    "$REPO/assets?name=ovdash.apk" | python3 -c "
import json,sys
d=json.load(sys.stdin)
print('  id', d.get('id'), d.get('name'), d.get('size'), d.get('created_at'))
"
echo "== 完成 =="
echo "https://git.foresh.com/kicer/mg4-dashboard/releases/download/$TAG/ovdash.apk"
