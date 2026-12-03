package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"github.com/gin-gonic/gin"
)

func newTestServer(t *testing.T) (*gin.Engine, *Store, string) {
	t.Helper()
	gin.SetMode(gin.TestMode)
	root := t.TempDir()
	store, err := NewStore(filepath.Join(root, "data", "location.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })
	cfg := map[string]interface{}{
		"tokens":   map[string]interface{}{"admin": "AT", "ingest": []string{"IT"}},
		"settings": map[string]interface{}{"recordIntervalMinutes": 6, "uploadIntervalMinutes": 30, "fixTimeoutSeconds": 40, "retentionDays": 20},
		"logLevel": "warn",
	}
	b, _ := json.Marshal(cfg)
	if err := os.WriteFile(filepath.Join(root, "config.json"), b, 0600); err != nil {
		t.Fatal(err)
	}
	cm := NewConfigManager(filepath.Join(root, "config.json"))
	srv := &Server{
		store:  store,
		cm:     cm,
		pm:     NewPluginManager(root, cm, store),
		am:     NewAdaptiveManager(store),
		root:   root,
		prefix: "/location/v1",
	}
	e := gin.New()
	e.POST("/report", srv.handleReport)
	e.GET("/devices", srv.handleDevices)
	e.GET("/devices/:id/points", srv.handlePoints)
	e.POST("/devices/:id/nickname", srv.handleSetNickname)
	return e, store, root
}

func postReport(t *testing.T, e *gin.Engine, body map[string]interface{}) *httptest.ResponseRecorder {
	t.Helper()
	raw, _ := json.Marshal(body)
	req := httptest.NewRequest("POST", "/report", bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer IT")
	w := httptest.NewRecorder()
	e.ServeHTTP(w, req)
	return w
}

// adminPost 以 admin 令牌发 JSON POST(昵称/配置类端点鉴权路径)
func adminPost(t *testing.T, e *gin.Engine, path string, body map[string]interface{}) *httptest.ResponseRecorder {
	t.Helper()
	raw, _ := json.Marshal(body)
	req := httptest.NewRequest("POST", path, bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer AT")
	w := httptest.NewRecorder()
	e.ServeHTTP(w, req)
	return w
}

func adminGet(t *testing.T, e *gin.Engine, path string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest("GET", path, nil)
	req.Header.Set("Authorization", "Bearer AT")
	w := httptest.NewRecorder()
	e.ServeHTTP(w, req)
	return w
}

func TestReportV1ResponseShapeLocked(t *testing.T) {
	e, store, _ := newTestServer(t)
	now := 1796000000000
	w := postReport(t, e, map[string]interface{}{
		"v": 1, "deviceId": "old-uuid-dev", "deviceName": "n", "appVersion": "0.2.0", "appVersionCode": 2,
		"points": []map[string]interface{}{{"ts": now, "lat": 1, "lon": 2}},
		// v1 客户端绝不会发这些字段;即便出现(伪造/升级半途)也必须被忽略
		"legacyDeviceIds": []string{"ghost-old"},
		"logs":            []map[string]interface{}{{"seq": 1, "ts": now, "level": "E", "msg": "should be ignored on v1"}},
	})
	if w.Code != 200 {
		t.Fatalf("code=%d body=%s", w.Code, w.Body)
	}
	var resp ReportResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	// config 键集 = 0.2.0 解析面,恰 6 键
	want := map[string]bool{"version": true, "recordIntervalMinutes": true, "uploadIntervalMinutes": true,
		"fixTimeoutSeconds": true, "retentionDays": true, "plugins": true}
	if len(resp.Config) != len(want) {
		t.Fatalf("v1 config keys=%v", resp.Config)
	}
	for k := range resp.Config {
		if !want[k] {
			t.Fatalf("v1 unexpected key %q", k)
		}
	}
	if resp.Config["recordIntervalMinutes"].(float64) != 6 {
		t.Fatalf("record=%v", resp.Config["recordIntervalMinutes"])
	}
	// v1 忽略 legacy 归并与日志
	if len(resp.MergedDevices) != 0 {
		t.Fatalf("v1 must not ack merges: %v", resp.MergedDevices)
	}
	var logs int
	store.db.QueryRow("SELECT COUNT(*) FROM app_logs").Scan(&logs)
	if logs != 0 {
		t.Fatalf("v1 logs must not be stored, got %d", logs)
	}
	if resp.LogsAccepted != nil {
		t.Fatalf("v1 response must not add logsAccepted: %v", *resp.LogsAccepted)
	}
}

func TestReportV2FullPipeline(t *testing.T) {
	e, store, _ := newTestServer(t)
	now := 1796000000000
	// 先造旧设备历史
	postReport(t, e, map[string]interface{}{
		"v": 1, "deviceId": "legacy-uuid", "points": []map[string]interface{}{{"ts": now - 5000, "lat": 3, "lon": 4}},
	})
	// v2 首报:携带 legacy + logs
	w := postReport(t, e, map[string]interface{}{
		"v": 2, "deviceId": "a-androidid", "deviceName": "Xiaomi", "appVersion": "0.3.0", "appVersionCode": 3,
		"points":          []map[string]interface{}{{"ts": now, "lat": 1, "lon": 2}},
		"records":         []map[string]interface{}{{"plugin": "device", "ts": now, "data": map[string]interface{}{"batteryPct": 90}}},
		"legacyDeviceIds": []string{"legacy-uuid"},
		"logs":            []map[string]interface{}{{"seq": 7, "ts": now, "level": "W", "msg": "startForeground failed"}},
	})
	if w.Code != 200 {
		t.Fatalf("code=%d body=%s", w.Code, w.Body)
	}
	var resp ReportResponse
	json.Unmarshal(w.Body.Bytes(), &resp)
	if len(resp.MergedDevices) != 1 || resp.MergedDevices[0] != "legacy-uuid" {
		t.Fatalf("mergedDevices=%v", resp.MergedDevices)
	}
	if !resp.RecordsAccepted {
		t.Fatal("recordsAccepted=false for successfully stored plugin record")
	}
	if resp.LogsAccepted == nil || !*resp.LogsAccepted {
		t.Fatal("logsAccepted must be true after successful v2 log insert")
	}
	for _, k := range []string{"adaptive", "intervals", "logLevel"} {
		if _, ok := resp.Config[k]; !ok {
			t.Fatalf("v2 config missing %q", k)
		}
	}
	// 旧点已归并且新点入库
	var pts int
	store.db.QueryRow("SELECT COUNT(*) FROM points WHERE device_id='a-androidid'").Scan(&pts)
	if pts != 2 {
		t.Fatalf("merged points=%d want 2", pts)
	}
	var lg int
	var level string
	store.db.QueryRow("SELECT COUNT(*), MAX(level) FROM app_logs WHERE device_id='a-androidid'").Scan(&lg, &level)
	if lg != 1 || level != "W" {
		t.Fatalf("stored logs rows=%d level=%s", lg, level)
	}
}

func TestReportReturnsNegativePluginRecordAckWhenPersistenceFails(t *testing.T) {
	e, store, _ := newTestServer(t)
	if _, err := store.db.Exec("DROP TABLE records"); err != nil {
		t.Fatal(err)
	}
	now := int64(1796000000000)
	w := postReport(t, e, map[string]interface{}{
		"v": 2, "deviceId": "records-ack-device",
		"points":  []map[string]interface{}{{"ts": now, "lat": 1, "lon": 2}},
		"records": []map[string]interface{}{{"plugin": "device", "ts": now, "data": map[string]interface{}{"batteryPct": 90}}},
	})
	if w.Code != http.StatusOK {
		t.Fatalf("code=%d body=%s", w.Code, w.Body)
	}
	var resp ReportResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Accepted != 1 || resp.Rejected != 0 {
		t.Fatalf("point ack accepted=%d rejected=%d", resp.Accepted, resp.Rejected)
	}
	if resp.RecordsAccepted {
		t.Fatal("recordsAccepted=true although record persistence failed")
	}
}

func TestReportReturnsNegativeLogAckWhenPersistenceFails(t *testing.T) {
	e, store, _ := newTestServer(t)
	if _, err := store.db.Exec("DROP TABLE app_logs"); err != nil {
		t.Fatal(err)
	}
	now := int64(1796000000000)
	w := postReport(t, e, map[string]interface{}{
		"v": 2, "deviceId": "logs-ack-device",
		"points": []map[string]interface{}{{"ts": now, "lat": 1, "lon": 2}},
		"logs":   []map[string]interface{}{{"seq": 1, "ts": now, "level": "E", "msg": "ack failure"}},
	})
	if w.Code != http.StatusOK {
		t.Fatalf("code=%d body=%s", w.Code, w.Body)
	}
	var resp ReportResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.LogsAccepted == nil || *resp.LogsAccepted {
		t.Fatalf("logsAccepted=%v, want explicit false", resp.LogsAccepted)
	}
}

func TestReportUnsupportedProtocol(t *testing.T) {
	e, _, _ := newTestServer(t)
	w := postReport(t, e, map[string]interface{}{"v": 3, "deviceId": "d", "points": []interface{}{}})
	if w.Code != 400 {
		t.Fatalf("v=3 code=%d want 400 body=%s", w.Code, w.Body)
	}
	w = postReport(t, e, map[string]interface{}{"v": 0, "deviceId": "d", "points": []interface{}{}})
	if w.Code != 400 {
		t.Fatalf("v=0 code=%d want 400", w.Code)
	}
}

func TestNicknameEndpoint(t *testing.T) {
	e, store, _ := newTestServer(t)
	seedPoints(t, store, "dev-1", 1000, 2000, 3000)

	// 无 token → 401
	req := httptest.NewRequest("POST", "/devices/dev-1/nickname", bytes.NewReader([]byte(`{"nickname":"x"}`)))
	req.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	e.ServeHTTP(w, req)
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("no-token code=%d want 401", w.Code)
	}

	// 设置(带首尾空白,应被 trim)
	w = adminPost(t, e, "/devices/dev-1/nickname", map[string]interface{}{"nickname": "  小明的手机  "})
	if w.Code != http.StatusOK {
		t.Fatalf("set code=%d body=%s", w.Code, w.Body)
	}

	// 设备列表带回昵称
	w = adminGet(t, e, "/devices")
	if w.Code != http.StatusOK {
		t.Fatalf("devices code=%d", w.Code)
	}
	var list struct {
		Devices []Device `json:"devices"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &list); err != nil {
		t.Fatal(err)
	}
	if len(list.Devices) != 1 || list.Devices[0].Nickname != "小明的手机" {
		t.Fatalf("devices=%+v want nickname 小明的手机", list.Devices)
	}

	// 未知设备 → 404
	w = adminPost(t, e, "/devices/ghost/nickname", map[string]interface{}{"nickname": "x"})
	if w.Code != http.StatusNotFound {
		t.Fatalf("unknown device code=%d want 404", w.Code)
	}

	// 空串清除
	w = adminPost(t, e, "/devices/dev-1/nickname", map[string]interface{}{"nickname": ""})
	if w.Code != http.StatusOK {
		t.Fatalf("clear code=%d", w.Code)
	}
	var nick string
	store.db.QueryRow("SELECT COALESCE(nickname,'') FROM devices WHERE device_id='dev-1'").Scan(&nick)
	if nick != "" {
		t.Fatalf("nickname=%q want cleared", nick)
	}
}

func TestPointsSamplingAndPagingShape(t *testing.T) {
	e, store, _ := newTestServer(t)
	// 灌 120 个点,ts=1000..120000
	var tss []int64
	for i := 1; i <= 120; i++ {
		tss = append(tss, int64(i*1000))
	}
	seedPoints(t, store, "dev-1", tss...)

	// sample=10:抽稀到 10 个,但 total 是全量 120
	w := adminGet(t, e, "/devices/dev-1/points?since=0&sample=10")
	if w.Code != http.StatusOK {
		t.Fatalf("code=%d body=%s", w.Code, w.Body)
	}
	var resp struct {
		OK    bool    `json:"ok"`
		Total int64   `json:"total"`
		Pts   []Point `json:"points"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Total != 120 {
		t.Fatalf("total=%d want 120", resp.Total)
	}
	if len(resp.Pts) != 10 {
		t.Fatalf("sampled len=%d want 10", len(resp.Pts))
	}
	// 首尾覆盖(DESC 排列:最新在前)
	if resp.Pts[0].TS != 120000 || resp.Pts[9].TS != 1000 {
		t.Fatalf("endpoints not preserved: first=%d last=%d", resp.Pts[0].TS, resp.Pts[9].TS)
	}

	// 历史分页语义:limit=50 无 sample → 原样返回最近 50 个,ts DESC
	w = adminGet(t, e, "/devices/dev-1/points?since=0&limit=50")
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Pts) != 50 || resp.Pts[0].TS != 120000 {
		t.Fatalf("page1 len=%d first=%d want 50/120000", len(resp.Pts), resp.Pts[0].TS)
	}
	// until 游标翻下一页
	w = adminGet(t, e, "/devices/dev-1/points?since=0&limit=50&until=70000")
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Pts) != 50 || resp.Pts[0].TS != 70000 {
		t.Fatalf("page2 len=%d first=%d want 50/70000", len(resp.Pts), resp.Pts[0].TS)
	}
}
