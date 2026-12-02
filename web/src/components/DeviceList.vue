<template>
  <div class="device-list">
    <table>
      <thead>
        <tr>
          <th>设备 ID</th>
          <th>名称</th>
          <th>版本</th>
          <th>Android</th>
          <th>最后上报</th>
          <th>定位点数</th>
          <th>最近定位</th>
          <th>坐标</th>
          <th>操作</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="d in devices" :key="d.device_id" :class="{ offline: isOffline(d) }">
          <td>{{ d.device_id.substring(0, 8) }}…</td>
          <td>{{ d.name || '—' }}</td>
          <td>{{ d.app_version || '—' }}</td>
          <td>{{ d.android_sdk || '—' }}</td>
          <td>{{ formatTime(d.last_seen) }}</td>
          <td>{{ d.point_count }}</td>
          <td>{{ formatTime(d.last_ts) }}</td>
          <td>{{ d.lat?.toFixed(5) }}, {{ d.lon?.toFixed(5) }}</td>
          <td>
            <button @click="viewDevice(d)">查看</button>
            <button @click="configDevice(d)">配置</button>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import axios from 'axios'

const props = defineProps({
  token: String
})

const devices = ref([])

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

function isOffline(device) {
  return Date.now() - device.last_seen > 2 * 3600000 // 2 小时未上报视为离线
}

function formatTime(ms) {
  if (!ms) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}

function viewDevice(device) {
  // 切换到地图标签页并选中该设备
  // TODO: 实现设备详情查看
}

function configDevice(device) {
  // 切换到插件配置标签页并选中该设备
  // TODO: 实现设备配置
}
</script>

<style scoped>
.device-list {
  padding: 16px;
  overflow: auto;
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

tr.offline {
  background: #fff3e0;
}

tr.offline td {
  color: #e65100;
}

button {
  padding: 4px 12px;
  margin-right: 4px;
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
</style>
