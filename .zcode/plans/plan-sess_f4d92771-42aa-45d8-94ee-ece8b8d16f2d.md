# xcare 0.3.0 客户端优化计划（v3：+应用日志上报）

## Context
0.2.0 真机验证暴露四个结构性问题：① 设备 ID 是随机 UUID 存私有 SQLite（`Prefs.kt:39-42`），重装即变（小米已发生 `00da6aff`→`633de2f9`）；② 保活无电量感知、无 direct-boot、被杀只有闹钟单通道；③ **v4 插件自调度链本质脆弱**（Receiver 不在 manifest、自闹钟产出不入库、服务器参数三处断裂），0.2.0 全靠内置默认跑；④ **全工程 57 处日志纯 logcat（`core/L.kt`），无持久化、无崩溃兜底 handler**——今天"重启后 app 没反应、记录没更新"这类事故事后无凭据可查。用户定调：0.2.0 保持现方案作长期兼容线；0.3.0 彻底优化，调度用 WorkManager，新增日志上报。

## 既定决策
- **签名**：沿用本机 `~/.android/debug.keystore`（ANDROID_ID 派生依赖签名密钥；同 key = 重装 ID 不变 + 已装设备无缝覆盖升级）。复制到 `C:\Dev\keys\xcare-debug.jks` 仓库外固化，构建支持显式引用（缺省回落现行为），README 记录备份与 CI 同步要求。
- **低电策略**：移动优先、静止降级。
- **分发**：模拟器验证 + 出包待命，不发布 `app/latest`，真机升级等明确通知。

## A. 稳定设备 ID（客户端 + 服务端迁移）
1. `core/Prefs.kt`：`deviceId()` = ANDROID_ID 种子（校验非空/≠`9774d56d682e549c`）前缀 `a-`，异常回落随机 UUID 前缀 `r-`；旧随机 ID 存 meta `legacy_device_ids`。
2. `core/Uploader.kt`：上报体增 `legacyDeviceIds`；响应 `mergedDevices` 回执后本地移除。
3. `server-go storage.go`：`MergeDevice(newID, legacyIDs)`——points `UPDATE OR IGNORE`+清残留、devices 归并（min first_seen/max last_seen/sum count/补 name·diag）、删旧行；新 `device_alias` 表幂等；config.json 的 `pluginRollout.targetDevices`/`DeviceSettings`/`DevicePlugins` 命中旧 ID 时追加新 ID。Go merge 单测（含 ts 主键冲突）。

## B. WorkManager 主调度架构
新增唯一运行时依赖 `androidx.work:work-runtime:2.9.1`。
1. **`CollectWorker`（周期 15min）**：采集地板 + 看门狗（查服务/闹钟在位并纠正）；WorkManager 落盘任务覆盖"重启/进程被杀/OEM 清闹钟"后自动恢复（BootReceiver 保留双保险）。
2. **`UploadWorker`（NetworkType.CONNECTED 约束 + 指数退避）**：上报主通道，离线排队、联网即传；手写退避降级为低延迟优化。
3. **移动态精确闹钟（AlarmManager 唯一用途）**：状态机判移动→每分钟 `setExactAndAllowWhileIdle`（复用 `Scheduler.kt` REQ 1001），转静止→cancel。**静止=零独立闹钟、零定时 GPS**。
4. 双通道重叠由 `Plan.shouldTick` 半周期去重 + `points.ts UNIQUE` 幂等兜底（复用）；`Plan.kt` 扩展对齐纯函数，全单测。

## C. 自适应状态机收回宿主 + 电量分层
1. 新增 `core/Adaptive.kt`：移植 v4 状态机为纯函数（1000m 移动 / 3 次 <200m 静止 / 固定点昼夜 / 电量档入参），状态落 Prefs 新键；参数全部服务器可配。
2. 修透传链（仅 0.3.0 分支）：`AppConfig.fromJson` 解析保存 `adaptive/intervals/fixedLocations`（复用 clampInt 模式）；`TrackerService.PluginHostApi.settings()`（L248-256）拼入这些键 + 修正 `fixTimeoutSec/recordIntervalSec` 键名错位。
3. **location-v5**：plugin-location 瘦回被动采集器（删 AlarmManager/Receiver/自状态）；`tools/build-plugins.sh` location→5 打进 0.3.0 assets；灰度 v5 只对 0.3.0 设备，**0.2.0 设备保持 v4**。契约 `CONTRACT_VERSION=1` 不动，其余 4 插件不动。
4. **电量分层**：`ACTION_BATTERY_CHANGED`（sticky）+ `isPowerSaveMode`；≤15%/省电：静止周期×4（下限 2h）、停定时 GPS、计步触发恢复（移动优先）；充电回常规并立即补传。

## D. 应用日志上报（新增）
1. **客户端持久环形日志** `core/L.kt` 重写：logcat 之外同时写滚动文件（`filesDir/logs/app.0|1.log`，2×256KB 截断轮转）+ 内存环（500 条）；每条带 `{ts, procEpoch, level, tag, msg}`（procEpoch=进程启动时间戳，区分重启前后）；写盘在单线程 worker 异步批量 flush，W/E 级即时 flush；**`Thread.setDefaultUncaughtExceptionHandler` 落完整栈后再走系统默认**（崩溃可回查）。
2. **关键事件补日志**（现状缺口）：onStartCommand 收到的 action+结果、startForeground 失败原因、boot receiver 触发（action 名）、tick 模式/周期决策、闹钟挂/取消（REQ/精确性）、worker 调度结果、上报 HTTP 码与响应摘要。
3. **上传通道**：复用 `UploadWorker` 随上报体 `logs:[{seq,ts,level,msg}]` 增量发送（meta 存 `log_cursor`，单次 ≤40KB 丢旧留新）；服务器可配 `logLevel`（off/error/warn/info，支持按设备覆盖），正常静默、事故期可远程调 info 全量。
4. **服务端**：新 `app_logs` 表（device_id+seq 主键，幂等 INSERT OR IGNORE）+ 保留 7 天/每设备 2 万行上限清理；API `GET /devices/:id/logs?since&level&limit`。
5. **Web**：设备页/健康页增"日志"入口——按级别过滤、tail 视图、自动刷新；离线设备标注"最后一段日志"帮助定位（重启后无心跳 = 日志断在哪一段）。
6. **0.2.0 兼容线说明**：日志设施在宿主 `L.kt`，插件通道带不上去，0.2.0 仅有现有 diag 快照（lastTickAt/lastFixFailAt/plugins/pending）——写进 README 已知限制；今天的重启无反应问题按 0.2.0 现有证据 + WorkManager 时代（0.3.0）日志根治。

## E. 版本与构建
- `app/build.gradle.kts`：versionCode 3 / versionName "0.3.0"；work-runtime；可选 `XCARE_KEYSTORE_*` 属性钉死签名。
- README：0.3.0 章节（ID 方案与签名依赖 / WorkManager 分层 / 电量策略 / 日志上报与远程调级 / v4→v5 灰度矩阵 / keystore 固化）。

## F. 验证（全部做完才汇报）
1. 单测：Kotlin（Adaptive 表驱动、AppConfig 新键、ID 派生、Plan 扩展、**L 环形/轮转/游标**）全绿；Go（MergeDevice 幂等、logs 入库/限流）全绿。
2. `build-plugins.sh` 出 v5；assembleDebug/assembleRelease。
3. 模拟器 API 36：0.2.0→`install -r`→0.3.0（无缝 + legacy merge）；卸载重装 ID 不变；`adb reboot` 后 LOCKED boot 行为 + **日志含 boot 段并成功回传**；`am kill`→≤15min worker 复活；`dumpsys battery set level 5` + `cmd power set-mode 2` 降级断言；注入崩溃→下次上报带栈；断网→约束排队→补传。
4. 服务器+Web：fake 上报回归（契约/灰度/merge/logs 幂等入库限流）；浏览器复核设备去重、轨迹延续、**日志面板过滤/tail 可用**。
5. 交付：0.3.0 APK + location-v5.spk 待命；不发布 app/latest；push xcare 仓库。

## 关键文件
`app/.../core/{Prefs,Uploader,AppConfig,Plan,Adaptive,L}.kt`、新增 `work/{CollectWorker,UploadWorker}.kt`、`service/{TrackerService,BootReceiver}.kt`、`AndroidManifest.xml`、`app/build.gradle.kts`、`plugin-location/`（瘦 v5）、`tools/build-plugins.sh`、`server-go/{main,storage,config,plugin}.go`、`web/src/components/{DeviceList,DeviceHealth}.vue`（日志入口/面板）、`README.md`。