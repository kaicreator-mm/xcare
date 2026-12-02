import axios from 'axios'

// 统一走登录后的 session cookie(location_session),不再手填管理令牌
const api = axios.create({
  baseURL: '/location/v1',
  withCredentials: true
})

// 会话过期(401)直接回登录页
api.interceptors.response.use(r => r, err => {
  if (err.response?.status === 401) {
    location.href = '/location/v1/login'
  }
  return Promise.reject(err)
})

export default api
