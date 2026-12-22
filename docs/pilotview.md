# pilotview（智驾视图 / 副屏仪表）

`com.zone.hmi.pilotview`，装在这台 AH4 上（`/vendor/app/ZonePilotView/ZonePilotView.apk`，
8,714,747 B，sha256 `3e5c2be0badb9b46…`，versionName `1.00.00.es37` / versionCode 10000）。
3D 渲染实际由另一个包 `com.zone.service.pilotkanziservice`（182 MB Kanzi 版）完成。

倒推用的资料都在任务目录 `16-pilotview/`：`ZonePilotView.apk`、`ZonePilotView-分析.md`、
`data_params.md`（kanzi 数据模型）、`textures/`、`screen_d0.png` 等。

## 1. 组件

| 类型 | 名字 | 说明 |
|---|---|---|
| Activity | `.Main` | 全屏 1920×1080（`BASE_APPLICATION`），**带 LAUNCHER 图标** |
| Activity | `.ClusterSR` | 副屏（display 1）仪表表面 |
| Receiver | `.PVWindowReceiver` | 只听 `com.zone.smart.dock.open.pv`，收到打 `FloatingManager.showOrHideWindow()` —— **toggle**，不是 open |
| Service | `.PvService` | AIDL `com.zone.hmi.pv.aidl.PvService` |
| Service | `.PilotViewCoreService` / `.ServiceHelper` / `.service.RenderService` | `com.zone.api.soa` |

权限：`SYSTEM_ALERT_WINDOW` / `SYSTEM_OVERLAY_WINDOW` / `FOREGROUND_SERVICE` / `WAKE_LOCK` 等。

## 2. 三种窗口形态（实测）

| 形态 | 命令 | display | 类型 | 尺寸 | 焦点 |
|---|---|---|---|---|---|
| A 全屏·主屏 | `adb shell am start -n com.zone.hmi.pilotview/.Main` | 0 | `BASE_APPLICATION` | 1920×1080 | **抢焦点** |
| B 副屏仪表 | `adb shell am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR` | 1 | `BASE_APPLICATION` | fill×fill | 在副屏 |
| C 小面板 | `adb shell am broadcast -n com.zone.hmi.pilotview/.PVWindowReceiver -a com.zone.smart.dock.open.pv` | 0 | `APPLICATION_OVERLAY` | 542×904 | `NOT_FOCUSABLE NOT_TOUCH_MODAL` |

注意事项：

- 关掉：`adb shell am force-stop com.zone.hmi.pilotview`（BACK 和几个 close 广播都无效）。
  force-stop 之后该包进 **stopped 状态**，隐式广播被丢 —— 形态 C 必须带 `-n`（写全包名，`...` 不行）。
- 形态 C 是 **toggle**：再发一次同一条广播就把小面板挪到屏外（`mAttrs` 从 `(0,0)` 变 `(0,1080)`），
  第三次又出来。窗口不销毁（`mViewVisibility` 仍 0x0）。
- `am start .Main` 会顺带把 C 的窗口也建出来（停在屏幕外）。
- 实测 `dumpsys window windows` 看窗口、`/json` 的 `topWins` 看无障碍侧的样子。

## 3. 和 ov.dash 前台判定的冲突（已修两处）

pilotview 的 A 形态是 **`type=1`（TYPE_APPLICATION）+ `focused` + `display 0` + 1920×1080**，
完全满足 `TopWatcher` 的候选条件 → 会被当成前台应用 → `isOnDesktop()` false → 主屏浮层隐藏。

这是**预期行为**（它真的盖满主屏），不是 bug。真正踩坑的是两处：

### 3.1 副屏窗口事件被当成前台（`c6b6774`）

副屏 pilotview（`display 1`）或 `com.zone.service.pilotkanziservice`
（`cls=android.widget.RelativeLayout`，就是别人报告里那个）也会发 `TYPE_WINDOW_STATE_CHANGED`。
它们 `getWindows()` 列表里根本不在（`getWindows()` 只列主屏窗口），于是走 NO-FG → `topPkg=null`
→ `isOnDesktop()` 把 null 当「未知 = 桌面」→ 浮层盖到还在全屏的地图上。

修法：`TopWatcher.onAccessibilityEvent()` 先认事件自己的窗口（`ev.getWindowId()`）：

- 窗口在列表里但 `displayId != 0` → **SKIP**（`topLastRej` 记 `not-main-display`）
- 窗口不在列表里 **且** 主屏没有 focused 应用窗口 → **SKIP**（`win-not-listed`）

### 3.2 `bounds` 全是 0 的瞬时态被当小窗拒掉（`70015a7`）

`am start .Main` 启动瞬间，无障碍窗口列表里该窗口偶尔是 `b=[0,0,0,0]`（还没 layout；WMS 侧是
`fill×fill`）。面积 0 → `cover=0% < WIN_MIN_COVER(5%)` → `found=null` → NO-FG → `topPkg=null`
→ 浮层盖到全屏的 pilotview 上。

**同一个 `am start .Main`，两次结果不一样**（一次 bounds 正常 → 隐藏，一次 0 → 盖上去），是竞态。

修法：`sizeUnknown = b.width()<=0 || b.height()<=0` 时按包名兜底认下它；
5% 阈值不动（换挡小窗、CarVoice 591×360 dialog 仍会被挡，那条是 `3bb1428` 加进来的）。

### 3.3 同一个 app 的小窗（子面板/弹层）把 topPkg 打成 null

实测：`com.android.gallery3d` 打开后正常（ACCEPT 1920×1080），但点左上角「切换模式」
弹个 SubPanel（116×292 / cover=2%，或 239×237 / 3%）并抢到焦点 → 面积不过阈值被拒 →
`found=null` → NO-FG → `topPkg=null` → 浮层盖到全屏相册上。

修法：小窗被拒时记下它的包 `smallPkg`；当 `found==null && smallPkg.equals(topPkg)` 时
**沿用 topPkg、不 fire**（`KEEP <尺寸>` 日志）。

“同一个包”才沿用是关键：

| 场景 | 小窗包 vs topPkg | 走哪条 | 结果 |
|---|---|---|---|
| 相册 SubPanel | `gallery3d` == `gallery3d` | KEEP | 浮层继续隐藏 |
| 桌面上别人的小浮窗 | `xxx` ≠ `launcher` | NO-FG → null | 浮层显示（不会“小浮窗挂着我再也出不来”）|
| 别的 app 小窗顶着全屏 app A | `xxx` ≠ `A` | NO-FG → null | 浮层显示（与之前一致） |

不去删 5% 阈值的原因：一旦不清，桌面上任何 focused 的小浮窗 app 都会把 `topPkg` 顶成它的包，
`isOnDesktop()` 为 false，主屏浮层就再也不出来。

## 4. 数据从哪来（为什么只看到车模）

APK 自带零束的 **ADS（智驾）SDK**（`IAdsService` / `IAdsCallback` / `AdsCallbackFlag` /
`AdsRequestType`），车道相关 getter 一整套：

```
getLaneC0..C3 / getLaneMarkerType / getLaneViewRangeStart..End
getNoaLaneStatus / getLaneChngCnfmSts / getLaneChngWrnngSts / getAutoLaneChng*
```

对应 `keys.txt` 里的 28 个 `ILANE*` 信号（`ILANE0..3_C0..C3 / MARKERTYPE / VIEWRANGE*`）。
但本车（无智驾硬件）实测全是默认值：

```
ILANE0_C0=-8  ILANE0_C1=-1  ILANE0_C2=-0.03124285  ILANE0_C3≈0
ILANE0_MARKERTYPE=0  VIEWRANGESTART=0  VIEWRANGEEND=0     （1~3 号车道同样）
ADAS_* 18 个字段也全 0
```

所以 3D 里只有车模，车道线/变道引导/目标车都不会出现 —— **不是不会画，是没数据**。

kanzi 场景（`pilotkanziservice` 的 `assets/data.xml`，属性表见 `16-pilotview/data_params.md`）
里车道相关参数是齐的：

| 组 | 参数（都在 `Cluster.PilotView.Lane.*` 下） |
|---|---|
| 拟合曲线 | `LowLineC0..C3_Left` / `_Right`（float） |
| 线型/颜色 | `LowLineType_*`（2 实线 3 虚线…）、`LowLineColor_*`（0/1/2 白 3 黄 4 蓝） |
| 功能线 | `LowLineFuncStatus_*`（1 蓝生长 2 蓝实 3 红实 4 红闪 5 蓝闪） |
| 起止 | `LowLineStart_*` / `LowLineEnd_*` |
| 车道状态 | `FuncStatus_Self/_Left/_Right`、`LaneID_*`、`CruiseLaneStatus`、`RoadedgeState_*` |
| 其它 | `ArrowState`、`Horizonlinetate` |

再往外：`Cluster.Adas.RoadLane_Pro.Status`（自车道高亮）、`Cluster.Adas.ChangeLane.*`（变道）、
`Cluster.PilotView.Common.PVState`（0 hidden / 1 show）。

### 4.1 想自己灌数据的话（未验证，只挖到通道）

- 服务：`com.zone.service.pilotkanziservice/.zone3d.datamanager.DataService`，
  action `com.zone.service.pilotview.aidl.DataService`
- 接口：`com.zone.service.pilotview.IDataInterface`
  ```
  setDataBool/Double/Int/String(String, String, value)
  registerListener(String, IDataReceive) / unregisterListener
  ```
  实现是 `w1.a`：`setData*` = 存一份 + fan-out 给 `registerListener` 过的客户端
  （kanzi 侧注册了才收得到 → 得先让 pilotview 开着）
- 键名是**点分路径**，kanziservice 自己调用点里看到过：
  `Zone3DService.Media.Title` / `Zone3DService.Media.ImagePath` / `Zone3DService.Media.DefaultMediaState`
  → 车道那套多半是 `Cluster.PilotView.Lane.LowLineC0_Left` 这种，还没试通
- 还有 `IKanziServices`（`Zone3DRenderingService` 给）带同样的 `setData*`

下一步如果能绑上，就在 ov.dash 加个调试端点（如 `/kanzi?k=…&t=i|f&v=…`）绑定 + transact 灌值，
再开着 pilotview 全屏看 3D 里出不出车道线。

## 5. 让它出现在车机菜单里（已验证有效）

`pm set-installer` 改安装渠道就行：

```bash
adb shell pm set-installer com.zone.hmi.pilotview com.zone.hmi.appstore
adb shell pm list packages -i | grep pilotview
# package:com.zone.hmi.pilotview  installer=com.zone.hmi.appstore
```

原因在 launcher（`/vendor/app/Main_Launcher/Main_Launcher.apk` → `classes2.dex`，
`j1.c$a.invoke()`）：

```java
if (TextUtils.equals(pm.getInstallerPackageName(pi.packageName), "com.zone.hmi.appstore")) { ... }  // "getMarketApp: <pkg> -- <label>"
if (pm.getLaunchIntentForPackage(pkg) != null) list.add(...);   // 没有启动入口会跳过
```

pilotview 的 `.Main` 带 LAUNCHER category（`cmd package query-activities` 能查到），第二个条件满足。
改完 installer 后 launcher 需要重新拉一次应用列表（logcat 里会有 `getMarketApp` 日志），
实测**菜单里已经能看到 pilotview**（用户确认）。

还原（撤出菜单）：

```bash
dev/set-installer.sh show com.zone.hmi.pilotview    # 拉进菜单（pm set-installer … com.zone.hmi.appstore）
dev/set-installer.sh hide com.zone.hmi.pilotview    # 撤出菜单（installer 回 null）
```

`hide` 不能直接 `pm set-installer <pkg> null`——会报 `Unknown installer package: null`（它把 `null` 当包名校验）；
`pm uninstall --user 0` + `install-existing` 也改不回来（字段原样保留）。
所以 `dev/set-installer.sh hide` 靠 `dev/ClearInstaller.dex`：推到车机后用
`CLASSPATH=… app_process /system/bin ClearInstaller <pkg>`（以 shell 身份）反射调
`IPackageManager.setInstallerPackageName(pkg, null)`，跑完就把临时 dex 删掉。

改完 launcher 必须重拉一次应用列表才能看到变化：

```bash
adb shell am force-stop com.zone.hmi.launcher
adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME
```

注意：

- 系统应用的 installer 原本都是 `null`，只有 `ov.dash`、`ov.soh`、`ov.carcmd`、`pilotview`、`wangyimusic` 是 `com.zone.hmi.appstore`
- `pm set-installer` 只改包管理器记录，**不重装、不动 APK 和签名**
- **`adb install -r` 会把 installer 重置成 null**（只有走 ov.dash 的 `/install` 才带 appstore）
  → 给 `ov.dash` 自己重装包后记得 `dev/set-installer.sh show ov.dash` 补回来
- 拉出来过、又没用处的原生件（`com.android.gallery3d` 等）记得 `hide` 撤回去

## 6. 排查命令

```bash
# 看窗口形态/焦点
adb shell "dumpsys window windows | grep -A6 -E '^  Window #[0-9]+ Window.*pilotview'"
adb shell "dumpsys window displays | grep -E 'mDisplayId=|mCurrentFocus'"

# ov.dash 的前台判定（topWins 是最后一次事件时的无障碍窗口快照）
curl -s http://<车机IP>:8090/json | python3 -c "
import json,sys; d=json.load(sys.stdin)
print(d['fgApp'], d['onDesktop'], d['topAccCnt'], d['topRejCnt'], repr(d['topLastRej']))
print(json.loads(d['topWins'] or '[]'))"

adb logcat -d -s OVDASH:* | grep -E 'a11y ev|display=0|SKIP'
```
