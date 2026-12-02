<template>
  <div class="device-health">
    <div class="summary">
      <div class="stat">
        <span class="label">总设备数</span>
        <span class="value">{{ devices.length }}</span>
      </div>
      <div class="stat online">
        <span class="label">在线</span>
        <span class="value">{{ onlineCount }}</span>
      </div>
      <div class="stat offline">
        <span class="label">离线</span>
        <span class="value">{{ offlineCount }}</span>
      </div>
      <div class="stat error">
        <span class="label">异常</span>
        <span class="value">{{ errorCount }}</span>
      </div>
      <div class="stat warn">
        <span class="label">无诊断</span>
        <span class="value">{{ noDiagCount }}</span>
      </div>
    </div>

    <table>
      <thead>
        <tr>
          <th>设备 ID</th>
          <th>名称</th>
          <th>状态</th>
          <th>最后上报</th>
          <th>权限状态</th>
          <th>插件状态</th>
          <th>待上报</th>
          <th>问题</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="d in devices" :key="d.device_id" :class="getDeviceClass(d)">
          <td>{{ d.device_id.substring(0, 8) }}…</td>
          <td>{{ d.name || '—' }}</td>
          <td>
            <span :class="getStatusClass(d)">{{ getStatusText(d) }}</span>
          </td>
          <td>{{ formatTime(d.last_seen) }}</td>
          <td>
            <template v-if="hasDiag(d)">
              <span v-if="d.diag?.bgLoc" class="ok">始终允许✓</span>
              <span v-else class="error">始终允许✗</span>
              <span v-if="d.diag?.battExempt" class="ok">电池豁免✓</span>
              <span v-else class="error">电池豁免✗</span>
            </template>
            <span v-else class="warn">无诊断信息</span>
          </td>
          <td>
            <span v-for="p in d.diag?.plugins" :key="p.name" :class="{ error: p.fail > 0 || p.disabled }">
              {{ p.name }}{{ p.disabled ? '(停用)' : p.fail > 0 ? '(失败)' : '' }}
            </span>
          </td>
          <td>{{ (d.diag?.pendingPoints || 0) + (d.diag?.pendingRecords || 0) }}</td>
          <td>
            <span v-if="isOffline(d)" class="error">离线</span>
            <template v-else-if="!hasDiag(d)">
              <span class="warn">无诊断信息(客户端未上报 diag)</span>
            </template>
            <template v-else>
              <span v-if="!d.diag?.bgLoc" class="error">无后台定位</span>
              <span v-if="hasPluginErrors(d)" class="error">插件失败</span>
            </template>
            <button class="logs-btn" @click="$emit('view-logs', d.device_id)">日志</button>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted } from 'vue'
import api from '../api'

const devices = ref([])
defineEmits(['view-logs'])

const onlineCount = computed(() => devices.value.filter(d => !isOffline(d)).length)
const offlineCount = computed(() => devices.value.filter(d => isOffline(d)).length)
// 异常只统计"在线且 diag 坐实了问题"的设备;无诊断信息单列,不与设备故障混在一起
const errorCount = computed(() => devices.value.filter(d => !isOffline(d) && hasDiag(d) && hasErrors(d)).length)
const noDiagCount = computed(() => devices.value.filter(d => !isOffline(d) && !hasDiag(d)).length)

onMounted(async () => {
  await loadDevices()
  startAutoRefresh()
})

async function loadDevices() {
  try {
    const resp = await api.get('/devices')
    devices.value = resp.data.devices || []
  } catch (e) {
    console.error('load devices failed:', e)
  }
}

function isOffline(device) {
  return Date.now() - device.last_seen > 2 * 3600000
}

function hasDiag(device) {
  return device.diag && Object.keys(device.diag).length > 0
}

function hasErrors(device) {
  return !device.diag?.bgLoc || hasPluginErrors(device)
}

function hasPluginErrors(device) {
  return device.diag?.plugins?.some(p => p.fail > 0 || p.disabled)
}

function getDeviceClass(device) {
  return {
    offline: isOffline(device),
    error: !isOffline(device) && hasDiag(device) && hasErrors(device)
  }
}

function getStatusClass(device) {
  if (isOffline(device)) return 'error'
  if (!hasDiag(device)) return 'warning'
  if (hasErrors(device)) return 'warning'
  return 'ok'
}

function getStatusText(device) {
  if (isOffline(device)) return '离线'
  if (!hasDiag(device)) return '无诊断'
  if (hasErrors(device)) return '异常'
  return '正常'
}

function formatTime(ms) {
  if (!ms) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}

let refreshTimer = null
function startAutoRefresh() {
  refreshTimer = setInterval(loadDevices, 30000)
}

onUnmounted(() => {
  // 组件随 tab 切换销毁重建,不清理会每切一次多一个轮询定时器
  if (refreshTimer) clearInterval(refreshTimer)
})
</script>

<style scoped>
.device-health {
  padding: 16px;
}

.summary {
  display: flex;
  gap: 24px;
  margin-bottom: 24px;
}

.stat {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 16px 24px;
  background: #f5f5f5;
  border-radius: 8px;
}

.stat .label {
  font-size: 12px;
  color: #666;
  margin-bottom: 4px;
}

.stat .value {
  font-size: 24px;
  font-weight: bold;
}

.stat.online .value {
  color: #388e3c;
}

.stat.offline .value {
  color: #f57c00;
}

.stat.error .value {
  color: #d32f2f;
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

tr.error {
  background: #ffebee;
}

.ok {
  color: #388e3c;
}

.warning {
  color: #f57c00;
}

.error {
  color: #d32f2f;
}
.stat.warn .value {
  color: #9e9e9e;
}

.logs-btn {
  margin-left: 8px;
  padding: 2px 8px;
  border: 1px solid #1976d2;
  background: white;
  color: #1976d2;
  border-radius: 4px;
  cursor: pointer;
  font-size: 12px;
}
</style>
