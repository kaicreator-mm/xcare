<template>
  <div class="device-map">
    <div class="controls">
      <select v-model="selectedDevice" @change="loadTrajectory">
        <option value="">全部设备</option>
        <option v-for="d in devices" :key="d.device_id" :value="d.device_id">{{ getDeviceName(d) }}</option>
      </select>
      <select v-model="trajectoryHours" @change="loadTrajectory">
        <option value="1">最近 1 小时</option>
        <option value="24">最近 1 天</option>
        <option value="168">最近 7 天</option>
      </select>
      <select v-model="mapType" @change="switchMapType">
        <option value="leaflet">Leaflet (OpenStreetMap)</option>
        <option value="google">Google Maps</option>
      </select>
      <button @click="refresh">刷新</button>
    </div>
    <div ref="mapEl" class="map"></div>
    <div class="device-info" v-if="selectedDeviceInfo">
      <h3>{{ getDeviceName(selectedDeviceInfo) }}</h3>
      <p>最后上报：{{ formatTime(selectedDeviceInfo.last_seen) }}</p>
      <p>坐标：{{ selectedDeviceInfo.lat?.toFixed(5) }}, {{ selectedDeviceInfo.lon?.toFixed(5) }}</p>
      <p>精度：±{{ selectedDeviceInfo.acc }}m（{{ selectedDeviceInfo.provider }}）</p>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted, onUnmounted, watch } from 'vue'
import { setOptions, importLibrary } from '@googlemaps/js-api-loader'
import L from 'leaflet'
import 'leaflet/dist/leaflet.css'
import api from '../api'

const mapEl = ref(null)
const devices = ref([])
const selectedDevice = ref('')
const trajectoryHours = ref('24')
const selectedDeviceInfo = ref(null)
const mapType = ref(localStorage.getItem('map_type') || 'leaflet')
// 密钥来自 web/.env(VITE_GOOGLE_MAPS_KEY),不入库;未配置时自动回退 Leaflet
const googleMapsApiKey = ref(import.meta.env.VITE_GOOGLE_MAPS_KEY || '')

let map = null
let markers = []
let trajectoryLine = null
let refreshTimer = null

setOptions({
  key: googleMapsApiKey.value,
  version: 'weekly'
})

onMounted(async () => {
  await initMap()
  await loadDevices()
  startAutoRefresh()
})

onUnmounted(() => {
  stopAutoRefresh()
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
        markers.forEach(m => m.setMap(null))
        trajectoryLine?.setMap(null)
      }
    } catch (e) {
      console.warn('destroy old map failed:', e)
    }
    map = null
  }
  markers = []
  trajectoryLine = null
  await initMap()
  updateMarkers()
  loadTrajectory()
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

function updateMarkers() {
  if (!map) return
  // 清除旧标记
  if (mapType.value === 'google') {
    markers.forEach(m => m.setMap(null))
  } else {
    markers.forEach(m => map.removeLayer(m))
  }
  markers = []

  const bounds = []
  devices.value.forEach(device => {
    if (device.lat == null || device.lon == null) return

    let marker
    if (mapType.value === 'google') {
      marker = new google.maps.Marker({
        position: { lat: device.lat, lng: device.lon },
        map,
        title: getDeviceName(device),
        label: {
          text: getDeviceName(device).substring(0, 1),
          color: 'white',
          fontWeight: 'bold'
        },
        icon: {
          path: google.maps.SymbolPath.CIRCLE,
          scale: 12,
          fillColor: getDeviceColor(device.device_id),
          fillOpacity: 1,
          strokeColor: 'white',
          strokeWeight: 2
        }
      })
      marker.addListener('click', () => {
        selectedDeviceInfo.value = device
        selectedDevice.value = device.device_id
        loadTrajectory()
      })
    } else {
      marker = L.circleMarker([device.lat, device.lon], {
        radius: 10,
        fillColor: getDeviceColor(device.device_id),
        color: 'white',
        weight: 2,
        opacity: 1,
        fillOpacity: 0.8
      }).addTo(map)
      marker.bindTooltip(getDeviceName(device), {
        permanent: false,
        direction: 'top'
      })
      marker.on('click', () => {
        selectedDeviceInfo.value = device
        selectedDevice.value = device.device_id
        loadTrajectory()
      })
    }

    markers.push(marker)
    bounds.push([device.lat, device.lon])
  })

  if (bounds.length > 0) {
    if (mapType.value === 'google') {
      const googleBounds = new google.maps.LatLngBounds()
      bounds.forEach(b => googleBounds.extend({ lat: b[0], lng: b[1] }))
      map.fitBounds(googleBounds)
    } else {
      map.fitBounds(bounds, { padding: [50, 50] })
    }
  }
}

function getDeviceColor(deviceId) {
  const colors = ['#1976d2', '#388e3c', '#d32f2f', '#f57c00', '#7b1fa2', '#0097a7']
  const hash = deviceId.split('').reduce((a, b) => a + b.charCodeAt(0), 0)
  return colors[hash % colors.length]
}

function getDeviceName(device) {
  return device.name || device.device_id.substring(0, 12) + '…'
}

async function loadTrajectory() {
  if (!map) return
  if (!selectedDevice.value) {
    if (trajectoryLine) {
      if (mapType.value === 'google') {
        trajectoryLine.setMap(null)
      } else {
        map.removeLayer(trajectoryLine)
      }
      trajectoryLine = null
    }
    return
  }

  try {
    const since = Date.now() - parseInt(trajectoryHours.value) * 3600000
    const resp = await api.get(`/devices/${selectedDevice.value}/points`, {
      params: { since, limit: 1000 }
    })

    const points = resp.data.points || []
    if (points.length === 0) return

    // 按时间排序（旧到新）
    points.sort((a, b) => a.ts - b.ts)

    const latlngs = points.map(p => [p.lat, p.lon])

    if (trajectoryLine) {
      if (mapType.value === 'google') {
        trajectoryLine.setMap(null)
      } else {
        map.removeLayer(trajectoryLine)
      }
    }

    if (mapType.value === 'google') {
      trajectoryLine = new google.maps.Polyline({
        path: latlngs.map(p => ({ lat: p[0], lng: p[1] })),
        geodesic: true,
        strokeColor: '#1976d2',
        strokeOpacity: 0.8,
        strokeWeight: 3,
        map
      })
      // 缩放到轨迹范围
      const bounds = new google.maps.LatLngBounds()
      latlngs.forEach(p => bounds.extend({ lat: p[0], lng: p[1] }))
      map.fitBounds(bounds)
    } else {
      trajectoryLine = L.polyline(latlngs, {
        color: '#1976d2',
        weight: 3,
        opacity: 0.8
      }).addTo(map)
      // 缩放到轨迹范围
      map.fitBounds(latlngs, { padding: [50, 50] })
    }
  } catch (e) {
    console.error('load trajectory failed:', e)
  }
}

function refresh() {
  loadDevices()
  loadTrajectory()
}

function startAutoRefresh() {
  refreshTimer = setInterval(() => {
    loadDevices()
  }, 30000)
}

function stopAutoRefresh() {
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = null
  }
}

function formatTime(ms) {
  if (!ms) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}

watch(selectedDevice, (newVal) => {
  if (newVal) {
    selectedDeviceInfo.value = devices.value.find(d => d.device_id === newVal)
  } else {
    selectedDeviceInfo.value = null
  }
})
</script>

<style scoped>
.device-map {
  display: flex;
  flex-direction: column;
  height: 100%;
}

.controls {
  display: flex;
  gap: 12px;
  padding: 12px;
  background: #f5f5f5;
  border-bottom: 1px solid #ddd;
}

.controls select,
.controls button {
  padding: 6px 12px;
  border: 1px solid #ddd;
  border-radius: 4px;
  background: white;
  color: #333;
}

.map {
  flex: 1;
  min-height: 400px;
}

.device-info {
  padding: 16px;
  background: #f9f9f9;
  border-top: 1px solid #ddd;
}

.device-info h3 {
  margin: 0 0 8px 0;
}

.device-info p {
  margin: 4px 0;
  font-size: 14px;
  color: #666;
}
</style>
