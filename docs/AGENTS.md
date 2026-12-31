# ov.dash 速查（给 AI / 新接手的人）

MG4 车机上的「悬浮仪表盘」：一个 Android app，在车机中控（display 0）和仪表（display 1）
上各挂一个全屏 WebView，页面全在 `assets/` 里。**改页面 = 改 HTML/JS**，不动 Java。

> 目录：`assets/` 页面与前端库 · `src/ov/dash/` Java 代码，用户问题以本文件和 assets 代码为准。

## 1. assets/ 里有什么

| 文件 | 是什么 | 谁在用 |
|---|---|---|
| `ui-main.html` | **主屏页面**（中控）。canvas 自绘，设计坐标 1280×660，`fitCanvas()` 按视口等比缩放 | display 0 |
| `ui-cluster.html` | **副屏/仪表页面**。设计尺寸 1139×684，上下各 67px 是 QNX 边栏、右侧有信息栏，内容压在 y:70~615、x:60~900 安全区 | display 1 |
| `acts.js` | 快捷动作库 `window.ACT`（见下） | ui-main |
| `pet.js` | 桌面宠物（2D 线条脸 + 可选 Live2D）`window.Pet` | ui-main |
| `voice.js` | 语音/播报封装 `window.VOICE`（carcmd 8091） | 页面 |
| `index.html` | 手机控制台页面（浏览器开 `http://<车机IP>:8090/`），不是车机页面 | 手机 |
| `ui-settings.html` | **设置页**（是 APK 里的 assets，跑在 `Main` 里的 WebView）。不可修改（改它必须重装 APK）；**操作/文案见 `docs/设置页.md`** | 设置页 |
| `keys.txt` | `/json` 的字段分组表，格式 `KEY|组名`（一行一个，496 行） | 控制台/设置页 |
| `qrcode.js` | 本地二维码生成（不联网） | 设置页/控制台 |
| `dididi.ogg` | R 档车外提示音 | 页面 |
| `pet.png` | 默认宠物底图（用户可在 Download 放同名替换） | pet.js |

**页面加载位置**：`Android/media/ov.dash/`（运行时生效目录）。APK 升级时按 `versionName` 与
`.asset-ver` 比对，**不一致就用 APK 里的 assets 整体重刷**（所以手改会在升级时被覆盖）。
`Download/ov.dash/` 是用户改稿区。

## 1.5 三份「页面/主题」别搞混

| 名字 | 在哪 | 是什么 |
|---|---|---|
| **系统默认** | `Android/media/ov.dash/`（= APK assets 同步下来的那份） | 跟 APK 版本走的官方页面，**改页面的骨架从这里来**（快照 = `ovdash-src/assets/` 同名文件） |
| **我的修改** | `Download/ov.dash/`（`ui-main.html` / `ui-cluster.html` …） | 用户自己改的稿；APK 升级不会覆盖它 |
| **主题** | `Download/ov.dash/themes/<id>/`（+ `manifest.json`） | 许愿树生成的；写完把 `config.theme=<id>`、两屏 `screens[].html` 指过去、`POST /reload` 就生效，App「扩展→主题」里能直接看到 |

> **改页面的规矩**：一律以**当前版本的官方 UI**（`ovdash-src/assets/` 里同名文件 = 车机 media 那份）为骨架，
> 在上面做最小改动，**不要从 0 重写**。要交付就写进本轮 `out/`（见许愿树侧约定）。
> 页面整体结构/函数定位看 `docs/页面结构.md`。

## 2. 页面 ↔ Java 的桥

页面（ui-main / ui-cluster）拿到的 `window.dash`：

| 方法 | 作用 |
|---|---|
| `dash.run(form, quiet)` | 执行控制指令（form 就是 `/run` 的那套参数，见 §4）。`quiet=true` 不播点击音 |
| `dash.setJoystickConsume(on)` | 页面接管方向键（摇杆）消费还是透传 |
| `dash.listFiles(path)` | 列 Download / 数据目录 / U 盘（只允许白名单根，`[]` = 空/越界） |
| `dash.uiconfig(schemaJson)` | 页面登记自定义配置卡片，返回当前生效值 |

**数据与事件（Java → 页面）**：

- `window.onData(d)`：每 `cfg.refresh` 毫秒（默认 1000）推一次，内容 = `/json` 的全量字段（500+）。
  页面必须自己判空取值，例：`d.SPEED`、`d.BMS_SOC_PERCENT`、`d.RANGE`、`d.GEAR`、
  `d.PILOT_STEERING_ANGLE`、`d.IAUTOHOLDSYSSTS`、`d.MASTER_LIGHT_MODE`、
  `d.WINDOW_WIPER_SENSITIVITY`、`d.IPK_TRIPMETER_TRIP1`、`d.l2d`、`d.l2dScale`、`d.dark`…
  - `GEAR` 是顺序编码：P=2 R=3 N=4 D=5
  - 驻车看 `IAUTOHOLDSYSSTS`（`AUTOHOLD` 只是功能开关，P 档恒为 1）
- `window.onEvent(e)`：立即事件，**只推给主屏**。目前 `type` 有 `gear`(e.gear) / `hold`(e.on) /
  `turn`(e.dir 1 左 2 右) / `door`(e.mask 位 0..3) 。加事件 = Java 推新 type + 页面注册 handler。

**设置页 (`ui-settings.html`) 的 `window.dash` 是另一套（`Main.java` 的 Bridge）**，常用：
`info()` 车机信息+配置、`save(json, full)` 保存配置（full=重建 WebView）、
`files(acceptCsv, baseDir, maxDepth)` 选文件、`displays()`、`isDark()`、`themeList()`、
`run(form)`、`uiconfigAll()/uiconfigSet(page,json)`、`live2dSet(path)`、`trips(...)`、
`setAdb`/`checkUpdate`/`installCarCmd`/`live2dStatus`/`moreAppStatus`…

## 3. 前端库的接口

```js
ACT.fire('wiper', 1)        // 触发 REG.wiper 的第 1 项（ACT.reg 可查）
ACT.bar('wiper', '#box')    // 在容器里生成按钮组
ACT.mark(key, idx)          // 高亮当前档
ACT.reg                     // 所有动作定义：d/act/a/nav/opt/cmd/tgt/label
```
`acts.js` 的 REG 里每项：`d` display、`act`/`a` 启动的 intent、`nav` 找不到时的点文字路径、
`opt` 按钮文案、`cmd` carcmd 语义指令（与 opt 同序，优先走语义注入）、`tgt` 真实点击目标
（`@c_tab_indicator_item_text#0` 这种是 view-id，写设置项时常用）、`aidl` 直写名。

```js
Pet.init({W,H,homeX,homeY})  Pet.data(d)  Pet.draw(ctx,dt)
Pet.touchStart(p) Pet.touchMove(p) Pet.touchEnd()  Pet.fit(s)
Pet.focus   // 专注模式（ui-main 的 draw 里判断）    Pet.on  // Live2D 接管中，2D 不画
```

```js
VOICE.say(text)          // 车机 TTS 播报（即发即忘）
VOICE.sayStop()
VOICE.synth(text, file, cb)   // 合成到 voice/<file>.wav 并播
VOICE.ping(cb)           // carcmd 在不在
VOICE.hornPlay(path, loop, cb) / VOICE.hornStop()   // 车外喇叭（U 盘音频）
VOICE.voiceOn(fn) / VOICE.voiceOff(fn)   // 订阅语音事件（fn({seq,ts,tag,text,verdict,domain,semantic})）
VOICE.start() / VOICE.state()            // 开 SSE 长连接（幂等）/ 1=已连
```

## 4. HTTP 接口（`http://<车机IP>:8090`，本机 127.0.0.1 也可）

**只读（GET）**：`/health`（`{ok,ver,ip,adb,perm,trip}`）· `/json[?keys=A,B]`（全量车辆数据）·
`/carcmd`（车控组件 `{installed,version,running}`）· `/trips?page=&size=` · `/trips/<id>` ·
`/stats?days=` · `/config`（当前 config.json）· `/db`（行程库）· `/log`（内存日志下载）·
`/apps`（已装应用）。根路径 `/` 是手机控制台页面。

**控制（POST/GET）**：
- `POST /run`（form）：`cmd`+`value`（CarCmd 语义指令）｜`k`+`v`（AIDL 直写）｜`t`+`x`+`a`+`nav`（无障碍点 UI）。
  返回 `{ok,via,reply,ms}`；**没装 CarCmd 会自动回退**，控制照样可用
- `POST /reload`：广播 `ov.dash.reload` → 重读 `config.json` + 重建页面（外部工具改完文件调它生效）
- `GET /act?t=<文字>&x=&a=&nav=`（按文字点 UI）· `GET /wallpaper?dir=next|prev|code=09` ·
  `GET /aidlset?k=&v=` · `GET /kanzi?k=&t=&v=`（调试灌值）
- `POST /install`：上传 APK 交给内置 adb 安装

**文件** `GET/POST /files/{list|get|put|mkdir|del}`，参数 `path`（目录/文件）、`name`（put/mkdir 的文件名），
`put` 的 body 就是文件内容。可在车机任意可写路径操作（工具/SDK 用它写页面、主题、live2d）。

**注意**：8090 是**单线程串行**的，语音长连接（SSE）在 carcmd 8091。

## 5. carcmd（`127.0.0.1:8091`，独立 app，选装）

| 接口 | 说明 |
|---|---|
| `GET /ping` | `{ok,service:"carcmd",bizReady}` |
| `GET /run?cmd=xxx[&value=n]` | 文本指令，阻塞返回车机应答 |
| `GET /voice/stream` | **SSE**：每说完一句推 `{seq,ts,tag,text,verdict,domain,semantic}` |
| `GET /say?text=xxx[&stop=1][&speaking=1]` | TTS 播报 / 停 / 查是否在说 |
| `GET /synth?text=&file=&play=1` | 合成 wav 到 `voice/<file>.wav` |
| `GET /voice?on=1` | 打开语音监听（听 SSE 前先调） |
| `GET /cv?play=<绝对路径>[&loop=1]` / `?stop=1` | 车外喇叭播 U 盘音频 |

指令库 `assets/commands_extra.json`（carcmd 自己的 assets，88 条，分析 /json 的**实测**后才有）。

## 6. 配置 `config.json`（`Android/media/ov.dash/config.json`，设置页改）

常用字段：`refresh`（数据推送间隔 ms）· `screens[]`（`display`/`html`/`name`/`height`/`enabled`）·
`live2d`（model3.json 绝对路径，空=内置 2D 宠物）· `l2dScale` · `theme`（`default`/`_mine`/主题 id）·
`httpEnabled`/`httpPort`(8090) · `tripEnabled`/`tripStorage`(internal|usb)/`tripRetainDays` ·
`adbBoot` · `mediaCenterReset` · `carlinkReset` · `steerEnabled`/`steerKeys` ·
`overlayClickable` · `market`（线上清单基址）。

- **主题**：`Download/ov.dash/themes/<id>/` 里放 `manifest.json`（`id/name/ver/desc/screens.main|cluster/preview`）+ 页面文件；
  `config.theme` 记选中的 id，两屏的 `screens[].html` 指向主题文件。
  主题目录里缺的 `.js` 会自动回落到 media 目录里的官方版（own 有就用 own）。
- **Live2D**：`Download/ov.dash/live2d/model/<名字>/xxx.model3.json`，`config.live2d` 填绝对路径。

## 7. 写页面/改代码的硬约束

- 车机 WebView ≈ **Chrome 80**（Android 11）：别用 ES module、`?.`、`??`、顶层 await、
  `inset:` 简写、flex 的 `gap`（用 margin 代替）
- `ui-main.html` 必须保留 `window.onData` / `window.onEvent`，以及动态注入
  `acts.js / pet.js / voice.js` 的那段 `<script>`（`document.write('<script src="acts.js?v=…">')`）
- 页面坐标是设计尺寸 + `fitCanvas()` 缩放（主屏 1280×660，副屏 1139×684），别写死视口
- 改页面：以当前官方版为骨架（`ovdash-src/assets/` = 车机 `Android/media/ov.dash/` 那份），不要从 0 重写；
  `assets/` 是 APK 自带默认版，线上生效的是 `Android/media/ov.dash/` 那份
- 只改需要改的东西；HTML 结构闭合；不要引入外部 CDN（车机可能没网）
- 版本号在 `AndroidManifest.xml`（`versionName` 变了才会触发页面重新同步）；构建 `./build.sh`
