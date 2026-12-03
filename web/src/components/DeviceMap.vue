<template>
  <div class="device-map">
    <div class="toolbar">
      <select class="field" v-model="selectedDevice">
        <option value="">全部设备</option>
        <option v-for="d in devices" :key="d.device_id" :value="d.device_id">{{ displayName(d) }}</option>
      </select>
      <select class="field" v-model="trajectoryHours">
        <option value="1">最近 1 小时</option>
        <option value="24">最近 1 天</option>
        <option value="168">最近 7 天</option>
      </select>
      <select class="field" v-model="mapType" @change="switchMapType">
        <option value="google">Google Maps</option>
        <option value="leaflet">Leaflet (OpenStreetMap)</option>
      </select>
      <button class="btn btn--sm" :disabled="!lastTrajectoryBounds" @click="fitTrajectory">适配轨迹</button>
      <span class="spacer"></span>
      <span class="text-muted hint" v-if="selectedDevice && totalPoints">
        范围 {{ totalPoints }} 点 · 当前缩放绘制 {{ drawnPoints }} 组（相邻合并后）
      </span>
      <button class="btn btn--sm" @click="refresh">刷新</button>
    </div>

    <div class="map-wrap">
      <div ref="mapEl" class="map"></div>
      <div class="info-card card" v-if="selectedInfo">
        <div class="info-head">
          <span class="info-name">{{ displayName(selectedInfo) }}</span>
          <span class="badge" :class="isOffline(selectedInfo) ? 'badge--warning' : 'badge--ok'">
            {{ isOffline(selectedInfo) ? '离线' : '在线' }}
          </span>
        </div>
        <dl>
          <dt>最后上报</dt><dd>{{ formatTime(selectedInfo.last_seen) }}</dd>
          <dt>最后位置</dt><dd class="mono">{{ formatCoord(selectedInfo.lat) }}, {{ formatCoord(selectedInfo.lon) }}</dd>
          <dt>精度</dt><dd>{{ selectedInfo.acc == null ? '—' : '±' + selectedInfo.acc.toFixed(0) + ' m' }}<span class="text-muted"> {{ selectedInfo.provider || '' }}</span></dd>
        </dl>
      </div>
    </div>

    <div class="history card" :class="{ collapsed: !historyOpen }">
      <button class="history-head" @click="historyOpen = !historyOpen" :disabled="!selectedDevice">
        <span class="history-title">上报历史</span>
        <span class="text-muted count" v-if="selectedDevice">已加载 {{ historyRows.length }} / {{ totalPoints }}</span>
        <span class="text-muted count" v-else>选择设备后查看</span>
        <svg class="chev" :class="{ open: historyOpen }" viewBox="0 0 24 24" fill="none" stroke="currentColor"
             stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m18 15-6-6-6 6"/></svg>
      </button>
      <div class="history-body" v-show="historyOpen && selectedDevice">
        <table class="data-table" v-if="historyRows.length">
          <thead>
            <tr>
              <th>时间</th>
              <th class="num">纬度</th>
              <th class="num">经度</th>
              <th class="num">精度 m</th>
              <th class="num">速度 m/s</th>
              <th>来源</th>
              <th>接收时间</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(p, i) in historyRows" :key="p.ts + '-' + i" class="hist-row" @click="focusPoint(p)">
              <td class="mono">{{ formatTime(p.ts) }}</td>
              <td class="num">{{ formatCoord(p.lat) }}</td>
              <td class="num">{{ formatCoord(p.lon) }}</td>
              <td class="num">{{ p.acc == null ? '—' : p.acc.toFixed(0) }}</td>
              <td class="num">{{ p.spd == null ? '—' : p.spd.toFixed(1) }}</td>
              <td>{{ p.provider || '—' }}</td>
              <td class="mono text-muted">{{ formatTime(p.recv_ts) }}</td>
            </tr>
          </tbody>
        </table>
        <div v-else-if="!loadingHistory" class="empty-state small">
          <p>该时间范围内没有上报点</p>
        </div>
        <div class="history-foot" v-if="historyRows.length">
          <button class="btn btn--sm" v-if="!historyDone" :disabled="loadingHistory" @click="loadHistoryPage(false)">
            {{ loadingHistory ? '加载中…' : '加载更多' }}
          </button>
          <span v-else class="text-muted end-note">已到最旧一条</span>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted, onActivated, onDeactivated, watch, nextTick } from 'vue'
import { setOptions, importLibrary } from '@googlemaps/js-api-loader'
import L from 'leaflet'
import 'leaflet/dist/leaflet.css'
import api from '../api'
import { displayName, formatTime, formatCoord } from '../deviceDisplay'

const props = defineProps({
  initialDevice: { type: String, default: '' },
  // 自增序号:App 每次"查看"跳转 +1,保证同设备二次跳转也能重新选中并居中
  selectSeq: { type: Number, default: 0 }
})

const mapEl = ref(null)
const devices = ref([])
const selectedDevice = ref('')
const trajectoryHours = ref('24')
// 默认 Google Maps(未配置 key 时 initMap 仍会兜底回退 Leaflet);历史选择优先
const mapType = ref(localStorage.getItem('map_type') || 'google')
// 密钥来自 web/.env(VITE_GOOGLE_MAPS_KEY),不入库;未配置时自动回退 Leaflet
const googleMapsApiKey = ref(import.meta.env.VITE_GOOGLE_MAPS_KEY || '')

const selectedInfo = computed(() => devices.value.find(d => d.device_id === selectedDevice.value) || null)

// 轨迹与历史
const totalPoints = ref(0)
const drawnPoints = ref(0)
const historyRows = ref([])
const historyOpen = ref(true)
const loadingHistory = ref(false)
const historyDone = ref(false)
const lastTrajectoryBounds = ref(null)
const HISTORY_PAGE = 50

let map = null
let deviceMarkers = []
let trajectoryOverlays = []
let trajectoryLatLngs = []
let refreshTimer = null
let reloadTimer = null
let oldestTs = null
let lastZoom = null

setOptions({
  key: googleMapsApiKey.value,
  version: 'weekly'
})

onMounted(async () => {
  await initMap()
  await loadDevices()
  startAutoRefresh()
  // 设备页"查看"跳转过来:直接选中该设备(地图居中其最后上报点)
  if (props.initialDevice && devices.value.some(d => d.device_id === props.initialDevice)) {
    selectedDevice.value = props.initialDevice
  }
})

onUnmounted(() => {
  stopAutoRefresh()
  clearTimeout(reloadTimer)
})

async function initMap() {
  if (mapType.value === 'google' && googleMapsApiKey.value) {
    // bootstrap 只提供 importLibrary,必须等 maps 库真正加载完才有 google.maps.Map
    await importLibrary('maps')
    map = new google.maps.Map(mapEl.value, {
      center: { lat: 31.2304, lng: 121.4737 },
      zoom: 12,
      mapTypeControl: true,
      streetViewControl: false,
      fullscreenControl: true
    })
    window.__xcareMap = map // 调试钩子:轨迹/标记经 canvas 渲染,DOM 不可见时用它断言
    map.addListener('zoom_changed', () => scheduleTrajectoryReload())
  } else {
    if (mapType.value === 'google') {
      // 选了 Google 但没配密钥:回退 Leaflet,避免后续按 google API 操作 leaflet 实例
      console.warn('VITE_GOOGLE_MAPS_KEY 未配置,回退 Leaflet')
      mapType.value = 'leaflet'
      localStorage.setItem('map_type', 'leaflet')
    }
    map = L.map(mapEl.value).setView([31.2304, 121.4737], 12)
    window.__xcareMap = map // 调试钩子:浏览器控制台可直接检查地图实例
    L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png', {
      attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
      maxZoom: 19
    }).addTo(map)
    map.on('zoomend', () => scheduleTrajectoryReload())
    lastZoom = map.getZoom()
  }
}

async function switchMapType() {
  localStorage.setItem('map_type', mapType.value)
  // 按"现有实例"的类型销毁(不能用目标类型判断:对 Google 实例调 map.remove() 会抛异常打断切换)
  if (map) {
    try {
      if (typeof map.remove === 'function') {
        map.remove()
      } else {
        clearOverlays()
      }
    } catch (e) {
      console.warn('destroy old map failed:', e)
    }
    map = null
  }
  deviceMarkers = []
  trajectoryOverlays = []
  lastTrajectoryBounds.value = null
  await nextTick()
  await initMap()
  updateMarkers()
  if (selectedDevice.value) {
    const d = selectedInfo.value
    if (d && d.lat != null) centerOn(d.lat, d.lon, true)
    loadTrajectory()
  }
}

async function loadDevices() {
  try {
    const resp = await api.get('/devices')
    devices.value = resp.data.devices || []
    updateMarkers()
  } catch (e) {
    console.error('load devices failed:', e)
  }
}

// ---------- 缩放档位 → 抽稀目标(admin 设计要求:比例越大加载越多细节) ----------
function sampleForZoom(z) {
  let tier
  if (z <= 9) tier = 300
  else if (z <= 12) tier = 600
  else if (z <= 14) tier = 1200
  else tier = 3000
  // Google Marker 是 DOM 实体,数量过大拖动画布 → 上限收敛
  if (mapType.value === 'google') tier = Math.min(tier, 800)
  return tier
}

function currentZoom() {
  if (!map) return 12
  if (mapType.value === 'google') return map.getZoom() ?? 12
  return map.getZoom()
}

function scheduleTrajectoryReload() {
  clearTimeout(reloadTimer)
  reloadTimer = setTimeout(() => {
    const z = currentZoom()
    if (z === lastZoom) return
    lastZoom = z
    if (selectedDevice.value) loadTrajectory()
  }, 300)
}

function sinceMs() {
  return Date.now() - parseInt(trajectoryHours.value) * 3600000
}

// ---------- 设备标记 ----------
function updateMarkers() {
  if (!map) return
  clearDeviceMarkers()

  const bounds = []
  devices.value.forEach(device => {
    if (device.lat == null || device.lon == null) return
    const isSel = device.device_id === selectedDevice.value
    const color = isSel ? '#4f46e5' : isOffline(device) ? '#9ca3af' : getDeviceColor(device.device_id)

    let marker
    if (mapType.value === 'google') {
      marker = new google.maps.Marker({
        position: { lat: device.lat, lng: device.lon },
        map,
        title: displayName(device),
        label: {
          text: displayName(device).substring(0, 1),
          color: 'white',
          fontWeight: 'bold'
        },
        icon: {
          path: google.maps.SymbolPath.CIRCLE,
          scale: isSel ? 14 : 11,
          fillColor: color,
          fillOpacity: 1,
          strokeColor: 'white',
          strokeWeight: 2
        }
      })
      marker.addListener('click', () => { selectedDevice.value = device.device_id })
    } else {
      marker = L.circleMarker([device.lat, device.lon], {
        radius: isSel ? 11 : 9,
        fillColor: color,
        color: 'white',
        weight: 2,
        opacity: 1,
        fillOpacity: 0.9
      }).addTo(map)
      marker.bindTooltip(displayName(device), { permanent: false, direction: 'top' })
      marker.on('click', () => { selectedDevice.value = device.device_id })
    }

    deviceMarkers.push(marker)
    bounds.push([device.lat, device.lon])
  })

  // 未选中设备时才自动缩放到全设备视野;选中状态下保持"最后上报点"为视口中心
  if (!selectedDevice.value && bounds.length > 0) fitLatLngs(bounds, 50)
}

function clearDeviceMarkers() {
  if (!map) return
  if (mapType.value === 'google') deviceMarkers.forEach(m => m.setMap(null))
  else deviceMarkers.forEach(m => map.removeLayer(m))
  deviceMarkers = []
}

function getDeviceColor(deviceId) {
  const colors = ['#4f46e5', '#0d9488', '#b45309', '#be185d', '#7c3aed', '#0369a1']
  const hash = deviceId.split('').reduce((a, b) => a + b.charCodeAt(0), 0)
  return colors[hash % colors.length]
}

function isOffline(device) {
  return Date.now() - device.last_seen > 2 * 3600000
}

// ---------- 轨迹(逐点 + 抽稀) ----------
function clearTrajectory() {
  trajectoryOverlays.forEach(o => {
    if (mapType.value === 'google') o.setMap(null)
    else map.removeLayer(o)
  })
  trajectoryOverlays = []
  trajectoryLatLngs = []
  lastTrajectoryBounds.value = null
  drawnPoints.value = 0
}

function clearOverlays() {
  clearDeviceMarkers()
  trajectoryOverlays.forEach(o => o.setMap && o.setMap(null))
  trajectoryOverlays = []
}

async function loadTrajectory() {
  if (!map || !selectedDevice.value) return
  const dev = selectedDevice.value
  try {
    const sample = sampleForZoom(currentZoom())
    const resp = await api.get(`/devices/${dev}/points`, {
      params: { since: sinceMs(), limit: 5000, sample }
    })
    if (dev !== selectedDevice.value) return // 响应回来前已切走
    const points = (resp.data.points || []).slice().sort((a, b) => a.ts - b.ts)
    totalPoints.value = resp.data.total ?? points.length
    // 相邻时间点且空间相邻(当前缩放 ~14px)的点合并为一组展示
    const lat0 = points.length ? points[0].lat : 31.23
    drawTrajectory(mergeAdjacent(points, mergeThreshold(currentZoom(), lat0)))
  } catch (e) {
    console.error('load trajectory failed:', e)
  }
}

// 时间序渐变:旧点浅 → 新点深(accent 色阶),终点用强调色高亮
function lerpColor(t) {
  const c1 = [199, 210, 254] // accent-border
  const c2 = [67, 56, 202]   // accent-hover
  const c = c1.map((v, i) => Math.round(v + (c2[i] - v) * t))
  return `#${c.map(v => v.toString(16).padStart(2, '0')).join('')}`
}

// ---------- 相邻合并:相邻时间点且空间距离在当前缩放 ~14px 内的点合成一组 ----------
function approxMeters(a, b) {
  const dLat = (b[0] - a[0]) * 111320
  const dLon = (b[1] - a[1]) * 111320 * Math.cos((a[0] * Math.PI) / 180)
  return Math.hypot(dLat, dLon)
}

function mergeThreshold(zoom, lat) {
  const mPerPx = (156543.03392 * Math.cos((lat * Math.PI) / 180)) / 2 ** zoom
  return Math.min(200, Math.max(8, 14 * mPerPx))
}

// points 需按 ts 升序;返回组序列(质心/时间范围/计数),连续近距点链式归并
function mergeAdjacent(points, threshold) {
  const out = []
  let c = null
  for (const p of points) {
    if (c && approxMeters([c.lat, c.lon], [p.lat, p.lon]) <= threshold) {
      c.lat = (c.lat * c.count + p.lat) / (c.count + 1)
      c.lon = (c.lon * c.count + p.lon) / (c.count + 1)
      if (p.acc != null && c.acc != null) c.acc = (c.acc * c.count + p.acc) / (c.count + 1)
      else if (p.acc != null) c.acc = p.acc
      if (p.spd != null) c.spd = p.spd
      if (p.provider) c.provider = p.provider
      c.count++
      c.tsEnd = p.ts
    } else {
      c = { ...p, tsEnd: p.ts, count: 1 }
      out.push(c)
    }
  }
  return out
}

function clusterRadius(count) {
  return 4 + Math.min(6, Math.sqrt(count) * 1.2)
}

function drawTrajectory(clusters) {
  clearTrajectory()
  if (!map || clusters.length === 0) return

  const latlngs = clusters.map(c => [c.lat, c.lon])
  trajectoryLatLngs = latlngs
  drawnPoints.value = clusters.length
  const n = clusters.length

  if (mapType.value === 'google') {
    const line = new google.maps.Polyline({
      path: latlngs.map(p => ({ lat: p[0], lng: p[1] })),
      geodesic: true,
      strokeColor: '#4f46e5',
      strokeOpacity: 0.8,
      strokeWeight: 3,
      map
    })
    trajectoryOverlays.push(line)
    clusters.forEach((c, i) => {
      const mk = new google.maps.Marker({
        position: { lat: c.lat, lng: c.lon },
        map,
        clickable: n <= 800,
        icon: {
          path: google.maps.SymbolPath.CIRCLE,
          scale: clusterRadius(c.count),
          fillColor: lerpColor(n > 1 ? i / (n - 1) : 1),
          fillOpacity: 1,
          strokeColor: '#ffffff',
          strokeWeight: 1
        }
      })
      if (n <= 800) mk.addListener('click', () => openInfo(c))
      trajectoryOverlays.push(mk)
    })
    const b = new google.maps.LatLngBounds()
    latlngs.forEach(p => b.extend({ lat: p[0], lng: p[1] }))
    lastTrajectoryBounds.value = { google: b, leaflet: latlngs }
  } else {
    const line = L.polyline(latlngs, { color: '#4f46e5', weight: 3, opacity: 0.8 }).addTo(map)
    trajectoryOverlays.push(line)
    clusters.forEach((c, i) => {
      const mk = L.circleMarker([c.lat, c.lon], {
        radius: clusterRadius(c.count),
        fillColor: lerpColor(n > 1 ? i / (n - 1) : 1),
        fillOpacity: 1,
        color: '#ffffff',
        weight: 1,
        opacity: 1
      }).addTo(map)
      mk.bindPopup(clusterPopup(c))
      trajectoryOverlays.push(mk)
    })
    lastTrajectoryBounds.value = { leaflet: latlngs }
  }
}

function openInfo(c) {
  const info = new google.maps.InfoWindow({
    position: { lat: c.lat, lng: c.lon },
    content: clusterPopup(c)
  })
  info.open(map)
  trajectoryOverlays.push(info)
}

function clusterPopup(c) {
  const acc = c.acc == null ? '—' : '±' + c.acc.toFixed(0) + ' m'
  const spd = c.spd == null ? '—' : c.spd.toFixed(1) + ' m/s'
  const head = c.count > 1
    ? `<b>${formatTime(c.ts)} ~ ${formatTime(c.tsEnd)}</b><br>相邻合并 ${c.count} 个点`
    : `<b>${formatTime(c.ts)}</b>`
  return `<div style="font:13px system-ui;padding:2px 4px">${head}<br>坐标 ${formatCoord(c.lat)}, ${formatCoord(c.lon)}<br>精度 ${acc} · 速度 ${spd} · ${c.provider || '—'}</div>`
}

function pointPopup(p) {
  return clusterPopup({ ...p, tsEnd: p.ts, count: 1 })
}

function fitTrajectory() {
  const b = lastTrajectoryBounds.value
  if (!b) return
  if (mapType.value === 'google') map.fitBounds(b.google)
  else map.fitBounds(b.leaflet, { padding: [50, 50] })
  lastZoom = currentZoom()
}

// ---------- 视图定位 ----------
function centerOn(lat, lon, forceZoom) {
  if (!map) return
  const z = currentZoom()
  const target = forceZoom ? Math.max(z, 14) : z
  if (mapType.value === 'google') {
    map.panTo({ lat, lng: lon })
    map.setZoom(target)
  } else {
    map.setView([lat, lon], target)
  }
  lastZoom = target
}

function focusPoint(p) {
  if (mapType.value === 'google') {
    centerOn(p.lat, p.lon)
    return
  }
  // 先落位再弹卡片:popup autoPan 会二次挪动地图,禁用后中心严格等于所选点
  map.setView([p.lat, p.lon], Math.max(map.getZoom(), 15), { animate: false })
  lastZoom = currentZoom()
  const hl = L.circleMarker([p.lat, p.lon], { radius: 9, color: '#4f46e5', weight: 2, fillOpacity: 0 }).addTo(map)
  trajectoryOverlays.push(hl)
  hl.bindPopup(pointPopup(p), { autoPan: false }).openPopup()
}

// ---------- 历史分页(until 游标,复用 points 接口的 DESC 语义) ----------
async function loadHistoryPage(reset) {
  if (!selectedDevice.value || loadingHistory.value) return
  const dev = selectedDevice.value
  if (reset) {
    historyRows.value = []
    oldestTs = null
    historyDone.value = false
  }
  loadingHistory.value = true
  try {
    const params = { since: sinceMs(), limit: HISTORY_PAGE }
    if (!reset && oldestTs != null) params.until = oldestTs - 1
    const resp = await api.get(`/devices/${dev}/points`, { params })
    if (dev !== selectedDevice.value) return
    const batch = resp.data.points || []
    totalPoints.value = resp.data.total ?? 0
    historyRows.value = historyRows.value.concat(batch)
    if (batch.length) oldestTs = batch[batch.length - 1].ts
    historyDone.value = batch.length < HISTORY_PAGE || historyRows.value.length >= totalPoints.value
  } catch (e) {
    console.error('load history failed:', e)
  } finally {
    loadingHistory.value = false
  }
}

function refresh() {
  loadDevices()
  if (selectedDevice.value) {
    loadTrajectory()
    loadHistoryPage(true)
  }
}

// 选中设备:清旧图层 → 地图居中最后上报点 → 按缩放档位加载轨迹与历史首页
function applySelection() {
  clearTrajectory()
  totalPoints.value = 0
  historyRows.value = []
  historyDone.value = false
  oldestTs = null
  if (!selectedDevice.value) {
    updateMarkers() // 回到"全部设备"视野
    return
  }
  const d = selectedInfo.value
  if (d && d.lat != null && d.lon != null) centerOn(d.lat, d.lon, true)
  updateMarkers()
  loadTrajectory()
  loadHistoryPage(true)
}

watch(selectedDevice, applySelection)

// KeepAlive 复用实例后,"查看"跳转靠 select-seq 触发(同设备二次点击也要重居中)
watch(() => props.selectSeq, () => {
  if (!props.initialDevice) return
  if (selectedDevice.value === props.initialDevice) applySelection()
  else selectedDevice.value = props.initialDevice // 触发 selectedDevice watch
})

watch(trajectoryHours, () => {
  if (!selectedDevice.value) return
  loadTrajectory()
  loadHistoryPage(true)
})

function startAutoRefresh() {
  stopAutoRefresh()
  refreshTimer = setInterval(() => {
    loadDevices()
  }, 30000)
}

// 切走停轮询;切回补容器尺寸(Leaflet 隐藏期间尺寸失效)并立即刷新一次设备
onActivated(() => {
  if (!map) return
  if (mapType.value !== 'google' && typeof map.invalidateSize === 'function') map.invalidateSize()
  loadDevices()
  startAutoRefresh()
})

onDeactivated(() => {
  stopAutoRefresh()
})

function stopAutoRefresh() {
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = null
  }
}
</script>

<style scoped>
.device-map {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: var(--bg);
}

.toolbar {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--sp-2);
  padding: var(--sp-3) var(--sp-4);
  background: var(--surface);
  border-bottom: 1px solid var(--border);
  margin-bottom: 0;
  flex-wrap: wrap;
}
.toolbar select.field { min-width: 160px; }
.hint { font-size: var(--fs-caption); }

.map-wrap {
  position: relative;
  flex: 1;
  min-height: 0;
}
.map {
  position: absolute;
  inset: 0;
}

.info-card {
  position: absolute;
  top: var(--sp-3);
  right: var(--sp-3);
  z-index: 500;
  width: 240px;
  padding: var(--sp-3);
  box-shadow: var(--shadow-pop);
}
.info-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--sp-2);
  margin-bottom: var(--sp-2);
}
.info-name {
  font-weight: 600;
  font-size: var(--fs-body);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.info-card dl {
  display: grid;
  grid-template-columns: auto 1fr;
  gap: 4px var(--sp-3);
  margin: 0;
  font-size: var(--fs-table);
}
.info-card dt { color: var(--text-muted); }
.info-card dd { margin: 0; color: var(--text); }
.info-card dd .text-muted { margin-left: var(--sp-1); }

.history {
  flex: none;
  border-radius: 0;
  border-left: none;
  border-right: none;
  border-bottom: none;
  display: flex;
  flex-direction: column;
  max-height: 280px;
}
.history-head {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--sp-3);
  width: 100%;
  height: 40px;
  padding: 0 var(--sp-4);
  background: var(--surface-2);
  border: none;
  border-bottom: 1px solid var(--border);
  cursor: pointer;
  font-family: inherit;
  font-size: var(--fs-body);
  transition: background var(--motion);
}
.history-head:disabled { cursor: default; }
.history-head:not(:disabled):hover { background: var(--gray-100); }
.history-title { font-weight: 500; color: var(--text); }
.history-head .count { font-size: var(--fs-caption); }
.chev {
  margin-left: auto;
  width: 16px;
  height: 16px;
  color: var(--text-muted);
  transition: transform var(--motion);
}
.chev.open { transform: rotate(180deg); }
.history.collapsed .history-head { border-bottom: none; }

.history-body {
  overflow: auto;
  min-height: 0;
}
.history-body .data-table td { height: var(--row-h-compact); padding: var(--sp-1) var(--sp-3); }
.hist-row { cursor: pointer; }
.empty-state.small { padding: var(--sp-6); font-size: var(--fs-table); }

.history-foot {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--sp-2);
  padding: var(--sp-2);
  border-top: 1px solid var(--border);
  background: var(--surface);
}
.end-note { font-size: var(--fs-caption); }
</style>
