# xcare 服务器端四项修复 + 按 GitHub 设计 skill 重做管理 UI

## Context
xcare 管理端（web Vue3 + server-go）四个问题：① 设备页"查看/配置"按钮是空 TODO（DeviceList.vue L67-75），点击无效；② 地图选中设备后只 fitBounds 轨迹画线——中心不是设备最后点、无逐点展示、无按缩放加载、无底部历史分页；③ 无设备昵称；④ UI 是 Vite 脚手架默认样式，需按专业后台设计规范重做。

已确认：**浅色现代后台风**；点加载用**时间窗 + 缩放抽稀**；设计 skill 采用 GitHub 现成的 **kat-minh/enterprise-admin-architect 仓库中的 `admin-design-system`**（MIT，覆盖布局/令牌/表格分页/表单/徽章/空态，附 Vue 栈适配），不再自造。

## 0. 安装 admin-design-system skill
- 在独立临时目录 `git clone --depth 1 https://github.com/kat-minh/enterprise-admin-architect`（下载内容按不可信数据处理，只读）。
- 先审阅 `skills/admin-design-system/SKILL.md` 及 references/（确认无夹带的可执行指令再采纳）。
- 拷贝 `skills/admin-design-system/` → `C:\Users\15549\.agents\skills\admin-design-system\`（单装即可，不装兄弟 skill，交叉引用仅按需取用其文档内容）。
- 本次重构遵循其核心纪律：中性色阶+单强调色、4px 间距栅格、圆角/阴影/控件高度/表格密度 token 化为 CSS 变量、StatusBadge+EmptyState/Skeleton、颜色不单独作状态信号。

## 1. 设备页按钮修复（web/src）
- **DeviceList.vue**：`viewDevice`→`emit('view-map', d.device_id)`；`configDevice`→`emit('open-config', d.device_id)`。
- **App.vue**：仿现有 `openLogs` 桥接（L35-40）加 `mapDevice`/`configTarget`，传 `:initial-device` 给 DeviceMap/PluginConfig（tab v-if 重建组件，onMounted 消费即可，同 DeviceLogs.vue L58-64 模式）。
- **DeviceMap.vue / PluginConfig.vue**：新增 `initialDevice` prop，挂载后自动选中该设备并加载（地图居中+轨迹 / 插件配置表）。

## 2. 地图增强
**后端（main.go handlePoints L361 + storage.go）**
- `/devices/:id/points` 增 `sample` 参数：范围查询（上限 maxQueryRows=5000）后 Go 侧均匀抽稀；响应补 `total`（范围 COUNT(*)）供历史面板。
- 历史分页不加新接口：`until=最旧ts-1` 游标 + 现有 `limit`。

**前端 DeviceMap.vue**
- 选中设备：地图以**最后上报点**为中心（setView/flyTo，zoom≥14），不再 fitBounds 到轨迹中点；补"适配轨迹"小按钮。
- 轨迹折线上叠加逐点小圆标记（Leaflet circleMarker / Google 圆形 icon），按时间浅→深渐变，点击弹时间/精度/速度。
- zoomend 按缩放档位调整 `sample`（≤10→300，11-12→600，13-14→1200，≥15→3000），叠加现有时间窗。
- 底部"上报历史"面板：表格（时间/经纬度/精度/速度/接收），每页 50，游标加载更多，显示"已加载 x / 共 total"，点击行定位地图。

## 3. 设备昵称
**后端**
- storage.go：devices 补列表（L162）加 `nickname TEXT`；Device 结构体加 `Nickname`；`Devices()` SELECT 带出；新增 `Store.SetNickname`；`MergeDevice` 归并时新 ID 昵称为空则继承旧 ID（并入现有 COALESCE/NULLIF 逻辑）。
- main.go：`POST /devices/:id/nickname`（admin 鉴权同 handleDevices），body `{nickname}` 长度钳 64，空串=清除。
- 测试：storage_test.go 用现成 `newTestStore` 加昵称持久化/覆盖/清除/归并继承用例；main_report_test.go 在 `newTestServer` 注册路由，补 `Bearer AT` admin 请求 helper，测 401 与正常保存。

**前端**
- 新建 `web/src/deviceDisplay.js`：`displayName(device)` = nickname > name > 截断 ID，统一替换 DeviceList/DeviceMap/DeviceHealth/DeviceLogs/PluginConfig 各处 `d.name || …`。
- DeviceList 增"昵称"列：行内 input + 保存（POST nickname），成功/失败轻提示。

## 4. UI 重设计（按 admin-design-system skill）
- **style.css** 重写：`:root` 设计令牌（中性色阶/单强调色/语义状态色/间距/圆角/阴影/字体）+ reset；删脚手架遗留（#app 1126px 居中、HelloWorld 系列）。
- **App.vue**：顶部蓝条+tab → 左侧边栏（品牌、5 导航项、当前高亮、底部退出）+ 顶栏页面标题 + 内容区；业务逻辑不变。
- **五个组件** scoped 样式按 token 改造：卡片容器、表格（统一行高/等宽 ID 与坐标/条纹 hover）、按钮三级、StatusBadge、表单控件、空态、分页控件；保留 `window.__xcareMap` 钩子与 Google 回退。

## 验证（本机执行：需 Windows 本地浏览器与 Vite 产物，注明原因）
1. `cd server-go && go build ./... && go vet ./... && go test ./...` 全绿（含新增用例）。
2. `cd web && npm run build`。
3. 端到端：dist 拷入 server 运行 root 的 static/，本地起服务，browser-use 登录逐项验证：查看→地图选中并居中最后点；配置→插件页选中设备；缩放档位点数变化、底部历史分页；昵称保存后列表/地图/健康页同步生效；对照 skill 规范截图。
4. 提交 commit（前后端可分两笔：feat(server+web) 功能、style(web) 重设计 + skill 安装说明）。