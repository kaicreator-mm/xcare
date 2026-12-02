<template>
  <div class="device-health">
    <div class="toolbar">
      <div class="card metrics">
        <span class="metric"><span class="m-label">总设备</span><span class="m-value num">{{ devices.length }}</span></span>
        <span class="metric"><span class="m-label">在线</span><span class="m-value num ok">{{ onlineCount }}</span></span>
        <span class="metric"><span class="m-label">离线</span><span class="m-value num warn">{{ offlineCount }}</span></span>
        <span class="metric"><span class="m-label">异常</span><span class="m-value num err">{{ errorCount }}</span></span>
        <span class="metric"><span class="m-label">无诊断</span><span class="m-value num muted">{{ noDiagCount }}</span></span>
      </div>
      <span class="spacer"></span>
      <span class="text-muted hint">每 30 秒自动刷新</span>
      <button class="btn btn--sm" @click="loadDevices">刷新</button>
    </div>

    <div class="card">
      <table class="data-table" v-if="devices.length">
        <thead>
          <tr>
            <th>设备</th>
            <th>状态</th>
            <th>最后上报</th>
            <th>权限</th>
            <th>插件</th>
            <th class="num">待上报</th>
            <th>问题 / 操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="d in devices" :key="d.device_id">
            <td class="device-cell">
              <div class="name">{{ displayName(d) }}</div>
              <div class="sub mono">{{ shortId(d.device_id) }}</div>
            </td>
            <td>
              <span class="badge" :class="statusBadge(d)">{{ statusText(d) }}</span>
            </td>
            <td class="mono">{{ formatTime(d.last_seen) }}</td>
            <td>
              <template v-if="hasDiag(d)">
                <span class="perm" :class="d.diag?.bgLoc ? 'ok' : 'bad'">{{ d.diag?.bgLoc ? '始终允许 ✓' : '始终允许 ✗' }}</span>
                <span class="perm" :class="d.diag?.battExempt ? 'ok' : 'bad'">{{ d.diag?.battExempt ? '电池豁免 ✓' : '电池豁免 ✗' }}</span>
              </template>
              <span v-else class="perm none">无诊断信息</span>
            </td>
            <td class="plugins-cell">
              <span v-if="!(d.diag?.plugins || []).length" class="text-muted">—</span>
              <span
                v-for="p in d.diag?.plugins || []"
                :key="p.name"
                class="badge plugin-badge"
                :class="p.disabled ? 'badge--muted' : p.fail > 0 ? 'badge--danger' : 'badge--ok'"
              >{{ p.name }}{{ p.disabled ? ' 停用' : p.fail > 0 ? ' 失败' : '' }}</span>
            </td>
            <td class="num">{{ (d.diag?.pendingPoints || 0) + (d.diag?.pendingRecords || 0) }}</td>
            <td class="issues">
              <span v-if="isOffline(d)" class="badge badge--warning">离线</span>
              <template v-else-if="!hasDiag(d)">
                <span class="badge badge--info">无诊断信息(客户端未上报 diag)</span>
              </template>
              <template v-else>
                <span v-if="!d.diag?.bgLoc" class="badge badge--danger">无后台定位</span>
                <span v-if="hasPluginErrors(d)" class="badge badge--danger">插件失败</span>
                <span v-if="!hasErrors(d)" class="text-muted">—</span>
              </template>
              <button class="btn btn--sm" @click="$emit('view-logs', d.device_id)">日志</button>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="empty-state">
        <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"
             stroke-linecap="round" stroke-linejoin="round"><path d="M22 12h-4l-3 9L9 3l-3 9H2"/></svg>
        <p>暂无设备上报诊断信息</p>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted } from 'vue'
import api from '../api'
import { displayName, shortId, formatTime } from '../deviceDisplay'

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

function statusBadge(device) {
  if (isOffline(device)) return 'badge--warning'
  if (!hasDiag(device)) return 'badge--info'
  if (hasErrors(device)) return 'badge--danger'
  return 'badge--ok'
}

function statusText(device) {
  if (isOffline(device)) return '离线'
  if (!hasDiag(device)) return '无诊断'
  if (hasErrors(device)) return '异常'
  return '正常'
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
.device-health { min-width: 0; }

/* 状态计数条:一行紧凑指标,不做大 KPI 卡 */
.metrics {
  display: inline-flex;
  align-items: stretch;
}
.metric {
  display: flex;
  align-items: baseline;
  gap: var(--sp-2);
  padding: 0 var(--sp-4);
  height: var(--ctrl-h);
  align-items: center;
}
.metric + .metric { border-left: 1px solid var(--border); }
.m-label { font-size: var(--fs-caption); color: var(--text-muted); }
.m-value { font-size: var(--fs-section); font-weight: 600; }
.m-value.ok { color: var(--success); }
.m-value.warn { color: var(--warning); }
.m-value.err { color: var(--danger); }
.m-value.muted { color: var(--text-muted); }

.hint { font-size: var(--fs-caption); }

.device-cell .name { font-weight: 500; }
.device-cell .sub { font-size: var(--fs-caption); color: var(--text-muted); margin-top: 2px; }

.perm { display: inline-block; font-size: var(--fs-caption); margin-right: var(--sp-2); white-space: nowrap; }
.perm.ok { color: var(--success); }
.perm.bad { color: var(--danger); font-weight: 500; }
.perm.none { color: var(--text-muted); }

.plugins-cell { max-width: 260px; }
.plugin-badge { margin: 2px var(--sp-1) 2px 0; }

.issues { white-space: nowrap; }
.issues .badge { margin-right: var(--sp-1); }
</style>
