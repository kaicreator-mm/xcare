package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
)

const (
	supportedProtocol = 1
	maxBodyBytes      = 2 * 1024 * 1024
	maxPoints         = 1000
	maxQueryRows      = 5000
	tsMin             = 946684800000 // 2000-01-01T00:00:00Z
	tsFutureTolerance = 86400000
)

// sessions 存储登录 session（sessionID -> 过期时间）
var sessions sync.Map

// Server 主服务
type Server struct {
	store   *Store
	cm      *ConfigManager
	pm      *PluginManager
	am      *AdaptiveManager
	root    string
	prefix  string
}

// ReportRequest 上报请求
type ReportRequest struct {
	V              int             `json:"v"`
	DeviceID       string          `json:"deviceId"`
	DeviceName     string          `json:"deviceName"`
	AppVersion     string          `json:"appVersion"`
	AppVersionCode int             `json:"appVersionCode"`
	ConfigVersion  int64           `json:"configVersion"`
	AndroidSDK     *int            `json:"androidSdk"`
	AndroidRelease string          `json:"androidRelease"`
	Diag           json.RawMessage `json:"diag"`
	Points         []Point         `json:"points"`
	Records        []Record        `json:"records"`
}

// ReportResponse 上报响应。Config 是面向客户端的扁平配置(见 ConfigManager.ClientConfig),
// 不得携带 tokens/admin 等凭据。
type ReportResponse struct {
	OK              bool                   `json:"ok"`
	Accepted        int                    `json:"accepted"`
	Rejected        int                    `json:"rejected"`
	ServerTime      int64                  `json:"serverTime"`
	Config          map[string]interface{} `json:"config"`
	App             *AppRelease            `json:"app"`
	RecordsAccepted bool                   `json:"recordsAccepted"`
	Plugins         []PluginOffer          `json:"plugins"`
}

// AppRelease 应用发布信息
type AppRelease struct {
	VersionCode int    `json:"versionCode"`
	VersionName string `json:"versionName"`
	URL         string `json:"url"`
	SHA256      string `json:"sha256"`
	Size        int64  `json:"size"`
}

func main() {
	var (
		root   = flag.String("root", ".", "存放 config.json / index.html / data/ 的目录")
		host   = flag.String("host", "127.0.0.1", "监听地址")
		port   = flag.Int("port", 8790, "监听端口")
		prefix = flag.String("prefix", "/location/v1", "对外路径前缀")
	)
	flag.Parse()

	store, err := NewStore(filepath.Join(*root, "data", "location.db"))
	if err != nil {
		log.Fatalf("init store failed: %v", err)
	}
	defer store.Close()

	cm := NewConfigManager(filepath.Join(*root, "config.json"))
	pm := NewPluginManager(*root, cm, store)
	am := NewAdaptiveManager(store)

	srv := &Server{
		store:  store,
		cm:     cm,
		pm:     pm,
		am:     am,
		root:   *root,
		prefix: *prefix,
	}

	r := gin.Default()
	r.Use(gin.Recovery())

	// 路由
	v1 := r.Group(*prefix)
	{
		// 登录相关（不需要鉴权）
		v1.GET("/login", srv.handleLoginPage)
		v1.POST("/login", srv.handleLogin)
		v1.GET("/logout", srv.handleLogout)

		// 需要鉴权的路由
		v1.POST("/report", srv.handleReport)
		v1.GET("/healthz", srv.handleHealthz)
		v1.GET("/devices", srv.handleDevices)
		v1.GET("/devices/:id/points", srv.handlePoints)
		v1.GET("/devices/:id/plugins", srv.handleDevicePlugins)
		v1.POST("/devices/:id/plugins/:name/config", srv.handleUpdatePluginConfig)
		v1.GET("/config", srv.handleConfig)
		v1.POST("/config", srv.handleUpdateConfig)
		v1.GET("/app/latest", srv.handleAppLatest)
		v1.GET("/app/download", srv.handleAppDownload)
		v1.GET("/plugin/:filename", srv.handlePluginDownload)
		v1.GET("/", srv.handleIndex)
		v1.Static("/assets", filepath.Join(*root, "static", "assets"))
	}

	// /location/ 重定向到 /location/v1/（管理页面）
	r.GET("/location/", func(c *gin.Context) {
		c.Redirect(http.StatusMovedPermanently, *prefix+"/")
	})

	// 前端静态资源（Vue 构建产物），同时支持 /assets/ 和 /location/v1/assets/
	r.Static("/assets", filepath.Join(*root, "static", "assets"))

	addr := fmt.Sprintf("%s:%d", *host, *port)
	log.Printf("listening on http://%s prefix=%s root=%s", addr, *prefix, *root)
	if err := r.Run(addr); err != nil {
		log.Fatalf("server failed: %v", err)
	}
}

// handleReport 处理上报
func (s *Server) handleReport(c *gin.Context) {
	// 先把请求体读完再鉴权
	body, err := c.GetRawData()
	if err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": err.Error()}})
		return
	}
	if len(body) > maxBodyBytes {
		c.JSON(http.StatusRequestEntityTooLarge, gin.H{"ok": false, "error": gin.H{"code": "too_large", "message": "body too large"}})
		return
	}

	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}

	// 鉴权
	if !s.tokenIn(c, cfg.IngestTokens()) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "invalid or missing bearer token"}})
		return
	}

	var req ReportRequest
	if err := json.Unmarshal(body, &req); err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_json", "message": "body is not valid JSON"}})
		return
	}

	if req.V != supportedProtocol {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "unsupported_version", "message": fmt.Sprintf("protocol version %d is not supported", req.V)}})
		return
	}

	now := time.Now().UnixMilli()
	points, rejected := s.parsePoints(req.Points, now)

	// 存储定位点
	fresh, err := s.store.Ingest(req.DeviceID, req.DeviceName, req.AppVersion, req.ConfigVersion, points, now, req.AndroidSDK, req.Diag)
	if err != nil {
		log.Printf("ingest error: %v", err)
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}

	// 存储插件记录
	if len(req.Records) > 0 {
		if err := s.store.IngestRecords(req.Records); err != nil {
			log.Printf("ingest records error: %v", err)
		}
	}

	s.store.PruneIfDue(cfg.ServerRetentionDays, now)

	// 面向客户端的扁平配置(无凭据),自适应参数与固定点由服务器学习后一并下发
	adaptiveCfg := s.am.OptimizeAdaptiveParams(req.DeviceID)
	fixedLocations := s.am.LearnFixedLocations(req.DeviceID, 7)
	clientCfg, err := s.cm.ClientConfig(req.DeviceID, fixedLocations)
	if err != nil {
		clientCfg = map[string]interface{}{"version": cfg.Version}
	}
	clientCfg["adaptive"] = adaptiveCfg

	// 获取插件清单（灰度发布）
	plugins := s.pm.ListOffers(req.DeviceID)

	// 获取应用发布信息
	app := s.getAppRelease()

	log.Printf("report device=%s points=%d new=%d config_version=%d", req.DeviceID, len(points), fresh, req.ConfigVersion)

	c.JSON(http.StatusOK, ReportResponse{
		OK:              true,
		Accepted:        len(points),
		Rejected:        rejected,
		ServerTime:      now,
		Config:          clientCfg,
		App:             app,
		RecordsAccepted: true,
		Plugins:         plugins,
	})
}

// parsePoints 解析定位点，返回有效点和拒绝数
func (s *Server) parsePoints(raw []Point, now int64) ([]Point, int) {
	var points []Point
	rejected := 0
	for _, p := range raw {
		if p.TS < tsMin || p.TS > now+tsFutureTolerance {
			rejected++
			continue
		}
		if p.Lat < -90 || p.Lat > 90 || p.Lon < -180 || p.Lon > 180 {
			rejected++
			continue
		}
		points = append(points, p)
	}
	return points, rejected
}

// handleHealthz 存活探针
func (s *Server) handleHealthz(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{"ok": true})
}

// handleDevices 获取设备列表
func (s *Server) handleDevices(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}

	devices, err := s.store.Devices()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "devices": devices})
}

// handlePoints 获取设备历史定位点
func (s *Server) handlePoints(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}

	deviceID := c.Param("id")
	since, _ := strconv.ParseInt(c.Query("since"), 10, 64)
	until, _ := strconv.ParseInt(c.Query("until"), 10, 64)
	limit, _ := strconv.Atoi(c.DefaultQuery("limit", "500"))
	if limit > maxQueryRows {
		limit = maxQueryRows
	}

	points, err := s.store.Points(deviceID, since, until, limit)
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "deviceId": deviceID, "points": points})
}

// handleDevicePlugins 获取设备的插件列表和状态
func (s *Server) handleDevicePlugins(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}

	deviceID := c.Param("id")
	plugins, err := s.pm.GetDevicePlugins(deviceID)
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "deviceId": deviceID, "plugins": plugins})
}

// handleUpdatePluginConfig 更新设备的插件配置
func (s *Server) handleUpdatePluginConfig(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}

	deviceID := c.Param("id")
	pluginName := c.Param("name")

	var req struct {
		Enabled         bool `json:"enabled"`
		IntervalMinutes int  `json:"intervalMinutes"`
	}
	if err := c.ShouldBindJSON(&req); err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": err.Error()}})
		return
	}

	if err := s.pm.UpdatePluginConfig(deviceID, pluginName, req.Enabled, req.IntervalMinutes); err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}

	c.JSON(http.StatusOK, gin.H{"ok": true})
}

// handleConfig 获取设备当前生效的配置
func (s *Server) handleConfig(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, append(cfg.IngestTokens(), cfg.AdminToken())) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "invalid or missing bearer token"}})
		return
	}

	deviceID := c.Query("deviceId")
	clientCfg, err := s.cm.ClientConfig(deviceID, nil)
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "config": clientCfg})
}

// handleUpdateConfig 更新设备配置
func (s *Server) handleUpdateConfig(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}

	var req Config
	if err := c.ShouldBindJSON(&req); err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": err.Error()}})
		return
	}

	if err := s.cm.Save(&req); err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}

	c.JSON(http.StatusOK, gin.H{"ok": true})
}

// handleAppLatest 获取最新应用版本信息
func (s *Server) handleAppLatest(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, append(cfg.IngestTokens(), cfg.AdminToken())) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "invalid or missing bearer token"}})
		return
	}

	app := s.getAppRelease()
	c.JSON(http.StatusOK, gin.H{"ok": true, "app": app})
}

// handleAppDownload 下载最新应用 APK
func (s *Server) handleAppDownload(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, append(cfg.IngestTokens(), cfg.AdminToken())) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "invalid or missing bearer token"}})
		return
	}

	path := filepath.Join(s.root, "app", "latest.apk")
	if _, err := os.Stat(path); os.IsNotExist(err) {
		c.JSON(http.StatusNotFound, gin.H{"ok": false, "error": gin.H{"code": "not_found", "message": "no app published"}})
		return
	}

	c.File(path)
}

// handlePluginDownload 下载插件包
func (s *Server) handlePluginDownload(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, append(cfg.IngestTokens(), cfg.AdminToken())) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "invalid or missing bearer token"}})
		return
	}

	filename := c.Param("filename")
	if strings.Contains(filename, "/") || strings.Contains(filename, "..") {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": "invalid plugin filename"}})
		return
	}

	path := filepath.Join(s.root, "plugins", filename)
	if _, err := os.Stat(path); os.IsNotExist(err) {
		c.JSON(http.StatusNotFound, gin.H{"ok": false, "error": gin.H{"code": "not_found", "message": "plugin not found"}})
		return
	}

	c.File(path)
}

// handleIndex 管理页面（Vue 前端）
func (s *Server) handleIndex(c *gin.Context) {
	path := filepath.Join(s.root, "static", "index.html")
	if _, err := os.Stat(path); os.IsNotExist(err) {
		c.JSON(http.StatusNotFound, gin.H{"ok": false, "error": gin.H{"code": "not_found", "message": "index.html not found"}})
		return
	}
	c.File(path)
}

// handleLoginPage 显示登录页面
func (s *Server) handleLoginPage(c *gin.Context) {
	html := `<!DOCTYPE html>
<html lang="zh-CN">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>位置记录管理 - 登录</title>
    <style>
        body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', 'Microsoft YaHei', sans-serif; background: #f5f5f5; display: flex; justify-content: center; align-items: center; height: 100vh; margin: 0; }
        .login-box { background: white; padding: 40px; border-radius: 8px; box-shadow: 0 2px 10px rgba(0,0,0,0.1); width: 320px; }
        h1 { text-align: center; color: #1976d2; margin-bottom: 30px; }
        input { width: 100%; padding: 12px; margin-bottom: 16px; border: 1px solid #ddd; border-radius: 4px; box-sizing: border-box; }
        button { width: 100%; padding: 12px; background: #1976d2; color: white; border: none; border-radius: 4px; cursor: pointer; font-size: 16px; }
        button:hover { background: #1565c0; }
        .error { color: #d32f2f; text-align: center; margin-top: 16px; }
    </style>
</head>
<body>
    <div class="login-box">
        <h1>位置记录管理</h1>
        <form method="post" action="/location/v1/login">
            <input type="text" name="username" placeholder="用户名" required autofocus>
            <input type="password" name="password" placeholder="密码" required>
            <button type="submit">登录</button>
        </form>
        <div class="error">` + c.Query("error") + `</div>
    </div>
</body>
</html>`
	c.Data(http.StatusOK, "text/html; charset=utf-8", []byte(html))
}

// handleLogin 验证登录
func (s *Server) handleLogin(c *gin.Context) {
	username := c.PostForm("username")
	password := c.PostForm("password")

	cfg, err := s.cm.Get()
	if err != nil {
		c.Redirect(http.StatusFound, s.prefix+"/login?error=配置错误")
		return
	}

	// 验证管理员账号
	if username == cfg.Admin.Username && password == cfg.Admin.Password {
		// 设置 session cookie（有效期 7 天）
		sessionID := generateSessionID()
		sessions.Store(sessionID, time.Now().Add(7*24*time.Hour))
		c.SetCookie("location_session", sessionID, 7*24*3600, s.prefix+"/", "", s.isHTTPS(c), true)
		c.Redirect(http.StatusFound, s.prefix+"/")
		return
	}

	c.Redirect(http.StatusFound, s.prefix+"/login?error=用户名或密码错误")
}

// handleLogout 清除 session
func (s *Server) handleLogout(c *gin.Context) {
	sessionID, err := c.Cookie("location_session")
	if err == nil {
		sessions.Delete(sessionID)
	}
	c.SetCookie("location_session", "", -1, s.prefix+"/", "", s.isHTTPS(c), true)
	c.Redirect(http.StatusFound, s.prefix+"/login")
}

// isHTTPS 请求是否走 TLS(直连 TLS 或反代透传 X-Forwarded-Proto)
func (s *Server) isHTTPS(c *gin.Context) bool {
	return c.Request.TLS != nil || c.GetHeader("X-Forwarded-Proto") == "https"
}

// generateSessionID 生成不可预测的 session ID(128 位随机)
func generateSessionID() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		// crypto/rand 几乎不会失败;兜底仍带时间戳
		return fmt.Sprintf("%d-%d", time.Now().UnixNano(), os.Getpid())
	}
	return hex.EncodeToString(b)
}

// sessionValid 检查 session 是否有效
func (s *Server) sessionValid(c *gin.Context) bool {
	sessionID, err := c.Cookie("location_session")
	if err != nil {
		return false
	}
	expiry, ok := sessions.Load(sessionID)
	if !ok {
		return false
	}
	if time.Now().After(expiry.(time.Time)) {
		sessions.Delete(sessionID)
		return false
	}
	return true
}

// tokenIn 检查 Bearer 令牌；管理员登录 session 与 admin 令牌等价
func (s *Server) tokenIn(c *gin.Context, tokens []string) bool {
	if s.sessionValid(c) {
		return true
	}
	header := c.GetHeader("Authorization")
	if !strings.HasPrefix(strings.ToLower(header), "bearer ") {
		return false
	}
	token := strings.TrimSpace(header[7:])
	for _, t := range tokens {
		if t != "" && token == t {
			return true
		}
	}
	return false
}

// getAppRelease 获取应用发布信息
func (s *Server) getAppRelease() *AppRelease {
	manifestPath := filepath.Join(s.root, "app", "latest.json")
	apkPath := filepath.Join(s.root, "app", "latest.apk")

	if _, err := os.Stat(apkPath); os.IsNotExist(err) {
		return nil
	}

	raw, err := os.ReadFile(manifestPath)
	if err != nil {
		return nil
	}

	var manifest struct {
		VersionCode int    `json:"versionCode"`
		VersionName string `json:"versionName"`
		SHA256      string `json:"sha256"`
	}
	if err := json.Unmarshal(raw, &manifest); err != nil {
		return nil
	}

	st, err := os.Stat(apkPath)
	if err != nil {
		return nil
	}

	return &AppRelease{
		VersionCode: manifest.VersionCode,
		VersionName: manifest.VersionName,
		URL:         s.prefix + "/app/download",
		SHA256:      manifest.SHA256,
		Size:        st.Size(),
	}
}
