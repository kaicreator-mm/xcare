// 设备展示统一入口:所有页面经由这里取显示名/格式,避免各处再写 d.name || …
// 显示名优先级:昵称(管理员资产) > 上报名称 > 短 ID

export function displayName(device) {
  if (!device) return '—'
  if (device.nickname) return device.nickname
  if (device.name) return device.name
  return shortId(device.device_id)
}

export function shortId(id) {
  if (!id) return '—'
  return id.length > 12 ? id.substring(0, 12) + '…' : id
}

export function formatTime(ms) {
  if (!ms) return '—'
  return new Date(ms).toLocaleString('zh-CN', { hour12: false })
}

export function formatCoord(v) {
  return v == null ? '—' : v.toFixed(5)
}
