<template>
  <div class="device-logs">
    <div class="controls">
      <select v-model="selectedDevice" @change="loadLogs">
        <option value="">选择设备</option>
        <option v-for="d in devices" :key="d.device_id" :value="d.device_id">
          {{ d.name || d.device_id.substring(0, 12) }}…（{{ d.app_version || '?' }}）
        </option>
      </select>
      <select v-model="level" @change="loadLogs">
        <option value="">全部级别</option>
        <option value="W">仅告警/错误</option>
        <option value="E">仅错误</option>
      </select>
      <select v-model="hours" @change="loadLogs">
        <option value="1">最近 1 小时</option>
        <option value="24" selected>最近 1 天</option>
        <option value="168">最近 7 天</option>
      </select>
      <label class="auto"><input type="checkbox" v-model="autoRefresh" /> 自动刷新</label>
      <button @click="loadLogs">刷新</button>
      <span class="count" v-if="selectedDevice">{{ logs.length }} 条</span>
    </div>

    <div v-if="!selectedDevice" class="empty">选择一个设备查看其应用日志(用于排查“重启后没反应 / 记录没更新”等)</div>
    <div v-else-if="loading" class="empty">加载中…</div>
    <div v-else-if="logs.length === 0" class="empty">该设备暂无上报日志（客户端需 0.3.0+，且 logLevel 不为 off）</div>
    <table v-else>
      <thead>
        <tr><th>时间</th><th>级别</th><th>内容</th></tr>
      </thead>
      <tbody>
        <tr v-for="l in logs" :key="l.seq" :class="'lv-' + l.level">
          <td class="ts">{{ formatTime(l.ts) }}</td>
          <td><span class="badge">{{ l.level }}</span></td>
          <td class="msg">{{ l.msg }}</td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<script setup>
import { ref, onMounted, onUnmounted, watch } from 'vue'
import api from '../api'

const props = defineProps({ initialDevice: { type: String, default: '' } })

const devices = ref([])
const selectedDevice = ref('')
const level = ref('')
const hours = ref('24')
const logs = ref([])
const loading = ref(false)
const autoRefresh = ref(false)
let timer = null

onMounted(async () => {
  await loadDevices()
  if (props.initialDevice) {
    selectedDevice.value = props.initialDevice
    await loadLogs()
  }
})

onUnmounted(() => stopTimer())

watch(autoRefresh, (on) => {
  stopTimer()
  if (on) timer = setInterval(loadLogs, 15000)
})

function stopTimer() {
  if (timer) { clearInterval(timer); timer = null }
}

async function loadDevices() {
  try {
    const resp = await api.get('/devices')
    devices.value = resp.data.devices || []
  } catch (e) {
    console.error('load devices failed:', e)
  }
}

async function loadLogs() {
  if (!selectedDevice.value) { logs.value = []; return }
  loading.value = true
  try {
    const since = Date.now() - parseInt(hours.value) * 3600000
    const resp = await api.get(`/devices/${selectedDevice.value}/logs`, {
      params: { since, level: level.value, limit: 500 }
    })
    logs.value = resp.data.logs || []
  } catch (e) {
    console.error('load logs failed:', e)
  } finally {
    loading.value = false
  }
}

function formatTime(ms) {
  if (!ms) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}
</script>

<style scoped>
.device-logs {
  padding: 16px;
  overflow: auto;
}

.controls {
  display: flex;
  gap: 12px;
  align-items: center;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.controls select,
.controls button {
  padding: 6px 12px;
  border: 1px solid #ddd;
  border-radius: 4px;
  background: white;
  color: #333;
}

.auto {
  font-size: 14px;
  color: #333;
}

.count {
  color: #666;
  font-size: 14px;
}

table {
  width: 100%;
  border-collapse: collapse;
  background: white;
}

th, td {
  padding: 8px 12px;
  text-align: left;
  border-bottom: 1px solid #eee;
  vertical-align: top;
}

th {
  background: #f5f5f5;
}

.ts {
  white-space: nowrap;
  color: #666;
  font-variant-numeric: tabular-nums;
}

.msg {
  font-family: ui-monospace, 'Cascadia Code', monospace;
  font-size: 13px;
  white-space: pre-wrap;
  word-break: break-word;
}

.badge {
  display: inline-block;
  width: 20px;
  text-align: center;
  border-radius: 3px;
  font-size: 12px;
  font-weight: bold;
}

.lv-E .badge { background: #ffebee; color: #d32f2f; }
.lv-W .badge { background: #fff3e0; color: #f57c00; }
.lv-I .badge { background: #e3f2fd; color: #1976d2; }
.lv-D .badge { background: #f5f5f5; color: #999; }

.lv-E { background: #fff5f5; }

.empty {
  padding: 40px;
  text-align: center;
  color: #999;
}
</style>
