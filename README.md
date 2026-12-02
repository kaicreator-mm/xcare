# location —— 位置记录（插件化采集）

后台常驻的 Android 数据采集 App：**宿主只装一次，采集逻辑做成插件，可静默下发更新**。定位、设备状态、基站与 Wi-Fi、传感器、应用与系统信息五类数据，由五个插件分别采集，写入本地 SQLite，按周期上报到服务器。

| 客户端 | 服务端 | 管理端 |
|---|---|---|
| `app/`（宿主）+ `contract/`（契约）+ `plugin-*/`（5 个采集插件），Kotlin，只用系统框架 API | `server-go/`：Go + Gin + SQLite（`server/` 为早期 Python 版） | `web/`：Vue 3 + Vite，Leaflet / Google Maps 双地图 |

上报服务器部署在 CI 服务器上，经 Caddy 以 `https://ci.kaicreator.com/location/` 对外提供。

### 前端构建与密钥

Google Maps 的 API key **不写进源码、不进仓库**，通过 `web/.env` 在构建期注入：

```bash
cd web
cp .env.example .env      # 填入 VITE_GOOGLE_MAPS_KEY
npm install
npm run build             # 产物在 web/dist，由 Go 服务托管
```

未配置 key 时页面自动回退到 Leaflet，不影响使用。建议把这个 key 在 Google Cloud Console 里按 HTTP referrer 限制到 `ci.kaicreator.com`。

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
python3 -c "import json,hashlib,os; apk='app-release.apk'; print(json.dumps({'versionCode':3,'versionName':'0.3.0','sha256':hashlib.sha256(open(apk,'rb').read()).hexdigest()}))" > /root/location-server/app/latest.json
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
