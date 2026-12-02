package main

import (
	"bytes"
	"encoding/json"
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
		"points": []map[string]interface{}{{"ts": now, "lat": 1, "lon": 2}},
		"records": []map[string]interface{}{{"plugin": "device", "ts": now, "data": map[string]interface{}{"batteryPct": 90}}},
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
