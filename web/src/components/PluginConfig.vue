<template>
  <div class="plugin-config">
    <div class="toolbar">
      <label class="field-label" for="pc-device">设备</label>
      <select id="pc-device" class="field device-select" v-model="selectedDevice" @change="loadPlugins">
        <option value="">选择设备</option>
        <option v-for="d in devices" :key="d.device_id" :value="d.device_id">{{ displayName(d) }}</option>
      </select>
      <span class="spacer"></span>
      <span class="text-muted hint" v-if="selectedDevice">留空的采集频率跟随全局记录间隔</span>
    </div>

    <div class="card" v-if="selectedDevice">
      <table class="data-table" v-if="plugins.length">
        <thead>
          <tr>
            <th>插件</th>
            <th>版本</th>
            <th>状态</th>
            <th>最后运行</th>
            <th class="num">失败次数</th>
            <th class="num">采集频率(分钟)</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="p in plugins" :key="p.name" :class="{ 'row-muted': p.disabled }">
            <td class="plugin-name">{{ p.name }}</td>
            <td class="mono">v{{ p.version }}</td>
            <td>
              <span class="badge" :class="statusBadge(p)">{{ statusText(p) }}</span>
            </td>
            <td class="mono">{{ formatTime(p.lastRunAt) }}</td>
            <td class="num" :class="{ 'text-danger': p.fail > 0 }">{{ p.fail }}</td>
            <td class="num">
              <input
                class="field interval-input"
                v-model.number="p.intervalMinutes"
                type="number" min="1" max="1440" placeholder="全局"
                @change="updateConfig(p)"
              />
            </td>
            <td>
              <button class="btn btn--sm" @click="togglePlugin(p)">{{ p.disabled ? '启用' : '禁用' }}</button>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="empty-state">
        <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"
             stroke-linecap="round" stroke-linejoin="round"><rect x="3.5" y="3.5" width="7" height="7" rx="1.5"/><rect x="13.5" y="3.5" width="7" height="7" rx="1.5"/><rect x="3.5" y="13.5" width="7" height="7" rx="1.5"/><path d="M17 13.5v7M13.5 17h7"/></svg>
        <p>该设备暂无插件配置记录</p>
        <p class="text-muted">有生效值(开关/频率覆盖)的插件会显示在这里,其余跟随全局设置</p>
      </div>
    </div>

    <div class="card" v-else>
      <div class="empty-state">
        <svg width="40" height="40" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"
             stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="2.5" width="12" height="19" rx="2.5"/><path d="M10.5 18.5h3"/></svg>
        <p>请先选择一个设备</p>
        <p class="text-muted">或在设备页点击"配置"直达该设备的插件设置</p>
      </div>
    </div>

    <transition name="fade">
      <div class="toast" v-if="toast">{{ toast }}</div>
    </transition>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import api from '../api'
import { displayName, formatTime } from '../deviceDisplay'

const props = defineProps({
  initialDevice: { type: String, default: '' }
})

const devices = ref([])
const selectedDevice = ref('')
const plugins = ref([])
const toast = ref('')
let toastTimer = null

onMounted(async () => {
  await loadDevices()
  // 设备页"配置"跳转过来:直接选中该设备并拉取插件
  if (props.initialDevice && devices.value.some(d => d.device_id === props.initialDevice)) {
    selectedDevice.value = props.initialDevice
    await loadPlugins()
  }
})

async function loadDevices() {
  try {
    const resp = await api.get('/devices')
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
    const resp = await api.get(`/devices/${selectedDevice.value}/plugins`)
    // 服务器只回"有生效值"的插件;空 = 跟随全局记录间隔(placeholder 提示)
    plugins.value = (resp.data.plugins || []).map(p => ({
      ...p,
      intervalMinutes: p.intervalMinutes ?? null
    }))
  } catch (e) {
    console.error('load plugins failed:', e)
    showToast('插件配置加载失败')
  }
}

function statusText(p) {
  if (p.disabled) return '已停用'
  if (p.fail > 0) return '有失败'
  return '正常'
}

function statusBadge(p) {
  if (p.disabled) return 'badge--muted'
  if (p.fail > 0) return 'badge--danger'
  return 'badge--ok'
}

async function updateConfig(plugin) {
  try {
    const iv = Math.trunc(Number(plugin.intervalMinutes))
    await api.post(`/devices/${selectedDevice.value}/plugins/${plugin.name}/config`, {
      enabled: !plugin.disabled,
      intervalMinutes: iv > 0 ? iv : 0
    })
    showToast(`「${plugin.name}」采集频率已更新`)
  } catch (e) {
    console.error('update config failed:', e)
    showToast('保存失败,请重试')
  }
}

async function togglePlugin(plugin) {
  try {
    const iv = Math.trunc(Number(plugin.intervalMinutes))
    await api.post(`/devices/${selectedDevice.value}/plugins/${plugin.name}/config`, {
      enabled: plugin.disabled,
      intervalMinutes: iv > 0 ? iv : 0
    })
    plugin.disabled = !plugin.disabled
    showToast(`「${plugin.name}」已${plugin.disabled ? '停用' : '启用'}`)
  } catch (e) {
    console.error('toggle plugin failed:', e)
    showToast('操作失败,请重试')
  }
}

function showToast(msg) {
  toast.value = msg
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = '' }, 2200)
}
</script>

<style scoped>
.plugin-config { position: relative; }
.field-label {
  font-size: var(--fs-table);
  color: var(--text-secondary);
}
.device-select { min-width: 240px; }
.hint { font-size: var(--fs-caption); }

.plugin-name { font-weight: 500; }
.row-muted td { color: var(--text-muted); }
.row-muted .plugin-name { font-weight: 400; }
.text-danger { color: var(--danger); }

.interval-input {
  width: 96px;
  height: var(--ctrl-h-sm);
  font-family: var(--mono);
  text-align: right;
}

.toast {
  position: fixed;
  bottom: var(--sp-6);
  left: 50%;
  transform: translateX(-50%);
  z-index: 1000;
  padding: var(--sp-2) var(--sp-4);
  background: var(--gray-900);
  color: #fff;
  font-size: var(--fs-table);
  border-radius: var(--r-ctrl);
  box-shadow: var(--shadow-pop);
}
.fade-enter-active, .fade-leave-active { transition: opacity var(--motion); }
.fade-enter-from, .fade-leave-to { opacity: 0; }
</style>
