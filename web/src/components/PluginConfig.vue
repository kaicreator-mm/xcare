<template>
  <div class="plugin-config">
    <div class="device-selector">
      <select v-model="selectedDevice" @change="loadPlugins">
        <option value="">选择设备</option>
        <option v-for="d in devices" :key="d.device_id" :value="d.device_id">{{ d.name || d.device_id }}</option>
      </select>
    </div>

    <div v-if="selectedDevice" class="plugins">
      <h3>{{ getDeviceName(selectedDevice) }} 的插件配置</h3>
      <table>
        <thead>
          <tr>
            <th>插件名</th>
            <th>版本</th>
            <th>状态</th>
            <th>最后运行</th>
            <th>失败次数</th>
            <th>采集频率（分钟）</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="p in plugins" :key="p.name" :class="{ disabled: p.disabled }">
            <td>{{ p.name }}</td>
            <td>v{{ p.version }}</td>
            <td>
              <span :class="{ error: p.fail > 0, disabled: p.disabled }">
                {{ p.disabled ? '已停用' : p.fail > 0 ? '失败' : '正常' }}
              </span>
            </td>
            <td>{{ formatTime(p.lastRunAt) }}</td>
            <td>{{ p.fail }}</td>
            <td>
              <input v-model.number="p.intervalMinutes" type="number" min="1" max="1440" @change="updateConfig(p)" />
            </td>
            <td>
              <button @click="togglePlugin(p)">{{ p.disabled ? '启用' : '禁用' }}</button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-else class="empty">
      请选择一个设备
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import axios from 'axios'

const props = defineProps({
  token: String
})

const devices = ref([])
const selectedDevice = ref('')
const plugins = ref([])

onMounted(async () => {
  await loadDevices()
})

async function loadDevices() {
  try {
    const resp = await axios.get('/location/v1/devices', {
      headers: { Authorization: `Bearer ${props.token}` }
    })
    devices.value = resp.data.devices || []
  } catch (e) {
    console.error('load devices failed:', e)
  }
}

async function loadPlugins() {
  if (!selectedDevice.value) {
    plugins.value = []
    return
  }

  try {
    const resp = await axios.get(`/location/v1/devices/${selectedDevice.value}/plugins`, {
      headers: { Authorization: `Bearer ${props.token}` }
    })
    plugins.value = (resp.data.plugins || []).map(p => ({
      ...p,
      intervalMinutes: p.intervalMinutes || 15
    }))
  } catch (e) {
    console.error('load plugins failed:', e)
  }
}

async function updateConfig(plugin) {
  try {
    await axios.post(`/location/v1/devices/${selectedDevice.value}/plugins/${plugin.name}/config`, {
      enabled: !plugin.disabled,
      intervalMinutes: plugin.intervalMinutes
    }, {
      headers: { Authorization: `Bearer ${props.token}` }
    })
    console.log('config updated:', plugin.name)
  } catch (e) {
    console.error('update config failed:', e)
  }
}

async function togglePlugin(plugin) {
  try {
    await axios.post(`/location/v1/devices/${selectedDevice.value}/plugins/${plugin.name}/config`, {
      enabled: plugin.disabled,
      intervalMinutes: plugin.intervalMinutes
    }, {
      headers: { Authorization: `Bearer ${props.token}` }
    })
    plugin.disabled = !plugin.disabled
  } catch (e) {
    console.error('toggle plugin failed:', e)
  }
}

function getDeviceName(deviceId) {
  const device = devices.value.find(d => d.device_id === deviceId)
  return device?.name || deviceId
}

function formatTime(ms) {
  if (!ms) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}
</script>

<style scoped>
.plugin-config {
  padding: 16px;
}

.device-selector {
  margin-bottom: 16px;
}

.device-selector select {
  padding: 8px 16px;
  border: 1px solid #ddd;
  border-radius: 4px;
  font-size: 14px;
}

.plugins h3 {
  margin-bottom: 16px;
}

table {
  width: 100%;
  border-collapse: collapse;
  background: white;
}

th, td {
  padding: 12px;
  text-align: left;
  border-bottom: 1px solid #ddd;
}

th {
  background: #f5f5f5;
  font-weight: bold;
}

tr.disabled {
  background: #f5f5f5;
  color: #999;
}

.error {
  color: #d32f2f;
}

.disabled {
  color: #999;
}

input[type="number"] {
  width: 80px;
  padding: 4px 8px;
  border: 1px solid #ddd;
  border-radius: 4px;
}

button {
  padding: 4px 12px;
  border: 1px solid #1976d2;
  background: white;
  color: #1976d2;
  border-radius: 4px;
  cursor: pointer;
}

button:hover {
  background: #1976d2;
  color: white;
}

.empty {
  padding: 40px;
  text-align: center;
  color: #999;
}
</style>
