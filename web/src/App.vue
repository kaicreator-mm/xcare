<template>
  <div class="app">
    <header class="header">
      <h1>位置记录管理</h1>
      <div class="token-input">
        <input v-model="adminToken" type="password" placeholder="管理令牌" @change="saveToken" />
        <button @click="saveToken">保存</button>
      </div>
    </header>

    <nav class="nav">
      <button :class="{ active: currentTab === 'map' }" @click="currentTab = 'map'">地图</button>
      <button :class="{ active: currentTab === 'devices' }" @click="currentTab = 'devices'">设备</button>
      <button :class="{ active: currentTab === 'plugins' }" @click="currentTab = 'plugins'">插件配置</button>
      <button :class="{ active: currentTab === 'health' }" @click="currentTab = 'health'">健康监控</button>
    </nav>

    <main class="main">
      <DeviceMap v-if="currentTab === 'map'" :token="adminToken" />
      <DeviceList v-else-if="currentTab === 'devices'" :token="adminToken" />
      <PluginConfig v-else-if="currentTab === 'plugins'" :token="adminToken" />
      <DeviceHealth v-else-if="currentTab === 'health'" :token="adminToken" />
    </main>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import DeviceMap from './components/DeviceMap.vue'
import DeviceList from './components/DeviceList.vue'
import PluginConfig from './components/PluginConfig.vue'
import DeviceHealth from './components/DeviceHealth.vue'

const currentTab = ref('map')
const adminToken = ref(localStorage.getItem('location_admin_token') || '')

function saveToken() {
  localStorage.setItem('location_admin_token', adminToken.value)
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

.token-input {
  display: flex;
  gap: 8px;
}

.token-input input {
  padding: 6px 12px;
  border: none;
  border-radius: 4px;
  width: 200px;
}

.token-input button {
  padding: 6px 16px;
  background: white;
  color: #1976d2;
  border: none;
  border-radius: 4px;
  cursor: pointer;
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
