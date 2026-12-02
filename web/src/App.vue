<template>
  <div class="app">
    <header class="header">
      <h1>xcare 位置记录管理</h1>
      <a class="logout" href="/location/v1/logout">退出登录</a>
    </header>

    <nav class="nav">
      <button :class="{ active: currentTab === 'map' }" @click="currentTab = 'map'">地图</button>
      <button :class="{ active: currentTab === 'devices' }" @click="currentTab = 'devices'">设备</button>
      <button :class="{ active: currentTab === 'plugins' }" @click="currentTab = 'plugins'">插件配置</button>
      <button :class="{ active: currentTab === 'health' }" @click="currentTab = 'health'">健康监控</button>
      <button :class="{ active: currentTab === 'logs' }" @click="currentTab = 'logs'">日志</button>
    </nav>

    <main class="main">
      <DeviceMap v-if="currentTab === 'map'" />
      <DeviceList v-else-if="currentTab === 'devices'" @view-logs="openLogs" />
      <PluginConfig v-else-if="currentTab === 'plugins'" />
      <DeviceHealth v-else-if="currentTab === 'health'" @view-logs="openLogs" />
      <DeviceLogs v-else-if="currentTab === 'logs'" :initial-device="logsDevice" />
    </main>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import DeviceMap from './components/DeviceMap.vue'
import DeviceList from './components/DeviceList.vue'
import PluginConfig from './components/PluginConfig.vue'
import DeviceHealth from './components/DeviceHealth.vue'
import DeviceLogs from './components/DeviceLogs.vue'

const currentTab = ref('map')
const logsDevice = ref('')

function openLogs(deviceId) {
  logsDevice.value = deviceId || ''
  currentTab.value = 'logs'
}
</script>

<style scoped>
.app {
  display: flex;
  flex-direction: column;
  height: 100vh;
}

.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 16px 24px;
  background: #1976d2;
  color: white;
}

.header h1 {
  margin: 0;
  font-size: 20px;
}

.logout {
  padding: 6px 16px;
  background: white;
  color: #1976d2;
  border-radius: 4px;
  text-decoration: none;
  font-size: 14px;
}

.nav {
  display: flex;
  background: #f5f5f5;
  border-bottom: 1px solid #ddd;
}

.nav button {
  padding: 12px 24px;
  background: none;
  border: none;
  cursor: pointer;
  font-size: 14px;
  color: #333;
  border-bottom: 2px solid transparent;
}

.nav button.active {
  border-bottom-color: #1976d2;
  color: #1976d2;
  font-weight: bold;
  background: white;
}

.main {
  flex: 1;
  overflow: auto;
}
</style>
