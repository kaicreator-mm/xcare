# location —— 位置记录（插件化采集）

后台常驻的 Android 数据采集 App：**宿主只装一次，采集逻辑做成插件，可静默下发更新**。定位、设备状态、基站与 Wi-Fi、传感器、应用与系统信息五类数据，由五个插件分别采集，写入本地 SQLite，按周期上报到服务器。

| 客户端 | 服务端 | 管理端 |
|---|---|---|
| `app/`（宿主）+ `contract/`（契约）+ `plugin-*/`（5 个采集插件），Kotlin，只用系统框架 API | `server-go/`：Go + Gin + SQLite（`server/` 为早期 Python 版） | `web/`：Vue 3 + Vite，Leaflet / Google Maps 双地图 |

上报服务器部署在 CI 服务器上，经 Caddy 以 `https://ci.kaicreator.com/location/` 对外提供。服务端同时兼容两代客户端，**按协议版本分流响应**（见下）。

## 0.3.1：Android Runtime Reliability

**目标**：在用户授权和 Android 系统允许的范围内，提高后台采集可用性、异常可诊断性、恢复能力和数据送达可靠性；不承诺进程永不被系统回收，也不绕过用户停止或权限限制。

- **RuntimeStatus** 区分未启用、用户停止、缺少定位权限、等待启动、系统中断、能力降级和正常运行；运行状态根据当前 Service/Foreground 状态与权限实时计算，不依赖陈旧的持久化 RUNNING 标志。
- Android 11 / API 30+ 采集 ApplicationExitInfo 最近退出原因，并通过现有诊断上报通道记录 LOW_MEMORY、CRASH、ANR、USER_REQUESTED 等原因；不把可能代表“从最近任务移除”的通用退出原因误判为应用内明确停止。
- 将插件采集/落库移入 CollectionCoordinator；TrackerService 聚焦前台服务生命周期、通知、调度入口和唤醒锁。
- UploadWorker 直接发送 SQLite 中已持久化的数据，不再为上传启动定位前台服务；Service 与 Worker 共用单进程同步 gate，避免并发重复发送。
- 上传数据面与应用/插件更新控制面分离：Worker 不会在后台安装 APK 或改变插件运行时。
- 服务端对插件记录和日志分别返回真实 ACK；客户端只在收到显式 true 后推进对应本地确认状态。v1 不增加 logsAccepted 字段，保持旧协议响应兼容。
- WorkManager 使用 KEEP 避免重复启动时重置地板延迟；精确闹钟不可用时明确退化为非精确调度并记录诊断。
- Device Protected Storage 只保留开机前需要的 trackingEnabled 开关；旧版镜像的设备 ID、服务器地址和令牌都会清除。

版本兼容：保留 applicationId、稳定设备 ID、插件契约、SQLite 数据格式及协议 v1/v2；targetSdk 保持 34。本版本不增加保活 SDK、多进程守护或绕过系统限制的机制。模拟器/真机验收需由本地 Agent 按独立验证任务执行，不以 JVM 单测替代。

## 0.3.0：稳定设备 ID、保活/省电重构、日志上报

**版本矩阵与兼容承诺**：0.2.0（协议 v1）是**长期兼容线**——已装机群不升级也能永远正常工作，服务端对 v1 的响应形态严格锁定在它解析的键集，不发任何新字段。0.3.0（协议 v2）解决三件事：

### 1. 设备 ID 重装不变

- 新格式 `a-<ANDROID_ID>`：ANDROID_ID 按 **签名密钥 × 用户 × 设备** 派生，卸载重装（同签名）不变，服务器端数据自然延续。异常/坏值（如著名的 `9774d56d682e549c`）回落 `r-<uuid>` 老行为。
- 升级首报把旧的随机 UUID 放进 `legacyDeviceIds`，服务器 `MergeDevice` 一次性把 points/devices 历史归并到新 ID（`device_alias` 表幂等），完成后回执 `mergedDevices`，客户端清列表。config.json 中引用旧 ID 的灰度/配置键同步追加新 ID。
- ⚠️ **签名密钥即设备身份**：换 keystore = 全部设备 ID 变化 + 已装设备无法覆盖升级。密钥固化在构建机之外的 `C:/Dev/keys/xcare-debug.jks`（与已装机群同源），构建参数 `-PXCARE_KEYSTORE=<path> -PXCARE_KEYSTORE_PASSWORD=...`；**所有构建（含 CI）必须用同一份**，离线备份等级同插件签名私钥。
- 重装后设备 ID 不变已在模拟器 E2E 实测：卸载重装后 `a-7a83d6bf96bf45f7` 保持一致。

### 2. 保活加强 + WorkManager 省电调度

| 层 | 机制 |
|---|---|
| 常驻 | 定位前台服务 + START_STICKY + `stopWithTask=false`（不变） |
| 地板 | **WorkManager 周期 15 分钟**：看门狗（服务死→拉活，拉不动→60s 闹钟兜底）+ 静止态到期点火 + 充电即恢复节奏。任务落盘，重启/清闹钟后系统自动恢复 |
| 高频 | **移动态才挂每分钟精确闹钟**（AlarmManager 唯一用途）；转静止→cancel，静止=零精确闹钟 |
| 静止 | 状态机周期（移动 1 / 普通 15 / 固定点白天 30 / 夜间 120 分钟，全部服务器可配）由 `idleDueAt` 记录，地板到点触发 |
| 低电 | ≤15% 或省电模式：静止周期 ×4（下限 2h）+ 停定时 GPS；**移动优先**——计步传感器（TYPE_STEP_DETECTOR，硬件协处理，无需 GMS）检到步伐立即恢复采集，长途旅行不断档；充电=恢复常规并补传 |
| 重启 | `LOCKED_BOOT_COMPLETED`（directBootAware，解锁前记录+挂顺延闹钟）→ `BOOT_COMPLETED` 常规自启；离线时上报走带 CONNECTED 约束的 WorkManager job，联网自动补传 |
| 自适应 | 从插件收回**宿主**（`core/Adaptive.kt` 纯函数状态机，状态落 SQLite，进程重启不丢）；服务器 `adaptive/intervals/fixedLocations` 全链路生效（v4 插件时代三处断键修复） |

### 3. 应用日志上报（排查"重启后没反应"）

- `core/L.kt`：logcat 之外写滚动文件（2×256KB）+ 内存环；启动/闹钟/tick/上报/FGS 失败/配置应用等关键事件全落盘；**UncaughtExceptionHandler 先落崩溃栈再交还系统**。
- 上报随 v2 请求体增量携带（游标只随成功推进，单次 ≤36KB）；服务器存 `app_logs`（幂等、7 天 + 每设备 2 万行上限）。
- **远程调级**：config.json `logLevel`（off/error/warn/info，默认 warn）+ `deviceLogLevels` 按设备覆盖——事故期把该设备调到 info 全量回传，平时静默。
- 管理端「日志」页：设备 + 级别 + 时间窗过滤、E 级高亮、自动刷新；设备/健康页有直达入口。
- 0.2.0 兼容线无日志设施（在宿主内，插件通道带不上），仅有 diag 快照——已知限制。

### 协议版本分流（服务端）

| | v1（0.1.x/0.2.0） | v2（0.3.0+） |
|---|---|---|
| 请求 | 无 legacy/logs | + `legacyDeviceIds`、`logs` |
| 响应 config | 严格 6 键（version/record/upload/fixTimeout/retention/plugins） | + `adaptive`、`intervals`、`fixedLocations`、`logLevel` |
| 响应 | 无 | + `mergedDevices` 回执 |
| 归并/日志入库 | 即使伪造字段也被忽略 | 生效 |

灰度矩阵：0.3.0 内置 location 被动采集器；`pluginRollout.location` 现指向 **v6（粗测先行省电版）**。

### location v6：粗测先行省电（可选升级，同一二进制兼容 0.2.0）

采集时不再每次唤醒 GPS，而是三级策略：
1. **半周期内已知定位直接复用**（v5 已有）；
2. **粗测**：只开 network/fused（≤10s，GPS 不上电）与上次位置比对——`CoarsePolicy` 判定：距离 ≤ `coarseGateMeters`(200) 且精度 ≤ `coarseMaxAccMeters`(400) → **记粗点，跳过 GPS**；基站漂移导致粗点不可靠 → 记粗点交给宿主状态机精度过滤（不误判移动，也不白开 GPS）；
3. **只有疑似移动或首点无历史**才走 GPS 精测（三源同启老流程）。

静止是耗电大头场景，粗点（±30~100m）对轨迹记录足够；移动行为不变。参数经 v2 协议 `adaptive.coarseGateMeters/coarseMaxAccMeters` 服务器可配。

**0.2.0 兼容线可用性**：可用。契约 `CONTRACT_VERSION=1` 不变；0.2.0 宿主 `settings()` 没有新键时，插件自动回落**自存 SharedPreferences**（跨进程持久，比 v4 的内存态+失效自闹钟更可靠）；节奏仍由 0.2.0 宿主 record 驱动。同一 `.spk` 两代宿主通用。是否下发给 HONOR/ZTE 由用户决定（当前 rollout 只含小米与模拟器，二者不在 target → 拿不到 offer）。

⚠️ **灰度语义（已修复）**：`ListOffers` 现在只下发 `pluginRollout` **声明版本**的文件——此前升级 rollout 版本后旧 spk 会脱离 target 过滤全员可见（实测复现过 offers 同时含 v4/v6），已修并补 `plugin_test.go` 门控用例；发布新版本后仍建议顺手清理 `plugins/` 目录旧文件。

### 前端构建与密钥

Google Maps 的 API key **不写进源码、不进仓库**，通过 `web/.env` 在构建期注入：

```bash
cd web
cp .env.example .env      # 填入 VITE_GOOGLE_MAPS_KEY
npm install
npm run build             # 产物在 web/dist，由 Go 服务托管
```

未配置 key 时页面自动回退到 Leaflet，不影响使用。建议把这个 key 在 Google Cloud Console 里按 HTTP referrer 限制到 `ci.kaicreator.com`。

## 长期兼容承诺与分支策略

**0.2.0 是长期兼容版本线**，本仓库按线分轨：

| 引用 | 内容 | 用途 |
|---|---|---|
| 分支 `compat-0.2.0` | 0.2.0 宿主（versionCode 2，协议 v1）+ location **v4** 自适应插件源码 + 当时的服务端/前端 | checkout 后修改、重建兼容线产物（脚本版本表已对齐线上实况：`location 4 com.kaicreator.location.plugin.location.AdaptiveLocationCollector`，v4 可从源码完整复现） |
| 标签 `v0.2.0` | 初始快照原貌 | 追溯 |
| 分支 `main` | 0.3.0+（协议 v2） | 当前开发线；**服务器对 v1 的支持永久保留**，撤除需要显式决策 |

- 服务器端 `minProtocol=1 / maxProtocol=2` 双栈：v1 响应被测试**逐键锁定**（`main_report_test.go` 断言恰 6 键、无新字段），任何 main 上的改动破坏 v1 形态都会 CI 前在本地测试即红。
- **插件版本双轨（compatVersion）**：`pluginRollout.<name>.compatVersion` 是 v1 协议设备的固定下发版本（当前 `location: 4`），与主线 `version`（当前 6）**互不干扰**——主线任意升迁，0.2.0 设备永远吃 v4 基线；v4 的源码在 `compat-0.2.0` 分支，重建产物与线上原始文件字节数一致（16342B）。未配置 compatVersion 的声明插件对 v1 设备不下发。测试覆盖 `plugin_test.go`。
- **兼容线进化位：location v100**（`compat-0.2.0` 分支，已构建待命）：把主线 v6 的「粗测先行」移植进 v4 的 `AdaptiveLocationCollector`（保留全部 v4 行为 + 顺手修复取位失败掐断自调度链的缺陷），在 0.2.0 宿主实测 `coarse 0m acc=5 -> skip GPS` 生效。版本号用 **100+ 段**与主线个位数序列彻底分叉。`location-v100.spk` 已放服务器 `plugins/`，**未激活**——把 `compatVersion` 改成 100 即全量升级 0.2.0 设备（HONOR/ZTE），需用户明确通知。
- 修改 0.2.0 线（如 HONOR/ZTE 需要 v4 修复版）：`git checkout compat-0.2.0` → 改代码 → `bash tools/build-plugins.sh` → 产物 spk 发布到服务器并更新 `pluginRollout`（声明版本即唯一可下发版本，见 ListOffers 语义）。
- 两线插件包由同一套 EC 私钥签名（`signing/plugin-signing.key` 只存在于本机，仓库外双备份——分支切换不影响可签名性）。

## 插件化架构

```
宿主 (app/)
├── 前台服务:调度、存储、上报、保活、插件加载与回滚
├── 权限预声明:定位、电话、Wi-Fi、附近设备、身体活动、应用列表…一次授齐
├── SQLite:points(定位) + records(其它插件) + meta(状态)
└── 插件管理器:验签 → 加载 → 运行 → 失败回滚 → 与服务器同步

契约 (contract/)
├── Collector 接口:采集一次,返回记录列表
└── HostApi 接口:宿主暴露给插件的能力(context、设置、日志)

插件 (plugin-*/)
├── plugin-location:定位(阻塞式取位,优先复用已知定位)
├── plugin-device:电量、充电、内存、存储、亮灭屏、网络、电话
├── plugin-cellwifi:周围基站(最多12个)与 Wi-Fi 扫描结果(最多30个)
├── plugin-sensor:加速度计读数、计步器累计步数
└── plugin-apps:已安装应用列表 + 系统版本、型号、安全补丁、ANDROID_ID…
```

### 插件下发

- **首批发五个插件直接内置在宿主安装包里**：装完即用，不依赖服务端。
- **服务端下发更新**：每次上报的响应里带插件清单，客户端下载比本机新的版本，验签后替换。
- **验签**：插件包用 ECDSA 私钥签名，宿主内置公钥验签，验不过不加载——服务器或通道被攻破也推不了恶意插件。
- **回滚**：同一插件连续 3 次采集抛异常，自动回退到上一版；没有上一版就停用，等服务器下发更新的版本。
- **版本校验**：包内清单的版本号必须与文件名一致，不一致直接拒绝（防止测试时误发）。

## 行为

- **记录**：默认每 10 分钟取一次定位；其它插件各有默认周期（基站/传感器 5 分钟、应用列表每天）。可在服务端按插件单独配置。
- **上报**：默认每 60 分钟把未上报的记录批量 POST。定位进位置表，其它插件进通用记录表。
- **离线 / 服务器不可达**：数据留在本地。网络恢复或切换网络时立即补传；连接失败按 1、2、4 … 分钟退避，封顶 60 分钟。未上报的记录永不删除。
- **配置下发**：每次上报的响应都带服务器当前配置（记录频率、上报频率、定位超时、本地保留天数、各插件开关与周期），客户端逐项校验并钳制到安全范围后立即生效。
- **本地保留**：已上报的记录默认保留 30 天（可配成 0 = 上报后即删），未上报的永不删。

## 客户端

### 构建

需要 JDK 17、Android SDK（compileSdk 36）。本机：

```bash
cd C:/xDev/kAiCreator/location
export JAVA_HOME=/c/xDev/runtimes/jdk/jdk-17.0.12

# 1) 构建并签名 5 个插件,放进宿主 assets
bash tools/build-plugins.sh

# 2) 构建宿主
./gradlew :app:testDebugUnitTest :app:assembleDebug
./gradlew :app:assembleRelease -PLOCATION_INGEST_TOKEN=<接入令牌>
```

产物：`app/build/outputs/apk/debug/app-debug.apk`、`app/build/outputs/apk/release/app-release.apk`。
未配置正式签名时 release 包沿用 debug key 签名，可直接安装。

构建期可用两个 Gradle 属性预填出厂默认值（都不进仓库，也可写进 `~/.gradle/gradle.properties`）：

| 属性 | 含义 | 默认值 |
|---|---|---|
| `LOCATION_DEFAULT_SERVER_URL` | 上报地址 | `https://ci.kaicreator.com/location/v1/report` |
| `LOCATION_INGEST_TOKEN` | 接入令牌 | 空 |

### 安装与首次设置

1. 安装 APK，打开「位置记录」。
2. 点「开启采集（授权）」→ 系统逐个弹窗，全部允许：
   - 定位（选「精确」+「使用期间」）
   - 身体活动（计步）
   - 附近设备（Wi-Fi 扫描）
   - 通知
3. 按 App 的引导完成：定位选「始终允许」（关系到开机/升级后自动恢复）、忽略电池优化。
4. 小米/华为/OPPO/vivo 等 ROM 还要手动开「自启动」、省电策略设「无限制」。

### 保活

| 层 | 机制 | 作用 |
|---|---|---|
| 1 | 前台服务（定位类型）+ `START_STICKY` | 进程优先级高；被杀后系统自动重启 |
| 2 | 每个记录周期一个**精确闹钟** | 灭屏休眠时把 CPU 叫醒；进程死了由闹钟拉起 |
| 3 | `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 接收器 | 开机、应用升级后自动拉起 |
| 4 | 「始终允许」定位权限 | 让第 2、3 层拉起的定位前台服务能通过系统检查 |
| 5 | 采样与上报期间持有部分唤醒锁 | 灭屏下取位/上报中途 CPU 不被挂起 |
| 6 | 引导用户忽略电池优化 | 不在白名单的应用在 Doze 时闹钟被推迟、网络被挂起 |

#### 为什么必须「始终允许」定位

Android 15/16 上，只授予「使用期间」的应用，开机或升级后服务会被系统拒绝（`SecurityException`）。授予「始终允许」后，AppOps 模式变成「允许」，不再要求「使用期间资格」。没授予时 App 不会崩，会留一个每 30 分钟的重试闹钟，补上授权后自行恢复。

## 上报协议

`POST {prefix}/report`，`Authorization: Bearer <接入令牌>`，请求体：

```json
{
  "v": 1,
  "deviceId": "uuid",
  "deviceName": "Xiaomi 24069RA21C",
  "appVersion": "0.2.0",
  "appVersionCode": 2,
  "configVersion": 1796184543,
  "androidSdk": 34,
  "androidRelease": "14",
  "diag": {"bgLoc": true, "battExempt": true, "plugins": [...]},
  "points": [{"ts": 1796181401875, "lat": 31.2304, "lon": 121.4737, "acc": 5.0, "provider": "gps"}],
  "records": [{"plugin": "device", "ts": 1796181401875, "data": {"batteryPct": 85, "charging": true}}]
}
```

响应（200）：

```json
{
  "ok": true,
  "accepted": 1,
  "rejected": 0,
  "serverTime": 1796199697356,
  "config": {"version": 1796184543, "recordIntervalMinutes": 1, "uploadIntervalMinutes": 60, "plugins": {...}},
  "app": {"versionCode": 3, "versionName": "0.3.0", "url": "/location/v1/app/download", "sha256": "..."},
  "recordsAccepted": true,
  "plugins": [{"name": "device", "version": 2, "url": "/location/v1/plugin/device-v2.spk", "sha256": "..."}]
}
```

- `points`：定位记录，同一设备同一 `ts` 重复上报只算一条（幂等）。
- `records`：其它插件的记录，服务器原样入库。
- `app`：宿主自身的更新（方案 4：下载后用户点一次确认安装）。
- `plugins`：可下发的插件清单，客户端自动下载验签替换（静默）。

## 服务端

`server/location_server.py`，纯标准库，只监听 `127.0.0.1`，由反向代理对外提供 HTTPS。

| 路径 | 鉴权 | 说明 |
|---|---|---|
| `POST /location/v1/report` | 接入令牌 | 上报 |
| `GET /location/v1/` | 无（页面内输入管理令牌） | 查看页 |
| `GET /location/v1/devices` | 管理令牌 | 设备列表（含诊断信息） |
| `GET /location/v1/devices/{id}/points?since=&until=&limit=` | 管理令牌 | 历史定位 |
| `GET /location/v1/config?deviceId=` | 接入或管理令牌 | 某设备当前生效的配置 |
| `GET /location/v1/app/latest` | 接入或管理令牌 | 最新宿主版本信息 |
| `GET /location/v1/app/download` | 接入或管理令牌 | 下载最新宿主 APK |
| `GET /location/v1/plugin/{name}-v{ver}.spk` | 接入或管理令牌 | 下载插件包 |
| `GET /location/v1/healthz` | 无 | 存活探针 |

### 配置 `config.json`

```json
{
  "tokens": {"admin": "<管理令牌>", "ingest": ["<接入令牌>"]},
  "settings": {"recordIntervalMinutes": 10, "uploadIntervalMinutes": 60, "fixTimeoutSeconds": 45, "retentionDays": 30},
  "deviceSettings": {"<deviceId>": {"recordIntervalMinutes": 5}},
  "serverRetentionDays": 365
}
```

文件保存即生效，无需重启。配置版本号取文件 mtime，每次保存自动升版。

### 发布插件

把签名后的 `.spk` 文件放到服务器的 `plugins/` 目录：

```bash
# 本地打包(改完插件源码后)
cd C:/xDev/kAiCreator/location
bash tools/build-plugins.sh   # 生成 app/src/main/assets/plugins/*.spk

# 发布到服务器(版本号必须比设备上的新)
scp app/src/main/assets/plugins/device-v2.spk root@47.79.240.83:/root/location-server/plugins/
```

客户端下次上报时会自动下载并替换。

### 发布宿主更新

把新的 APK 放到服务器的 `app/` 目录：

```bash
# 生成 latest.json(版本号、SHA-256)
python3 -c "import json,hashlib,os; apk='app-release.apk'; print(json.dumps({'versionCode':6,'versionName':'0.3.1','sha256':hashlib.sha256(open(apk,'rb').read()).hexdigest()}))" > /root/location-server/app/latest.json
cp app-release.apk /root/location-server/app/latest.apk
```

客户端下次上报时会检测到新版本，下载后弹出系统安装确认框（方案 4）。

## 验证记录

### 模拟器（Android 16 / API 36）

| 场景 | 结果 |
|---|---|
| 5 个内置插件加载 | 全部成功（apps、cellwifi、device、location、sensor） |
| 权限预声明与授权 | 定位、始终允许、电话状态、附近设备、身体活动、通知、精确闹钟、电池优化豁免全部 ✓ |
| 采集与上报 | 定位 + 4 类插件记录全部入库 |
| 插件下发（device v1 → v2） | 检测→下载→SHA-256 校验→验签→安装→切换，prev 保留 v1 用于回滚 |
| 包内容与清单不符时拒绝 | 直接复制 v1 改名为 v2 被拒绝（正确的安全行为） |
| 配置热更新 | 服务端改配置，下次上报时客户端应用 |
| 开机自启（已授「始终允许」） | 重启后自动拉起并取位 |

### 真机

- **小米**：连续一小时按分钟记录（52/60 个周期），定位来源 GPS，熄屏期间记录不中断、上传被系统推迟（恢复后整批补传）。location v4 自适应插件实测「移动约 1 分钟、静止几十分钟」不同间隔。
- **ZTE**：应用新配置后只工作了一个周期就停了，原因未查清（需要看设备状态页）。

### 0.3.0 模拟器 E2E（API 36 / 同证书）

| 场景 | 结果 |
|---|---|
| 0.2.0 `install -r` 无缝升级 | ✓ 覆盖安装成功，首报 `proto=2` + legacy → 服务器 merge（旧 3 点迁入新设备、first_seen 延续、alias 落库、旧行删除）→ 客户端收 `mergedDevices` 回执 |
| **卸载重装设备 ID 不变** | ✓ `a-7a83d6bf96bf45f7` 重装后一致，服务器幂等命中无重复 alias |
| 崩溃可回查 | ✓ `am crash` → 持久化 E 级栈 → 重启进程后下次上报带 `logs` → 服务端 `app_logs` + Web 日志页可见 |
| 进程被杀复活 | ✓ kill -9 后 START_STICKY 秒级复活；WorkManager 地板 job 常驻（15min 看门狗） |
| 低电/省电档 | ✓ 5% + 省电模式 → `adaptive: ... interval=480min batt=5%/LOW`（静止×4 且 floor 120，夜间固定点 120×4） |
| 断网排队 | ✓ 离线 `flush: offline` + CONNECTED 约束 job 入队；恢复网络 WorkManager 委托服务补传 `points=1 records=10` |
| 重启全链路 | ✓ `LOCKED_BOOT received; enabled=true` → `BOOT_COMPLETED: starting tracker` → `service created (id=a-…)` → 上报恢复 |
| 单测 | Kotlin 41 例（新增 Adaptive 12 / L 日志 6 / AppConfigV2 4）+ Go 12 例（merge 幂等/ts 冲突/日志限流/协议分流响应形态）全绿 |

### 0.3.0 真机与 v6 补充验证

- **真机小米（Myanmar，+0630）**：USB 装 v4 → 每分钟上报（07:16:30/07:17:07/07:18:26…），服务器 diag `location v6` 自动升级成功；静止期间设备日志 `[location] coarse 0m acc=30 -> skip GPS`，入库点全部 `provider=network`——**GPS 零点火**，粗测省电路径真机实锤。
- **电脑重启场景**：模拟器随 PC 重启复活后，`LOCKED_BOOT received; enabled=true → BOOT_COMPLETED: starting tracker → service created (id=a-7a83d6bf…)` 全链自启，设备 ID 不变。
- **重启期间暴露并修复的两个真实缺口**：
  1. 静止档 <15 分钟被 WorkManager 法定周期下限拖慢 → 混合调度（<15min 保留精确闹钟）；
  2. 静止态"上传到期但无人点火"（idle 120min × upload 60min 最坏积压 2h）→ 地板补 uploadDue 检测（v5）。
- **ListOffers 灰度逃逸**：rollout 升版本后旧 spk 全员可见 → 只发声明版本 + 门控单测（`plugin_test.go`）。
- **故障自愈实录**（日志功能的价值证明）：07:45–07:53 服务器部署重启窗口内，真机上报连续 `SocketTimeout`，设备日志完整记录了失败→`upload worker: delegated to service`（CONNECTED 约束重试）→恢复后一次补传 5 点 + 84 条日志、零丢失；期间采集从未中断（`coarse skip GPS` 每分钟连续）。
- **第二台小米（2404ARN45A）**首装 0.3.0 即得稳定 `a-` ID、内置 v6，无 legacy 无迁移——新装机免归并的理想形态。
- **HONOR MTN-NX1（Android 16）** 07:12 复活并持续 GPS 上报，`location` 仍为内置 v1——**未吃到灰度逃逸窗口的 v4**（0.2.0 兼容线隔离有效）。

### 设备 ID 对照（重装应用会重新生成 ID）

| 设备 ID（前缀） | 物理设备 | 状态 |
|---|---|---|
| `633de2f9` | 小米 24069RA21C（当前安装） | 在线，location v4 |
| `00da6aff` | 小米（重装前旧 ID，772 点历史） | 已静默，仅作历史数据 |
| `20027a7a` / `8a3cd9f4` | HONOR / ZTE | 不在灰度 target，**不自动更新插件**（除小米外更新需用户明确通知） |

插件灰度 `pluginRollout.location.targetDevices` 只应包含小米的 ID；发布新插件版本时记得把小米**当前** ID 加进去（重装后会变）。

## 已知限制

- **插件化只能换逻辑**：清单里声明的权限、服务类型、组件不能通过插件改，只能重装 APK。
- **应用列表插件数据量大**：一次记录约几十 KB（包含完整应用列表），默认每天采一次。
- **插件回滚是回退到上一版**：如果上一版也有问题，会停用等服务器下发更新的版本。
- **ZTE 真机问题未解决**：需要看设备上的状态页才能判断原因。

## 文件结构

```
location/
├── app/                    宿主(安装包)
│   ├── src/main/assets/plugins/  内置插件(.spk)
│   └── src/main/java/...   前台服务、插件管理器、上报、UI
├── contract/               宿主与插件的契约接口
├── plugin-location/        定位插件
├── plugin-device/          设备状态插件
├── plugin-cellwifi/        基站与 Wi-Fi 插件
├── plugin-sensor/          传感器插件
├── plugin-apps/            应用与系统信息插件
├── server/                 服务端(Python + SQLite,早期版本)
├── server-go/              服务端(Go + Gin + SQLite,当前部署版)
├── web/                    管理端(Vue 3 + Vite,地图/设备/插件/健康)
├── tools/                  构建与签名工具
│   ├── PluginTool.java     插件打包与 ECDSA 签名
│   └── build-plugins.sh    一键构建并签名全部插件
└── signing/                插件签名密钥(私钥不进仓库)
```

## 后续可加的插件

- 通讯录、通话记录、短信（需额外权限声明）
- 照片、摄像头、麦克风（需额外权限 + 前台服务类型）
- 屏幕截图（需 MediaProjection，用户每次授权）
- 通知内容监听（需 NotificationListenerService，用户在系统设置里开）

这些都需要在宿主清单里预声明权限，然后写对应的插件即可，不用改宿主代码。
