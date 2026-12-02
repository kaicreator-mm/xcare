<template>
  <div class="device-logs">
    <div class="toolbar">
      <select class="field" v-model="selectedDevice" @change="loadLogs">
        <option value="">选择设备</option>
        <option v-for="d in devices" :key="d.device_id" :value="d.device_id">
          {{ displayName(d) }}（{{ d.app_version || '?' }}）
        </option>
      </select>
      <select class="field" v-model="level" @change="loadLogs">
        <option value="">全部级别</option>
        <option value="W">仅告警/错误</option>
        <option value="E">仅错误</option>
      </select>
      <select class="field" v-model="hours" @change="loadLogs">
        <option value="1">最近 1 小时</option>
        <option value="24">最近 1 天</option>
        <option value="168">最近 7 天</option>
      </select>
      <label class="auto"><input type="checkbox" v-model="autoRefresh" /> 自动刷新</label>
      <button class="btn btn--sm" @click="loadLogs" :disabled="!selectedDevice || loading">
        {{ loading ? '加载中…' : '刷新' }}
      </button>
      <span class="spacer"></span>
      <span class="text-muted count" v-if="selectedDevice">{{ logs.length }} 条</span>
    </div>

    <div class="card">
      <table class="data-table" v-if="logs.length">
        <thead>
          <tr><th style="width:170px">时间</th><th style="width:90px">级别</th><th>内容</th></tr>
        </thead>
        <tbody>
          <tr v-for="l in logs" :key="l.seq" :class="{ 'row-error': l.level === 'E' }">
            <td class="mono">{{ formatTime(l.ts) }}</td>
            <td>
              <span class="badge" :class="levelBadge(l.level)">{{ levelText(l.level) }}</span>
            </td>
            <td class="msg">{{ l.msg }}</td>
          </tr>
        </tbody>
      </table>
      <div v-else-if="loading" class="empty-state"><p>加载中…</p></div>
      <div v-else-if="!selectedDevice" class="empty-state">
        <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"
             stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/><path d="M8 13h8"/><path d="M8 17h5"/></svg>
        <p>选择一个设备查看其应用日志</p>
        <p class="text-muted">用于排查"重启后没反应 / 记录没更新"等问题</p>
      </div>
      <div v-else class="empty-state">
        <p>该设备暂无上报日志</p>
        <p class="text-muted">客户端需 0.3.0+,且 logLevel 不为 off</p>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted, onUnmounted, watch } from 'vue'
import api from '../api'
import { displayName, formatTime } from '../deviceDisplay'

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

function levelBadge(lv) {
  return { E: 'badge--danger', W: 'badge--warning', I: 'badge--info', D: 'badge--muted' }[lv] || 'badge--muted'
}

function levelText(lv) {
  return { E: '错误', W: '告警', I: '信息', D: '调试' }[lv] || lv
}
</script>

<style scoped>
.device-logs { min-width: 0; }

.toolbar select.field { min-width: 150px; }
.auto {
  display: inline-flex;
  align-items: center;
  gap: var(--sp-1);
  font-size: var(--fs-table);
  color: var(--text-secondary);
  cursor: pointer;
}
.auto input { accent-color: var(--accent); }
.count { font-size: var(--fs-caption); }

.msg {
  font-family: var(--mono);
  font-size: var(--fs-table);
  white-space: pre-wrap;
  word-break: break-word;
}
.row-error .msg { color: var(--danger); }
</style>
