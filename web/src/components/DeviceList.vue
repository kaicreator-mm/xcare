<template>
  <div class="device-list">
    <div class="toolbar">
      <span class="text-muted count">共 {{ devices.length }} 台设备</span>
      <span class="spacer"></span>
      <button class="btn btn--sm" @click="loadDevices" :disabled="loading">
        <svg class="ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"
             stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 1 1-2.64-6.36"/><path d="M21 3v6h-6"/></svg>
        {{ loading ? '加载中…' : '刷新' }}
      </button>
    </div>

    <div class="card">
      <table class="data-table" v-if="devices.length">
        <thead>
          <tr>
            <th>状态</th>
            <th>设备</th>
            <th>昵称</th>
            <th>客户端</th>
            <th>最后上报</th>
            <th class="num">定位点数</th>
            <th>最近定位</th>
            <th class="num">坐标</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="d in devices" :key="d.device_id">
            <td>
              <span class="badge" :class="isOffline(d) ? 'badge--warning' : 'badge--ok'">
                {{ isOffline(d) ? '离线' : '在线' }}
              </span>
            </td>
            <td class="device-cell">
              <div class="name">{{ displayName(d) }}</div>
              <div class="sub mono">{{ shortId(d.device_id) }}<template v-if="d.name && d.name !== d.nickname"> · {{ d.name }}</template></div>
            </td>
            <td class="nick-cell">
              <template v-if="editingId !== d.device_id">
                <span class="nick-text" :class="{ 'text-muted': !d.nickname }">{{ d.nickname || '未设置' }}</span>
                <button class="btn btn--sm icon-btn" title="编辑昵称" @click="startEdit(d)">
                  <svg class="ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"
                       stroke-linecap="round" stroke-linejoin="round"><path d="M17 3a2.85 2.85 0 1 1 4 4L7.5 20.5 2 22l1.5-5.5Z"/></svg>
                </button>
              </template>
              <template v-else>
                <input
                  ref="nickInput"
                  class="field nick-input"
                  v-model="editValue"
                  maxlength="64"
                  placeholder="设备昵称,留空清除"
                  @keyup.enter="saveNickname(d)"
                  @keyup.esc="cancelEdit"
                />
                <button class="btn btn--sm btn--primary" :disabled="saving" @click="saveNickname(d)">保存</button>
                <button class="btn btn--sm" @click="cancelEdit">取消</button>
              </template>
            </td>
            <td class="mono">{{ d.app_version || '—' }}<span class="text-muted" v-if="d.android_sdk"> · SDK {{ d.android_sdk }}</span></td>
            <td>{{ formatTime(d.last_seen) }}</td>
            <td class="num">{{ d.point_count }}</td>
            <td>{{ formatTime(d.last_ts) }}</td>
            <td class="num mono">{{ formatCoord(d.lat) }}, {{ formatCoord(d.lon) }}</td>
            <td class="actions">
              <button class="btn btn--sm" @click="$emit('view-map', d.device_id)">查看</button>
              <button class="btn btn--sm" @click="$emit('open-config', d.device_id)">配置</button>
              <button class="btn btn--sm" @click="$emit('view-logs', d.device_id)">日志</button>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else-if="!loading" class="empty-state">
        <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"
             stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="2.5" width="12" height="19" rx="2.5"/><path d="M10.5 18.5h3"/></svg>
        <p>还没有设备上报位置数据</p>
        <p class="text-muted">在 Android 客户端配置服务器地址后,设备会自动出现在这里</p>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, nextTick, onMounted } from 'vue'
import api from '../api'
import { displayName, shortId, formatTime, formatCoord } from '../deviceDisplay'

const devices = ref([])
const loading = ref(false)
const editingId = ref('')
const editValue = ref('')
const saving = ref(false)
const nickInput = ref(null)

defineEmits(['view-logs', 'view-map', 'open-config'])

onMounted(loadDevices)

async function loadDevices() {
  loading.value = true
  try {
    const resp = await api.get('/devices')
    devices.value = resp.data.devices || []
  } catch (e) {
    console.error('load devices failed:', e)
  } finally {
    loading.value = false
  }
}

function isOffline(device) {
  return Date.now() - device.last_seen > 2 * 3600000 // 2 小时未上报视为离线
}

function startEdit(device) {
  editingId.value = device.device_id
  editValue.value = device.nickname || ''
  // ref 位于 v-for 内,Vue 收集为数组
  nextTick(() => (Array.isArray(nickInput.value) ? nickInput.value[nickInput.value.length - 1] : nickInput.value)?.focus())
}

function cancelEdit() {
  editingId.value = ''
  editValue.value = ''
}

async function saveNickname(device) {
  saving.value = true
  try {
    const resp = await api.post(`/devices/${device.device_id}/nickname`, { nickname: editValue.value })
    device.nickname = resp.data.nickname ?? editValue.value.trim()
    cancelEdit()
  } catch (e) {
    console.error('save nickname failed:', e)
    const msg = e.response?.data?.error?.message || '保存失败,请重试'
    window.alert(msg)
  } finally {
    saving.value = false
  }
}
</script>

<style scoped>
.device-list .card { overflow-x: auto; }
.device-cell { min-width: 170px; }
.device-cell .name {
  font-weight: 500;
  color: var(--text);
  white-space: nowrap;
}
.device-cell .sub {
  font-size: var(--fs-caption);
  color: var(--text-muted);
  margin-top: 2px;
  white-space: nowrap;
}
.data-table td:not(.device-cell):not(.nick-cell):not(.actions) { white-space: nowrap; }

.nick-cell {
  min-width: 200px;
}
.nick-cell {
  display: flex;
  align-items: center;
  gap: var(--sp-2);
}
.nick-text { max-width: 160px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.nick-input { width: 160px; height: var(--ctrl-h-sm); font-size: var(--fs-table); }
.icon-btn { padding: 0 var(--sp-1); }
.ic { width: 14px; height: 14px; flex: none; }

.actions { white-space: nowrap; }
.count { font-size: var(--fs-table); }
</style>
