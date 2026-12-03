package main

import (
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"html"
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
	// 协议版本:1=0.1.x/0.2.0 兼容线(长期),2=0.3.0+(legacy 设备归并/日志上报/logLevel 等)。
	// v1 客户端的响应形态被严格限制在它实际解析的键集内,新能力只对 v2 出现。
	minProtocol       = 1
	maxProtocol       = 2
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
	LegacyDeviceIds []string       `json:"legacyDeviceIds"` // 重装前的旧随机 ID,触发一次性归并
	Logs           []LogLine       `json:"logs"`            // 应用日志增量(0.3.0+)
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
	LogsAccepted    *bool                  `json:"logsAccepted,omitempty"`
	Plugins         []PluginOffer          `json:"plugins"`
	MergedDevices   []string               `json:"mergedDevices,omitempty"` // 确认归并完成的旧 ID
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
		v1.POST("/devices/:id/nickname", srv.handleSetNickname)
		v1.GET("/devices/:id/plugins", srv.handleDevicePlugins)
		v1.GET("/devices/:id/logs", srv.handleDeviceLogs)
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

	if req.V < minProtocol || req.V > maxProtocol {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "unsupported_version", "message": fmt.Sprintf("protocol version %d is not in %d..%d", req.V, minProtocol, maxProtocol)}})
		return
	}

	if len(req.DeviceID) == 0 || len(req.DeviceID) > 128 {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": "deviceId required (1..128 chars)"}})
		return
	}

	now := time.Now().UnixMilli()
	points, rejected := s.parsePoints(req.Points, now)

	// 一次性设备归并(v2+):重装前的旧随机 ID → 新稳定 ID(必须在 Ingest 前,老行改名延续身份)
	mergedDevices := []string{}
	if req.V >= 2 && len(req.LegacyDeviceIds) > 0 {
		m, err := s.store.MergeDevice(req.DeviceID, req.LegacyDeviceIds, now)
		if err != nil {
			log.Printf("merge device error: %v", err) // 非致命:本次照常入库,alias 未写,下次上报自动重试
		} else {
			// MergeDevice 全部成功(含空历史)→ 全量回执,客户端据此清本地 legacy 列表
			for _, old := range req.LegacyDeviceIds {
				if old != "" && old != req.DeviceID {
					mergedDevices = append(mergedDevices, old)
				}
			}
			for _, old := range m {
				if err := s.cm.MigrateDeviceRefs(old, req.DeviceID); err != nil {
					log.Printf("migrate config refs error old=%s: %v", old, err)
				}
			}
		}
	}

	// 存储定位点
	fresh, err := s.store.Ingest(req.DeviceID, req.DeviceName, req.AppVersion, req.ConfigVersion, points, now, req.AndroidSDK, req.Diag)
	if err != nil {
		log.Printf("ingest error: %v", err)
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}

	// 存储插件记录；失败时明确返回 false，客户端不得推进本地 ACK。
	recordsAccepted := true
	if len(req.Records) > 0 {
		if err := s.store.IngestRecords(req.Records); err != nil {
			recordsAccepted = false
			log.Printf("ingest records error: %v", err)
		}
	}

	// 应用日志增量入库(v2+);只有成功入库才允许客户端推进日志游标。
	logsAccepted := true
	if req.V >= 2 && len(req.Logs) > 0 {
		if _, err := s.store.InsertLogs(req.DeviceID, req.Logs, now); err != nil {
			logsAccepted = false
			log.Printf("insert logs error: %v", err)
		}
	}

	s.store.PruneIfDue(cfg.ServerRetentionDays, now)
	s.store.PruneLogs(now)

	// 面向客户端的扁平配置(无凭据)。响应形态按协议版本严格隔离:
	// v1 = 0.2.0 现解析键集(不加任何新键);v2 = 增 adaptive/intervals/fixedLocations/logLevel
	var clientCfg map[string]interface{}
	if req.V >= 2 {
		adaptiveCfg := s.am.OptimizeAdaptiveParams(req.DeviceID)
		fixedLocations := s.am.LearnFixedLocations(req.DeviceID, 7)
		clientCfg, err = s.cm.ClientConfig(req.DeviceID, fixedLocations, 2)
		if err != nil {
			clientCfg = map[string]interface{}{"version": cfg.Version,
				"recordIntervalMinutes": cfg.Settings.RecordIntervalMinutes,
				"uploadIntervalMinutes":   cfg.Settings.UploadIntervalMinutes,
				"fixTimeoutSeconds":       cfg.Settings.FixTimeoutSeconds,
				"retentionDays":           cfg.Settings.RetentionDays,
				"plugins":                 map[string]PluginSetting{}}
		}
		clientCfg["adaptive"] = adaptiveCfg
	} else {
		clientCfg, err = s.cm.ClientConfig(req.DeviceID, nil, 1)
		if err != nil {
			clientCfg = map[string]interface{}{"version": cfg.Version,
				"recordIntervalMinutes": cfg.Settings.RecordIntervalMinutes,
				"uploadIntervalMinutes":   cfg.Settings.UploadIntervalMinutes,
				"fixTimeoutSeconds":       cfg.Settings.FixTimeoutSeconds,
				"retentionDays":           cfg.Settings.RetentionDays,
				"plugins":                 map[string]PluginSetting{}}
		}
	}

	// 获取插件清单（灰度发布）
	plugins := s.pm.ListOffers(req.DeviceID, req.V)

	// 获取应用发布信息
	app := s.getAppRelease()

	log.Printf("report device=%s proto=%d points=%d new=%d logs=%d config_version=%d", req.DeviceID, req.V, len(points), fresh, len(req.Logs), req.ConfigVersion)

	var logsAcceptedResponse *bool
	if req.V >= 2 {
		logsAcceptedResponse = &logsAccepted
	}
	c.JSON(http.StatusOK, ReportResponse{
		OK:              true,
		Accepted:        len(points),
		Rejected:        rejected,
		ServerTime:      now,
		Config:          clientCfg,
		App:             app,
		RecordsAccepted: recordsAccepted,
		LogsAccepted:    logsAcceptedResponse,
		Plugins:         plugins,
		MergedDevices:   mergedDevices,
	})
}

// handleDeviceLogs 查询设备应用日志(管理会话)
func (s *Server) handleDeviceLogs(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}
	since, _ := strconv.ParseInt(c.Query("since"), 10, 64)
	limit, _ := strconv.Atoi(c.Query("limit"))
	logs, err := s.store.DeviceLogs(c.Param("id"), since, c.Query("level"), limit)
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "logs": logs})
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
	// sample>0:地图按缩放自适应 —— 先取满 maxQueryRows 再均匀抽稀到 sample 个点;
	// 分页历史不传 sample,走原 limit 语义(ts DESC,前端用 until=最旧ts-1 翻页)
	sample, _ := strconv.Atoi(c.Query("sample"))
	if sample > maxQueryRows {
		sample = maxQueryRows
	}

	fetchLimit := limit
	if sample > 0 {
		fetchLimit = maxQueryRows
	}
	points, err := s.store.Points(deviceID, since, until, fetchLimit)
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	if sample > 0 {
		points = decimate(points, sample)
	}
	total, err := s.store.PointsCount(deviceID, since, until)
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "deviceId": deviceID, "points": points, "total": total})
}

// decimate 把按 ts 单调排列的点均匀抽稀到不超过 target 个(保留全时段覆盖,两端必取)
func decimate(points []Point, target int) []Point {
	if target <= 0 || len(points) <= target {
		return points
	}
	out := make([]Point, 0, target)
	step := float64(len(points)-1) / float64(target-1)
	for i := 0; i < target; i++ {
		out = append(out, points[int(float64(i)*step+0.5)])
	}
	return out
}

// handleSetNickname 设置设备昵称(空串=清除),仅管理会话/admin 令牌可用
func (s *Server) handleSetNickname(c *gin.Context) {
	cfg, err := s.cm.Get()
	if err != nil {
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "config_unavailable", "message": err.Error()}})
		return
	}
	if !s.tokenIn(c, []string{cfg.AdminToken()}) {
		c.JSON(http.StatusUnauthorized, gin.H{"ok": false, "error": gin.H{"code": "unauthorized", "message": "admin token required"}})
		return
	}

	var req struct {
		Nickname string `json:"nickname"`
	}
	if err := c.ShouldBindJSON(&req); err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": err.Error()}})
		return
	}
	nickname := strings.TrimSpace(req.Nickname)
	if len([]rune(nickname)) > 64 {
		c.JSON(http.StatusBadRequest, gin.H{"ok": false, "error": gin.H{"code": "bad_request", "message": "nickname too long (max 64 chars)"}})
		return
	}

	deviceID := c.Param("id")
	if err := s.store.SetNickname(deviceID, nickname); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			c.JSON(http.StatusNotFound, gin.H{"ok": false, "error": gin.H{"code": "device_not_found", "message": "unknown device"}})
			return
		}
		c.JSON(http.StatusInternalServerError, gin.H{"ok": false, "error": gin.H{"code": "internal", "message": err.Error()}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"ok": true, "deviceId": deviceID, "nickname": nickname})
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
	// 管理端预览默认按 v2 形态;传 protocol=1 查看 0.2.0 实际收到的键集
	proto := 2
	if p, e := strconv.Atoi(c.Query("protocol")); e == nil && p >= minProtocol && p <= maxProtocol {
		proto = p
	}
	clientCfg, err := s.cm.ClientConfig(deviceID, nil, proto)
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

// handleLoginPage 显示登录页面(与管理端同一套设计令牌;error 需转义防反射型 XSS)
func (s *Server) handleLoginPage(c *gin.Context) {
	errMsg := html.EscapeString(c.Query("error"))
	htmlPage := `<!DOCTYPE html>
<html lang="zh-CN">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>xcare 位置记录 - 登录</title>
    <style>
        :root {
            --bg: #f3f4f6; --surface: #fff; --border: #e5e7eb; --border-strong: #d1d5db;
            --text: #111827; --muted: #6b7280; --accent: #4f46e5; --accent-hover: #4338ca;
            --danger: #b91c1c; --danger-bg: #fef2f2; --danger-border: #fecaca;
        }
        * { box-sizing: border-box; }
        body { font-family: system-ui, -apple-system, 'Segoe UI', Roboto, 'PingFang SC', 'Microsoft YaHei', sans-serif;
               background: var(--bg); color: var(--text); display: flex; justify-content: center; align-items: center;
               height: 100vh; margin: 0; -webkit-font-smoothing: antialiased; }
        .login-card { background: var(--surface); border: 1px solid var(--border); border-radius: 12px;
                      padding: 32px; width: 340px; }
        .brand { display: flex; align-items: center; gap: 8px; margin-bottom: 4px; }
        .brand-mark { width: 28px; height: 28px; display: inline-flex; align-items: center; justify-content: center;
                      background: var(--accent); color: #fff; border-radius: 6px; font-weight: 600; font-size: 14px; }
        h1 { font-size: 16px; font-weight: 600; margin: 0; }
        .sub { color: var(--muted); font-size: 13px; margin: 0 0 24px 36px; }
        label { display: block; font-size: 12px; color: var(--muted); margin: 0 0 4px; }
        input { width: 100%; height: 36px; padding: 0 10px; margin-bottom: 14px; font-size: 14px; font-family: inherit;
                border: 1px solid var(--border-strong); border-radius: 6px; background: var(--surface); color: var(--text); }
        input:focus { outline: none; border-color: var(--accent); box-shadow: 0 0 0 3px #eef2ff; }
        button { width: 100%; height: 38px; background: var(--accent); color: #fff; border: none; border-radius: 6px;
                 cursor: pointer; font-size: 14px; font-weight: 500; font-family: inherit; }
        button:hover { background: var(--accent-hover); }
        .error { color: var(--danger); background: var(--danger-bg); border: 1px solid var(--danger-border);
                 border-radius: 6px; font-size: 13px; padding: 8px 12px; margin-top: 14px; }
        .error:empty { display: none; }
    </style>
</head>
<body>
    <form class="login-card" method="post" action="` + s.prefix + `/login">
        <div class="brand"><span class="brand-mark">X</span><h1>xcare 位置记录管理</h1></div>
        <p class="sub">管理后台 · 请登录后继续</p>
        <label for="u">用户名</label>
        <input id="u" type="text" name="username" autocomplete="username" required autofocus>
        <label for="p">密码</label>
        <input id="p" type="password" name="password" autocomplete="current-password" required>
        <button type="submit">登录</button>
        <div class="error">` + errMsg + `</div>
    </form>
</body>
</html>`
	c.Data(http.StatusOK, "text/html; charset=utf-8", []byte(htmlPage))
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
