<template>
  <div class="shell">
    <aside class="sidebar">
      <div class="brand">
        <span class="brand-mark">X</span>
        <span>xcare 位置记录</span>
      </div>
      <nav class="nav" aria-label="主导航">
        <button
          v-for="t in tabs"
          :key="t.id"
          class="nav-item"
          :class="{ active: currentTab === t.id }"
          @click="currentTab = t.id"
        >
          <svg class="nav-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round" v-html="ICONS[t.id]"/>
          <span>{{ t.label }}</span>
        </button>
      </nav>
      <div class="sidebar-foot">
        <a class="btn logout" href="/location/v1/logout">
          <svg class="nav-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round" v-html="ICONS.logout"/>
          <span>退出登录</span>
        </a>
      </div>
    </aside>

    <div class="content">
      <header class="topbar">
        <div class="page-title">
          <h1>{{ activeTab.label }}</h1>
          <p>{{ activeTab.desc }}</p>
        </div>
      </header>

      <main class="main" :class="{ 'main--flush': currentTab === 'map' }">
        <!-- 只缓存 DeviceMap(script-setup 自动取文件名):切 tab 不销毁地图实例,
             Google 计费 map load 全程只算 1 次;其余组件仍照常重建以消费 initial-device -->
        <KeepAlive include="DeviceMap">
          <DeviceMap v-if="currentTab === 'map'" :initial-device="mapDevice" :select-seq="mapSelectSeq" />
          <DeviceList
            v-else-if="currentTab === 'devices'"
            @view-map="openMap"
            @open-config="openConfig"
            @view-logs="openLogs"
          />
          <PluginConfig v-else-if="currentTab === 'plugins'" :initial-device="configTarget" />
          <DeviceHealth v-else-if="currentTab === 'health'" @view-logs="openLogs" />
          <DeviceLogs v-else-if="currentTab === 'logs'" :initial-device="logsDevice" />
        </KeepAlive>
      </main>
    </div>
  </div>
</template>

<script setup>
import { ref, computed } from 'vue'
import DeviceMap from './components/DeviceMap.vue'
import DeviceList from './components/DeviceList.vue'
import PluginConfig from './components/PluginConfig.vue'
import DeviceHealth from './components/DeviceHealth.vue'
import DeviceLogs from './components/DeviceLogs.vue'

const tabs = [
  { id: 'map', label: '地图', desc: '设备位置与历史轨迹,缩放自适应加载,底部上报历史分页' },
  { id: 'devices', label: '设备', desc: '设备档案、昵称与入口操作' },
  { id: 'plugins', label: '插件配置', desc: '按设备管理采集插件开关与采集频率' },
  { id: 'health', label: '健康监控', desc: '权限、插件与上报链路状态' },
  { id: 'logs', label: '日志', desc: '客户端上报的应用日志' },
]

// 单套 lucide 风格描边图标(16px 行内 / 20px 导航),不用 emoji
const ICONS = {
  map: '<path d="M9 3 4 5v16l5-2 6 2 5-2V3l-5 2-6-2z"/><path d="M9 3v16"/><path d="M15 5v16"/>',
  devices: '<rect x="6" y="2.5" width="12" height="19" rx="2.5"/><path d="M10.5 18.5h3"/>',
  plugins: '<rect x="3.5" y="3.5" width="7" height="7" rx="1.5"/><rect x="13.5" y="3.5" width="7" height="7" rx="1.5"/><rect x="3.5" y="13.5" width="7" height="7" rx="1.5"/><path d="M17 13.5v7M13.5 17h7"/>',
  health: '<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>',
  logs: '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/><path d="M8 13h8"/><path d="M8 17h5"/>',
  logout: '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="m16 17 5-5-5-5"/><path d="M21 12H9"/>',
}

const currentTab = ref('map')
const logsDevice = ref('')
const mapDevice = ref('')
// 地图组件被 KeepAlive 复用后,"查看"同设备二次跳转不触发 prop 变化,用自增序号强制重选+重居中
const mapSelectSeq = ref(0)
const configTarget = ref('')

const activeTab = computed(() => tabs.find(t => t.id === currentTab.value))

function openLogs(deviceId) {
  logsDevice.value = deviceId || ''
  currentTab.value = 'logs'
}

// 设备页"查看":跳地图页并选中该设备(KeepAlive 复用实例,靠 select-seq 触发重选/重居中)
function openMap(deviceId) {
  mapDevice.value = deviceId || ''
  mapSelectSeq.value++
  currentTab.value = 'map'
}

// 设备页"配置":跳插件配置页并选中该设备
function openConfig(deviceId) {
  configTarget.value = deviceId || ''
  currentTab.value = 'plugins'
}
</script>

<style scoped>
.shell {
  display: flex;
  height: 100vh;
  overflow: hidden;
}

.sidebar {
  width: var(--sidebar-w);
  flex: none;
  display: flex;
  flex-direction: column;
  background: var(--surface);
  border-right: 1px solid var(--border);
}

.brand {
  height: var(--topbar-h);
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  padding: 0 var(--sp-4);
  font-size: var(--fs-section);
  font-weight: 600;
  color: var(--text);
  border-bottom: 1px solid var(--border);
}

.brand-mark {
  width: 24px;
  height: 24px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: var(--accent);
  color: #fff;
  border-radius: var(--r-ctrl);
  font-size: var(--fs-table);
  font-weight: 600;
}

.nav {
  flex: 1;
  overflow-y: auto;
  padding: var(--sp-3);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: var(--sp-3);
  height: 36px;
  padding: 0 var(--sp-3);
  border: none;
  background: none;
  border-radius: var(--r-ctrl);
  color: var(--text-secondary);
  font-size: var(--fs-body);
  font-family: inherit;
  cursor: pointer;
  text-align: left;
  transition: background var(--motion), color var(--motion);
}
.nav-item:hover { background: var(--surface-2); color: var(--text); }
.nav-item.active {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 500;
}
.nav-item:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.nav-icon { width: 18px; height: 18px; flex: none; }

.sidebar-foot {
  flex: none;
  padding: var(--sp-3);
  border-top: 1px solid var(--border);
}
.logout {
  width: 100%;
  color: var(--text-secondary);
  text-decoration: none;
}

.content {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.topbar {
  height: var(--topbar-h);
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-4);
  padding: 0 var(--sp-6);
  background: var(--surface);
  border-bottom: 1px solid var(--border);
}
.page-title h1 {
  margin: 0;
  font-size: var(--fs-section);
  font-weight: 600;
  color: var(--text);
}
.page-title p {
  margin: 2px 0 0;
  font-size: var(--fs-caption);
  color: var(--text-muted);
}

.main {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: var(--sp-6);
}
/* 地图页独占视口:不滚外层,滚动只发生在地图内部历史面板 */
.main--flush {
  padding: 0;
  overflow: hidden;
}
</style>
