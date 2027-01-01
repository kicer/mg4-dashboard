# ov.dash HTTP 接口（8090）

ov.dash 内置 HTTP 服务，默认监听 `0.0.0.0:8090`（端口可在设置页「接口 › 服务(HTTP)」改；服务也可整体关闭）。
同一 WiFi 的手机可直接访问（设置页有二维码）；页面自身的动作/配置已改走 `dash` 桥，不依赖此 HTTP。

> 通用约定：支持 CORS（`Access-Control-Allow-Origin: *`）；参数一律走 query string，POST 用表单或 JSON。

## 接口总览

| 方法 | 路径 | 功能 |
|---|---|---|
| GET | `/` | 手机控制台页面（index.html） |
| GET | `/keys.txt` | 字段分类表（控制台按它分组显示） |
| GET | `/json` | 当前实时数据（全部车辆信号） |
| GET | `/trips` | 行程记录分页 |
| GET | `/trips/{id}` | 单段行程汇总 + 曲线采样 |
| GET | `/stats` | 按日聚合统计 |
| GET | `/act` | 无障碍通用动作（点文字/启动应用） |
| GET | `/aidlset` | AIDL 直写设置（k/v） |
| GET | `/config` | 读取运行配置 config.json |
| GET | `/db` | 下载行程数据库 |
| GET | `/log` | 下载调试日志（订阅推送 + 页面事件，内存环形） |
| GET | `/kanzi` | 调试：往 kanziservice 的 kanzi 数据模型灌值 |
| GET | `/health` | 运行健康状态 |
| GET | `/carcmd` | CarCmd 车控组件状态 |
| GET | `/grantlog` | 最近一次安装后自动补权限的结果 |
| GET | `/appperms` | 某个包申请的权限及当前状态（只读） |
| GET/POST | `/files/{op}` | 本地文件浏览/上传/下载/删除/建目录 |
| POST | `/run` | 统一控制命令入口 |
| POST | `/install` | 上传 APK 并交给内置 adb 安装 |
| POST | `/reload` | 广播 `ov.dash.reload`：重读 config.json + 重建页面（外部工具改完文件后调它生效） |

## 各接口说明

### GET `/`

返回手机控制台 HTML。控制台自身通过下面这些接口取数，页面里都是相对路径。

### GET `/keys.txt`

返回 `assets/keys.txt`（字段 key 分组表），`text/plain`。

### GET `/json`

返回当前实时车辆数据 JSON（全部字段，约 500+）。

| 参数 | 说明 |
|---|---|
| `keys` | 可选，逗号分隔的字段名列表，只返回这些字段 |

### GET `/trips`

行程记录分页列表。

| 参数 | 说明 |
|---|---|
| `page` | 页码，从 1 开始（默认 1） |
| `size` | 每页条数（默认 20） |

返回 `{"total":n,"rows":[...]}`。

### GET `/trips/{id}`

单段行程详情 + 按步长采样的曲线点。

| 参数 | 说明 |
|---|---|
| `step` | 采样步长（默认 5） |

### GET `/stats`

按日聚合的行程统计。

| 参数 | 说明 |
|---|---|
| `days` | 统计最近多少天（默认 30） |

### GET `/act`

无障碍通用动作：按文字点击目标，找不到可先启动应用再点。

| 参数 | 说明 |
|---|---|
| `t` | 目标文字（必填） |
| `x` | 可选，先启动的包名/组件 |
| `a` | 可选，动作（配合 `x`） |
| `nav` | 可选，导航意图（找不到目标时先导航） |

返回 `{"ok":true}`（结果以 onData 推送为准）。

### GET `/aidlset`

走 AIDL 直写，比点设置页 UI 快。

| 参数 | 说明 |
|---|---|
| `k` | 设置项 key |
| `v` | 设置值 |

返回 `{"ok":true}`。

### GET `/config`

返回 `config.json` 原文。文件不存在时返回 `404 {}`。

### GET `/db`

下载行程数据库文件。

### GET `/kanzi`

调试用：往 kanziservice 的 kanzi 数据模型灌一个值（`KanziFeed.java`，绑
`com.zone.service.pilotview.aidl.DataService` → `IDataInterface.setData*`）。

参数：`k`=键（点分路径，如 `Cluster.PilotView.Lane.LowLineC0_Left`）、
`t`=`i` int / `f` double / `b` bool / `s` string、`v`=值。

```bash
curl "http://<车机IP>:8090/kanzi?k=Cluster.PilotView.Lane.LowLineC0_Left&t=f&v=1.75"
# {"ok":true}
```

键名与可灌的项（车道线、变道、雷达、PDC、车模灯光…）见 `16-pilotview/ZonePilotView-分析.md`。
前提：pilotview 窗口开着，kanzi 侧 listener 才注册着。

### GET `/log`

下载调试日志（`text/plain`，带 `Content-Disposition: attachment`，无参数）。
内容为内存环形 5000 条，**不落盘**，服务重启即清：

```
12-22 09:27:51.882 P GEAR=5
12-22 09:27:51.884 E d0 {type:"gear",gear:5}
```

`P` = 服务端订阅推送（flag=值），`E` = 推给页面的页面事件（display + js 原文）。
两行时间差就是端到端时延。详见 `事件通道.md`。

### GET `/health`

运行状态汇总：

```json
{"ok":true,"ts":...,"ver":"2.1.2","ip":"192.168.x.x","adb":true,"perm":true,"trip":true}
```

| 字段 | 说明 |
|---|---|
| `adb` | adbd 是否可达（升级/装包依赖） |
| `perm` | 无障碍/通知等权限是否就绪 |
| `trip` | 行程库是否可用 |

### GET `/carcmd`

CarCmd 车控组件状态。

```json
{"installed":true,"version":"1.0.5","running":true}
```

### `/files/{op}`

文件浏览：`op` 为 `list` / `get` / `put` / `mkdir` / `del`。

| op | 方法 | 参数 | 说明 |
|---|---|---|---|
| `list` | GET | `path` | 列目录；传的是文件则返回其信息 |
| `get` | GET | `path` | 下载文件 |
| `put` | POST | `path`（目标目录）、`name`（文件名） | 上传文件，body 为文件内容 |
| `mkdir` | POST | `path`、`name` | 新建目录 |
| `del` | POST | `path` | 删除文件/目录 |

### POST `/run`

统一控制命令入口（页面快捷按钮已改走 `dash.run` 桥，此路由保留给手机控制台/curl 调试）。

`Content-Type: application/x-www-form-urlencoded`

| 参数 | 说明 |
|---|---|
| `cmd` | 控制指令文本（CarCmd 语义），优先走 carcmd |
| `value` | 可选数值（如遮阳帘百分比） |
| `k` / `v` | 回退：AIDL 直写（k=key, v=value） |
| `t` / `x` / `a` / `nav` | 回退：无障碍动作（同 `/act`） |
| `installer` | 固定语义：给该包设 appstore渠道（桌面显示图标） |
| `grant` | 固定语义：按该包自己申请的权限逐项补（结果同 `/grantlog` 的格式） |

返回统一 JSON：

```json
{"ok":true,"via":"carcmd","reply":"好的","ms":365}
```

- `via`：执行通道（`carcmd` / `act` / `aidl`）
- carcmd 不在/失败时自动回退 `act` / `aidl`

### GET `/appperms?pkg=<包名>`

只读：列这个包申请的权限和当前状态（不跑命令、不靠 adb），控制台应用管理里的「权限」按钮用。

```json
{"ok":true,"pkg":"com.mg4.settings","label":"车机设置","items":[
  {"n":"ACCESS_FINE_LOCATION","s":"granted","l":"位置信息"},
  {"n":"SYSTEM_ALERT_WINDOW","s":"denied"},
  {"n":"DEVICE_POWER","s":"unsupported"},
  {"n":"INTERNET","s":"auto"}]}
```

- `s`：`granted` 已授权 / `denied` 未授权 / `auto` 安装即得（normal 类）/ `unsupported` 系统签名类，补不了
- 已按未授权 → 补不了 → 已授权 → 安装即得的顺序返回，前端不再排
- `l`：系统的中文权限名，取不到就不带这个字段
- 控制台里清单底部有「一键补齐」（`denied` 的项数），点下去走 `POST /run` 的 `grant=<包名>`，补完重拉一次清单

### POST `/install`

上传 APK 并交给内置 adb 安装（自升级用）。

- body：APK 裸二进制，或 multipart
- 大小上限 512MB
- query `name`：可选文件名（默认 `upload.apk`，只收 `.apk`）
- query `icon`：`1`（默认）= 带 `-i` 渠道安装（桌面显示图标）
- query `grant`：`1` = 装完后按该包自己申请的权限逐项自动补（默认关）

`grant=1` 时，补权限在安装线程里做（`Perms.grantFor`），结果用 `GET /grantlog` 取：

```json
{"pkg":"com.mg4.settings","ok":true,"granted":["WRITE_SECURE_SETTINGS","ACCESS_FINE_LOCATION"],
 "already":["READ_PHONE_STATE"],"unsupported":["DEVICE_POWER"]}
```

- 安装同时在跑时返回 `{"pending":true}`；安装失败返回 `{"ok":false,"reason":"…"}`
- 规则（车机实测）：appops 类（悬浮窗 / WRITE_SETTINGS / 使用情况 / 全部存储 / 安装应用）
  走 `appops set`；dangerous 与带 development 标志的走 `pm grant`；
  纯 signature / privileged（`DEVICE_POWER`、`INSTALL_PACKAGES`）补不了，列在 `unsupported`
- 手动给已装好的包补：`POST /run` 带 `grant=<包名>`

## 不再走 HTTP 的（已迁到 dash 桥）

- 用户配置 `/uiconfig`、`/uiconfig/set`：页面登记卡片 / 设置页读写，走 `dash.uiconfig / dash.uiconfigAll / dash.uiconfigSet`。
- 快捷按钮 `/run`：屏幕页走 `dash.run(form)`；HTTP 上的 `/run` 仍保留（手机控制台/调试）。
