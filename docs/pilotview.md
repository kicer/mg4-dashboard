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

### 2.1 为什么副屏要 `am start --display 1` 两次（已验证）

| | 第 1 次 | 第 2 次 |
|---|---|---|
| am 输出 | `Starting: Intent { cmp=…/.ClusterSR }` | `Warning: Activity not started, its current task has been brought to the front` |
| display 1 的 stack | navi `#6768` 在上（visible=true、mResumedActivity）<br>pilotview `#6769` **在下**（visible=false） | `#6769` 翻到最上，`mResumedActivity = .ClusterSR` |
| 窗口 | 存在，但 `mViewVisibility=0x8`、`mHasSurface=false`、`isReadyForDisplay()=false` | `0x0`、`mHasSurface=true`、ready |
| 焦点 | 还是 navi `DashBoardActivity` | `.ClusterSR` |

第一次 `am start --display 1`：系统**新建了一个 stack（#6769）**，但它在 display 1 上被排在
副屏原来的 navi stack（#6768，cluster 默认页）**下面** → task `visible=false` → Activity 只到
`onCreate`、没 `resume`、surface 也没挂。第二次 `am start` 时 task 已存在，走的是
**“把已有 task 提到前台”**（`am` 那句 Warning 就是证据）→ 才 `onResume` 显示。
logcat 旁证：`CAR.AM : Updating top task to: … ClusterSR, displayId=1, position=1`。

不是 ClusterSR 自己的问题，是副屏的“默认页”常占着最上层的 stack。

试过、**不行**的替代办法（都是想“第一次就把新 stack 放到最上层”）：

| 办法 | 结果 |
|---|---|
| `am stack start 1 -n …/.ClusterSR` | ❌ 这个 Android 11 的 `am stack` 没 `start` 子命令（只有 move-task / positiontask / list / info / remove / resize-docked-stack） |
| `-f 0x10008000`（NEW_TASK\|MULTIPLE_TASK） | ❌ 新 task 建了，但 `mViewVisibility=0x8`、`mHasSurface=false`，焦点仍是 navi |
| `--windowingMode 1`（fullscreen） | ❌ 同上 |
| `--activity-reorder-to-front` | ❌ 同上（REORDER_TO_FRONT 只在 task 已存在时才有意义） |
| `am start -W …; am start …`（用 -W 代替 sleep） | ❌ 第二次虽打印「brought to the front」，task 仍 visible=false —— 得等第一次那份新 stack 落稳 |

根因：display 1 上 navi 的 stack 被系统的 cluster 默认页机制固定在上层，**新 task 的 stack 总是排到它下面**；
启动 flag 只能决定「是否新建 task」，管不了「stack 在 display 上的叠放顺序」。

另外验证过一条直接改栈序的（也要 taskId / stackId）：

```bash
adb shell "am stack move-task <我们的taskId> <navi的stackId> true"
```

把 task 移进 navi 那个 stack 的顶部 → 立刻 resumed / 可见。

**后续只要 task 还在，单次 `am start --display 1` 就够了**（会打印「brought to the front」直接切过去）。
`force-stop` 或重启之后 task 被清掉 → 又有「第一次」→ 还得两次。

```
task 在：单次 am start  → brought to the front → 可见  ✅（实测：先切回 navi，再单发一次，切回来了）
task 不在（force-stop/重启）：单次 am start → 新建 stack 掉下面 → 不可见 ❌ → 要两次
```

**一条命令的做法**（验证过）：

```bash
adb shell "am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR; am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR"
```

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

### 4.1 自己灌数据（已验证：能出车道线）

- 服务：`com.zone.service.pilotkanziservice/.zone3d.datamanager.DataService`，
  action `com.zone.service.pilotview.aidl.DataService`；`onBind` 返回单例 `w1.a`
- 接口：`com.zone.service.pilotview.IDataInterface`
  ```
  setDataBool/Double/Int/String(String src, String key, value)
  registerListener(String, IDataReceive) / unregisterListener
  ```
  `w1.a.g()` 是**发布 → fan-out 给注册过的 listener**：`src` 传**空串**就广播给所有 listener
  （非空只发给同名那个）。kanzi 侧只有在 pilotview 窗口开着时才注册着 listener。
- 事务码（从 Stub `com.zone.service.pilotview.d` 的 packed-switch 表解出，不是猜的）：
  `1 setDataInt / 2 setDataBool / 3 setDataDouble / 4 setDataString / 5 isInitFinished /
   6-7 register/unregisterListener / 8 setMusicInfo`
- 参数顺序：`writeInterfaceToken(com.zone.service.pilotview.IDataInterface)` →
  `writeString(src)` → `writeString(key)` → 值（int/bool 用 writeInt，double 用 writeDouble）
- 键名是**点分路径**，`assets/data.xml` 那棵树，根 `Cluster`。
  kanziservice 自己调用点看到过 `Zone3DService.Media.Title` 这种，车道则是
  `Cluster.PilotView.Lane.*`
- 还有 `IKanziServices`（`Zone3DRenderingService` 给）带同样的 `setData*`，暂未用

ov.dash 里加了调试端点（`src/ov/dash/KanziFeed.java` + `HttpFeed` 的 `/kanzi`）：

```bash
curl "http://<车机IP>:8090/kanzi?k=Cluster.PilotView.Lane.LowLineC0_Left&t=f&v=1.75"
# t: i=int f=double b=bool s=string
```

### 4.2 车模的基础状态是 pilotview 自己读 VHAL 的（行车就有了）

pilotview 的 dex 里有整套 **`android.car` / `CarPropertyManager`**（`VehiclePropertyIds`、
`CarPropertyManager$CarPropertyEventCallback`），`DOOR_POS`、`GEAR`、`HVAC_*` 这些 VHAL 属性
它有回调。实测（用户正常开车时）：

| 车模表现 | 状态 |
|---|---|
| 车门开合 | ✅ 已有（`DOOR_POS`） |
| 车灯（近光等）、转向灯闪烁、刹车灯 | ✅ 已有 |
| 方向盘转角 / 车轮转向 | ✅ 已有 |
| 车道线、雷达、PDC、变道、铺面 | ❌ 全没有 |

也就是说：**车模的「基础状态」是 VHAL 直读的，不用我们喂；缺的是 ADS/智驾那一层**（
`ILANE*` 是空的）。所以 `/kanzi` 灌数据只对「没有数据源的那部分」（车道线、雷达、PDC、变道）
有意义；灌 `Cluster.Car.*` 这类会跟 VHAL 的实时值打架（实测 `CarColor` 灌 1/2 都不变色、
`WheelAngle` 0.5/1.0 都看不出 —— 这两个字段没绑/被覆盖）。

### 4.3.3 「引导线 / 铺面」排查结论（都不通，别再试）

想要「白色车道线 + 中间蓝色引导线（带弧度）」，这个 pilotview.kzb 里**没有对应元素**：

| 字段 | 结果 |
|---|---|
| `CruiseLaneStatus=1`（巡航蓝） | ❌ 无视觉变化（单独 / 带几何参数都试过） |
| `VehiclePavement.ACC_State=1`（蓝色铺面） | ❌ 无视觉变化（含完整组合） |
| `LowLineFuncStatus=2/4`（蓝实/红闪） | ⚠️ 只是把车道线**染色**，不是独立第二条线 |
| `ChangeLane.*` | 只有「变道框 + 斜线」，无颜色、无弧形引导线 |

原因：`Lane` 组的 `LowLineC0~C3` 是**同一条车道线的几何**，`LowLineColor`（白/黄）与
`LowLineFuncStatus`（蓝/红生长闪烁）只是这条线的两种显示态，不能同时各画一条。
独立引导线大概率走 protobuf 那条 native 通道（`LaneInfoStructType`），进程外喂不进去（§9 已查实：本机固件没有 `REnvFusionModel` 的 provider 实现）。

**能用的只有**：车道线（颜色/线型/弧度可配）+ 雷达弧（后/侧）+ 变道框。铺面、独立蓝引导线、旁车车模、刹车灯放弃（刹车灯看 4.3.4）。

### 4.3.4 刹车灯：做不了（字段在这台车没视觉输出）

实车踩刹车，车模尾灯不亮——原厂 pilotview 自己拿不到这个数据。能拿到的信号是
**`EPT_BRK_PDL_DSCRT_INPT_STS`**（light 服务，踩下 0→1，`IBRKLGHTON` 一路是 0 不能用）。
但往车模里灌了三种写法都不亮（0.3s 循环保活，同一循环里 `TurnLeftLight`、`CarHeadlight` 都正常）：

| 写的字段 | 结果 |
|---|---|
| `Cluster.Car.BrakeLight = 1` | ❌ 不亮（绑定在 `main.kzb` 里存在，与 `Cluster.Car.CarHeadlight` 并列） |
| `Car.Interface.BrakeLightState = 1` | ❌ 不亮（这是 shader 真正用的属性） |
| `Cluster.Car.RearFogLight` / `ShowWidthLight` = 1 | ❌ 想当替身，也不亮 |

原因看 `pilotview.kzb` 的刹车灯 shader：亮度是
`LampColor * BrakeLightColor * BrakeLightState * step(0.5, posColor.r)`，
中间的材质属性 `BrakeLightColor` 数据模型碰不到；它默认为 0 的话状态再置 1 也没用。

**对照正常的**：`Cluster.Car.CarHeadlight`（近光）、`TurnLeftLight`（左转向灯闪）、
`TurnBlueLight`（智驾小蓝灯 ❌）—— 这几个是数据模型里确实通的了。

### 4.3.5 旁车车模：没有数据模型入口

`data.xml` 267 个参数里只有自车 `Cluster.Car` 和变道框 `VirtualCarPos`（可当作“旁边有个目标白框”的变通），
**没有任何目标车节点**。`pilotview.kzb` 里的 `Obj_Car_1` / `InstancedRenderer` /
`Pilot_Interface.Object.RendererData_1..N` 那套资源只能由 native（protobuf TrafficParticipant）喂。

实测：`IDataInterface` 只能写 `Cluster.*`，写 `Pilot_Interface.*` 无效（拿同一个雷达弧做对照：
`Cluster.PilotView.Radar.Radar_Back=1` 亮，`Pilot_Interface.RadarOrPDCOrACC.Radar_Back=1` 不亮）。

### 4.3.2 转向灯联动侧雷达

启用 pilot 后，服务端推 `PILOT_DIRCN_IND_LAMP_STS`（实时订阅）：

| 值 | 动作 |
|---|---|
| `1`（左转向） | `Radar_LeftFront=1`、`Radar_LeftBack=1`（左侧红弧） |
| `2`（右转向） | `Radar_RightFront=1`、`Radar_RightBack=1`（右侧红弧） |
| `0`（回正） | 四个侧雷达全复位 0 |

与 4.3.1 的 `Radar_Back` 互不干扰（一个管后、一个管两侧）。同样没有真实距离数据，
只做「打灯常亮」简化版。

### 4.3.1 挂 R 档自动显示后雷达弧

启用 pilot 后，服务端一推 `GEAR`（实时订阅回调），若为 **3（R 档）** 就往 kanzi 写
`Cluster.PilotView.Radar.Radar_Back=1`（红色后雷达弧）；退出 R 写回 0。
没有真实距离数据（QNX 那边有但 Android 拿不到），所以只做「挂 R 常亮」的简化版；
PDC 20 格暂不做（没有距离，满挡是假警报）。

### 4.3 启用后自动画两条白色车道线

设置页「非智驾领航」新增 **车道线** 开关（`pilot.lanes`，默认关，`启用车道线开关`）。
配置变更（设置页保存 / 开机 / 长按）统一走 `PilotView.reload(cfg)` 单一入口：

```
reload: if (!enabled) return;        // disable 时啥都不干
        if (lanes) drawLanes(); else clearLanes();   // 以后新增配置项只在这里加分支
```

开机 boot 与长按 MODE 都是「`am start` 拉起 → 延迟 3s → reload」；设置页保存走
`ACTION_CONFIG → applyConfigLight → reload`，所以关掉「车道线」保存后白线立刻清除。

设置页「车道线颜色」「车道线类型」两个分段控件（`pilot.laneColor` / `pilot.laneType`）：

| 配置 | 值 | 对应 kanzi |
|---|---|---|
| 颜色 | 白 0 / 黄 3 / 蓝 4 | `LowLineColor_Left/Right` |
| 类型 | 实线 2 / 虚线 3 / 双实线 4 | `LowLineType_Left/Right` |

保存后 `reload` 会按新样式重画（验证：蓝+虚线生效）。

开启时灌 §4.1 的「最小基础套餐」（`KanziFeed.set`）：

```
PVState=1；LowLineC0_Left/Right=±1.75；LowLineType=2 白实线；Start/End=0/60
```

即**启用后直接出两条白色车道线**，不用手动 `curl /kanzi`。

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

## 7. 灌数据实验记录

前置：pilotview 全屏开着（`adb shell am start -n com.zone.hmi.pilotview/.Main`），
每个参数一条 `curl ".../kanzi?k=…&t=…&v=…"`。

| # | 目的 | 灌了什么 | 结果 |
|---|---|---|---|
| 1 | 出车道线 | `LowLineC0_Left=1.75` / `LowLineC0_Right=-1.75`（其余 C1~C3=0）、`LowLineType_*=2` 实线、`LowLineColor_*=0` 白、`LowLineFuncStatus_*=1` 蓝生长、`LowLineStart_*=0`、`LowLineEnd_*=60`、`CruiseLaneStatus=1`、`LaneID_Self=1/Left=2/Right=0`、`Cluster.Adas.RoadLane_Pro.Status=1`、`Cluster.PilotView.Common.PVState=1` | ✅ **左右两条车道线出现**（用户确认） |
| 2 | 样式 / 弯道 | `LowLineC1_*=0.03`、`LowLineC2_*=0.0008`（弯）、`LowLineType_*=3` 虚线、`LowLineColor_*=3` 黄、`LowLineFuncStatus_*=0`（先关功能线） | ✅ **弯道 + 黄色虚线**（用户确认） |
| 3 | 功能线 | 左 `LowLineFuncStatus_Left=2`（蓝实）、右 `LowLineFuncStatus_Right=4`（红闪） | ✅ **左蓝实 + 右红闪**（用户确认） |
| 4 | 自车道表态 | `FuncStatus_Self=2`（ACC 高亮）、`FuncStatus_Left/Right=1`（Normal）、`Cluster.Adas.RoadLane_Pro.Status=1` | ❌ **无可见变化**（用户确认：还是第 3 组功能线的效果） |
| 5 | 巡航车道 | `CruiseLaneStatus=1`（Blue）→ `2`（Grey）→ `0`（Off）；`LaneID_Self=1 / Left=2 / Right=3` | ❌ **无可见变化**（1/2/0 都试过，归零测试也没少东西） |
| 6 | 左变道 | `Cluster.Adas.ChangeLane.ChangeRoadType=1`（向左）、`RoadLane_Pro_Status=4`（开始变道）、`RoadLane_L_Status=4`（推荐变道）、`Lane.FuncStatus_Left=4`、`Lane.CruiseLaneStatus=4`、`VirtualCarPos.Visible=1`、`Pos_X=-0.3`、`Pos_Z=0.5`、`Pos_Rotation=0.2`（先把前面无效的 FuncStatus/LowLineFuncStatus 清回 0/1） | ✅ **黄色虚线 + 白色矩形变道引导框**（用户确认） |
| 7 | 整车道铺面 | `Cluster.PilotView.VehiclePavement.ACC_State=1`（0 灰 / 1 蓝）；先把变道那套收回 | ❌ **无变化**（还是两条黄色虚线） |
| 8 | 箭头 / 防加塞 / 路沿 | `Lane.ArrowState=1`（箭头向上移动）、`Lane.Horizonlinetate=1`（防加塞横线）、`Lane.RoadedgeState_Left/Right=1`（路沿蓝色闪烁） | ❌ 无变化 |
| 9 | 复位验证 | 把 1~8 组改过的键全写回 `data.xml` 默认值 → **只剩车模**；再灌最小基础套餐（`PVState=1` + `C0_*=±1.75` + `LowLineType_*=2` + `Color=0` + `Start=0/End=60`）→ **白实线回来** | ✅ 写入和复位都正常（用户确认）；说明 4/5/7/8 那几组没效果不是状态卡死，是那些字段单独不触发视觉 |
| 10 | 视图开关 | 三开关全开（`PVState`/`ClusterPVState`/`ViewPVState`=1）后单试 `ArrowState`、`Horizonlinetate`、`RoadedgeState_*`、`FuncStatus_Self=2`、`RoadLane_Pro.Status=2` | ❌ 仍只有白色车道线 |
| 11 | 雷达 + PDC | `Cluster.PilotView.Radar.RadarBG=1`、`Radar_Front/Back=1`、`Radar_LeftFront/RightFront=2`、`Radar_LeftBack=1`、`Radar_RightBack=2`；`Cluster.PilotView.PDC.PDCStatus_0..19=9`（20 格满挡）；先把第 8/10 组无效的收掉 | ✅ **前后雷达弧 + 红黄色块出现了**（用户确认） |
| 12 | 车模灯/车轮/车门 | `Cluster.Car.BrakeLight=1`、`TurnLeftLight=1`、`TurnBlueLight=1`、`CarHeadlight=1`、`WheelAngle=0.5→1.0`、`DoorLFstate=30`、`CarColor=1→2`（蓝→黑）；先清掉雷达/PDC | ⚠️ **部分生效**：左转向灯闪烁 ✅、左前门打开 ✅、近光灯 ✅、**刹车灯 ✅**（后面才看到）；智驾小蓝灯 ❌、车漆 ❌（仍白）、车轮角度 ❌ |
| 13 | 实测行车 | 用户正常开车观察：车门/车灯/转向灯闪烁/刹车灯/车轮转角 都有反应；车道线、雷达、PDC 全没有 | ✅ 基础状态走 VHAL，缺的是 ADS 层（见 4.2） |
| 14 | 车速/挡位/驾驶模式 | `Cluster.SpeedValue=88`、`Cluster.Vehicle.VehicleSpeed=66`、`Cluster.Vehicle.VehicleGear=2`（D）、`Cluster.DriveMode=2`（运动） | ⚠️ `DriveMode=2` **背景变红** ✅；车速/挡位 ❌ 没看到（可能在副屏 view） |
| 15 | 驾驶模式其它值 / 夜景 | `Cluster.DriveMode=4`（节能）、`Cluster.DayNightMode=1`（黑夜主题） | ✅ `DayNightMode=1` **黑夜模式（黑底）**、=0 回白天；`DriveMode=2` 背景**红**、`DriveMode=4` 背景**绿** |
| 16 | 高配→低配 | `Cluster.CarConfgStatus=0`（0 低配 / 1 高配）；`DriveMode=1`（标准） | ✅ 标准模式背景微蓝；`CarConfgStatus=0` 后**车道线还在**（低配不影响车道线显示） |
| 17 | 副屏 ClusterSR | `adb shell am start --display 1 -n com.zone.hmi.pilotview/.ClusterSR` **要执行两次**才会从地图模式切到导航模式；切过来后 `mCurrentFocus` = `.ClusterSR`（1280×768）。灌 `ClusterPVState=1` + 白实线基础套餐 + `SpeedValue=88/VehicleSpeed=66/VehicleGear=2(D)` | ✅ **副屏也出现白色车道线**（用户确认）→ 主屏/副屏共用同一个 kanzi 数据模型；车速/挡位 **没出现**：副屏仪表数字是原厂 QNX 那层叠的，Android/kanzi 只画 3D，`SpeedValue/VehicleGear` 灌不出数字 |
| 18 | 副屏：功能线 + 雷达 PDC | 把主屏验过的挪到副屏：`LowLineFuncStatus_Left=2` / `_Right=4`、`Radar_*`、`PDCStatus_0..19=9` | ✅ 副屏同样出现（雷达弧 + PDC 20 格 + 红闪/蓝实功能线），**主屏也一样**。注意：`LowLineFuncStatus_Left=2 / _Right=4` 画出来是**右蓝实、左红闪** —— 左右是反的（屏幕看过去 vs 车体坐标） |
| 19 | 左右对调验证 | `LowLineFuncStatus_Left=4`（红闪）/ `Right=2`（蓝实）对调 | ✅ 变成**左蓝实、右红闪** → 证实 `*_Left` 参数画在屏幕右侧（左右是反的） |
| 20 | 副屏：黄色虚线 + 变道框 | `LowLineType=3`（虚）+`Color=3`（黄）+`C1=0.03/C2=0.0008`（弯）；`ChangeLane.ChangeRoadType=1`、`RoadLane_Pro_Status=4`、`RoadLane_L_Status=4`、`FuncStatus_Left=4`、`CruiseLaneStatus=4`、`VirtualCarPos.Visible=1 / Pos_X=-0.3 / Pos_Z=0.5 / Pos_Rotation=0.2`；先清雷达 PDC 功能线 | ✅ 副屏同样出**黄色虚线（带弯）+ 变道框**（用户确认） |

## 8. 副屏模式切换（QNX / 地图 / pilot）调研

### 8.1 按键与三种模式

- 方向盘 MODE 键 = `KEYCODE_SW_R_MODE`（`/vendor/etc/Keycode_Config.json`：hw=13、app=515、`keycode_system=-1`、`long_system=-1`）
- 该键被 QNX 独占：midwareservice 的 `HardkeyExtPolicy` 早退
  `if (type == 2 && mode == 2) return;`（短按），`if (type == 1 && mode == 3) return;`（QNX 长按）
  （见 `技术笔记.md` 2026-12-12 那条）
- 模式循环：默认 QNX 原厂仪表 → 短按 → **地图模式**（display 1 前台 = `com.zone.hmi.navi/.dashboard.activity.DashBoardActivity`）
  → 智驾版再按 → **pilot 模式**（`com.zone.hmi.pilotview/.ClusterSR`）

### 8.2 走过的三条路（都不通）

#### A. ScreenPolicyService 的 AIDL ❌

`com.zone.service.systemserver/.screenpolicy.ScreenPolicyService`（action `com.zone.servicesystemserver.screenpolicy.start`）
的 binder 接口是 `com.zone.api.screenpolicy.ISceneManager`（在 `/system/framework/zone.system.jar`，APK 在
`/vendor/app/ZoneSystemServer/ZoneSystemServer.apk`）。**全部方法**：

```
getSceneState(int,int)   getTopSceneInfo(int)   getLastSceneInfo(int)   getSceneWindowList(int)
getWindowTitle(int)      getWindowType(int)     checkSceneCanShow(int,int)
add/removeSceneStateListener   add/removeWindowChangeListener   add/removeWindowCoveredListener
```

全是「场景/窗口的查询与监听」，**没有任何设置模式的方法**；`ScreenPolicyServiceImpl` 里也只有
`mCurrentSceneMap` / RemoteCallback 这些监视用的东西。同 APK 还有 `DisplaySceneMonitorService`
（`ISceneMonitorBinder`：onConnectChange/onFocusChanged/onWindowsChanged）→ 同样只是监听。

**→ `技术笔记.md` 里“想切副屏模式，正确做法是直接调 ScreenPolicyService 的 AIDL”这句是当时的猜测，已证伪。**

#### B. MultiDisplay 消息通道 ❌

- HIDL 服务 `com.zone.service.multidisplay-V1_0`；客户端类 `com.zone.api.multidisplay.MultiDisplay`
  在 `/system/framework/com.zone.api.middleframework.jar`
- API：`getInstance(Context)`、`sendMessage(int type, String json):boolean`、`sendMessage(int,String,int)`、
  `subscribeMessage(MultiDisplayListener, ArrayList<Integer>)`、`unsubscribeMessage`
- pilotview 的 `f0/c`（MultiDisplayManager 单例）里三个消息号：**2013 / 2014 / 2017**
  - `l()` → `sendMessage(2013, "-")` = queryViewType
  - `k(int request)` → **pilotViewRequest**：`sendMessage(2017, {"request": N})`；
    只被 `ServiceHelper.onDied`、`ClusterSR.onDestroy` 调用，**传的都是 1**
  - 收 2014 → JSON 有 `view`、`isSetting` 两个字段（`ClusterActivityManager` 打日志）
- 实测（当天临时加过 `/mdmsg` 调试端点，验证完已删）：
  - `sendMessage` **第一次会返回 false**（HIDL 异步 connect 还没好）→ 要重试（250ms×8 才稳定 true）
  - `2013 "-"` → `MultiDisplay: onMessageReceived : message id = 2013`，通
  - `2017 {"request":0}` / `{"request":1}` → `MultiDisplay: invoke(2017, …)…Success`，**但没有任何反应**：
    副屏还是 navi，logcat 里没有 pilotViewRequest / ClusterActivityManager 的任何动静
  - 查订阅者：kanziservice 的 subscribeMessage 清单只 `add(2014)` + `add(2018)`（`u1/g.<init>`）；
    ZoneSystemServer 只订阅 `3994` → **2017 在这台车没人订阅**（大概是智驾版才有的那个组件）

#### C. QNX 侧数据键 ❌

QNX 日志里 `datamanagerservice` 有 key **`Account_Cluster_ViewMode`**
（`getInt: key[Account_Cluster_ViewMode]`、`__getFromCurAccount`；观察值 1），`zone_clustermidware` 的
`data_manager_adapter.cpp` 读它；还有 `pv_logic.cpp: PilotLogic`。
**Android 侧所有 apk / framework jar grep 不到这个字符串** → 写入方在 QNX 域，Android 摸不到。

### 8.3 结论

| 路 | 结果 |
|---|---|
| ScreenPolicyService（ISceneManager） | ❌ 没有切模式的 API |
| MultiDisplay 2017 `pilotViewRequest` | ❌ 能发出去，但全场没人订阅（无智驾版） |
| QNX `Account_Cluster_ViewMode` | ❌ Android 侧无写入方 |
| **长按 MODE（middleware 的 (type=1, mode=2) 漏判）→ 自己拉起 ClusterSR** | ← 只剩这条，**未验证**（要先把 keycode 515 注册上） |

拉起副屏的两种手法见 §2.1（`am start --display 1` 两次，或 `am stack move-task <taskId> <naviStackId> true`）。

## 9. protobuf / ASF（SOA）发布通道：本机固件没有 provider 实现

动机：想要「独立蓝色引导线 / 铺面」这种 kanzi 数据模型里没有的东西，先试能不能自己往智驾域那套
someip/protobuf 通道（`REnvFusionModel.TrafficRoad`）灌。结论：**发布不了，不是权限/角色问题，
是本机固件压根没装这个服务的 provider 侧二进制**。下面每条都能复现。

### 9.1 已确认（可复现）

1. `com.zone.api.soa`（ASF 2.4.35.4）在普通 app 里能跑通：`Runtime.Init()` → `ServiceNode("ovdashprobe")`
   → `StartService()` 返回 `EC_SUCCESS`；`CreatePublisher(TrafficRoad 通道)` 也返回对象。
   对应调试端点 `/soa`（探针代码 `src/ov/dash/SoaProbe.java` 在 soa-probe 分支，未合入 master），
   manifest 里必须有 `<uses-library android:name="com.zone.api.soa" android:required="false"/>`。
2. 通道名不是猜的：反射 `com.zone.api.asf.renvfusionmodel.trafficroad.TrafficRoad` 的常量
   `CHANNEL_RENVFUSIONMODEL_TRAFFIC_ROAD_NOTIFIER_1` →
   `REnvFusionModel|Instance:1|TrafficRoad|REnvFusionModel_SC_ICM_IVI/REnvFusionModel_SC_ICM_IVIRootSwc/RP_REnvFusionModel_1`
3. `Publish()` 返回 `EC_FAILED`。soa.jar 里的错误码表：`EC_SUCCESS / EC_FAILED / EC_INVALID_DATA /
   EC_NOT_SUPPORT / EC_NO_RESPONSE / EC_PERMISSION_DENIED / EC_SERVER_NOT_AVAILABALE / EC_TIME_OUT`
   → 拿到的**不是** `EC_PERMISSION_DENIED`，所以不是权限/角色被拒。
4. ASF 自己的日志（`/mnt/vendor/logdata/sovp/someip/<包名>/log_0000.log`，adb shell 可读）在
   建 Publisher 时就报了缺件：

```
W/ASFI: [ServiceCommon]Unable to find plugin path from either enviromental path: /vendor/lib64/librenvfusionmodel_provider.so or built-in path: /usr/lib64/librenvfusionmodel_provider.so
E/ASFI: [ServicePluginManager]Unable to dlopen plugin library: librenvfusionmodel_provider.so, error: dlopen failed: library "librenvfusionmodel_provider.so" not found
```

5. 插件数与配置表一一对应：`/vendor/lib64` 里 `*_provider.so` **25 个**、`*_consumer.so` **61 个**；
   `/vendor/etc/sovp/com_binding_info.json` 111 条绑定里正好 **25 条 Provider**。
   `REnvFusionModel` 只有 Consumer 条目、只有 `librenvfusionmodel_consumer.so`。
6. `/vendor/etc/sovp/com_application.json`（someipd 实例表，91 条）里服务号 12335（REnvFusionModel）
   **只有 `Consumer_ServiceID_12335_InstanceID_1`**，没 Provider 实例
   （对照：4196 CountdownService 两条都有）。
7. 持有 Provider 角色的是系统 app **`com.zone.service.soaservice`**（pid 4336 一直在），它用 `PP_`
   specifier 在发 NavigationInfo / SDMapToHDService / InfoUpdateFromICM / VideoFileService …
   → 这就是「provider 侧在本机是通的」的现成对照。

### 9.2 换失败方式的对照实验（会让 ov.dash 崩）

拿一个**本机确实装了 provider 插件**的服务试（CountdownService，服务号 4196，
`CHANNEL_COUNTDOWNSERVICE_COUNTDOWN_TIMER_1`）→ `CreatePublisher` 直接 **SIGABRT**：

```
#01 libsovp-ap-ara_core.so        sovpap::core::Abort(char const*)
#02..#08 libcountdownservice_provider.so
#09 libsovp_asf.so                zone::sovp::asf::PublisherBase::PublisherBase(...)
#10..    ov.dash.SoaProbe.run
```

原因在 ASF 日志里：Java 侧常量的 specifier 是**消费侧** `RP_`，skeleton 表里登记的是提供侧 `PP_`，
resolve 不到就 abort：

```
I/ASFI: [ServicePluginBase]Creating Service: CountdownService|Instance:1|CountdownTimer|CountdownService_SC_ICM/.../RP_CountdownService_1
I/ASFP: [CountdownServiceSkeletonPlugin]RunTime Inited
I/CMcom: [Runtime]MapPortToInstance:36: Add global data information. (ServiceID:0x1064,...,instance_specifier:CountdownService_SP_ICM/.../PP_CountdownService_1).
E/CMcom: [Runtime]ResolveInstanceIDs:357: skeleton::ResolveInstanceIDs: instance specifier for ServiceInstanceMap( CountdownService_SC_ICM/.../RP_CountdownService_1).
```

（崩溃栈寄存器里残留的字符串也是 `...pecifier...`。）

### 9.3 已排除

| 猜测 | 为什么排除 |
|---|---|
| 角色/权限被拒 | 有专用 `EC_PERMISSION_DENIED`，拿到的是 `EC_FAILED` |
| per-app / per-UID 绑定覆盖 | `com_binding_info.json` 没有包名/UID 字段，`com_application.json` 也是全局角色表 |
| 通道名写错 / 缺前缀 | 常量原样反射，`CreatePublisher` 返回对象，ASF 日志里通道串完整合法 |
| 探针姿势问题 | 对照组的失败点落在 provider 插件 dlopen 与 specifier resolve，与 TrafficRoad 的 EC_FAILED 各自对应，链条自洽 |

没排除但不影响结论：`sovp_socket` 的 avc denied（permissive 放行）、`SO_PEERCRED`/UID 校验、对端 Listener 在不在。

### 9.4 结论

- **本机固件缺 `REnvFusionModel` 的 provider 实现**（`librenvfusionmodel_provider.so` 没装，绑定表/实例表里
  也没有它的 Provider 条目）→ 任意外部进程都发布不了 TrafficRoad。要绕过除非有 root 改 `/vendor`
  （我们只有 `uid=2000 shell`），或厂商补 provider 插件。
- 独立蓝色引导线 / 铺面**只能**走 kanzi 数据模型（§4.3.3 那套），protobuf 这路不必再试。
- `/soa` 探针保留在 **soa-probe 分支**，加了护栏：`SoaProbe.PROVIDER_SVC` 列了那 25 个有 `_provider.so` 的服务，
  命中就直接返回 `refuse:` 而不建 Publisher（实测 Countdown 通道 → 软拒绝，进程不崩）。
  重新验证用：`/soa?op=pub`（默认 TrafficRoad）。
