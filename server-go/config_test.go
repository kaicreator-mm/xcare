package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func writeCfg(t *testing.T, raw map[string]interface{}) *ConfigManager {
	t.Helper()
	p := filepath.Join(t.TempDir(), "config.json")
	b, _ := json.Marshal(raw)
	if err := os.WriteFile(p, b, 0600); err != nil {
		t.Fatal(err)
	}
	return NewConfigManager(p)
}

func TestClientConfigFlatNoCredsAndLogLevel(t *testing.T) {
	cm := writeCfg(t, map[string]interface{}{
		"tokens": map[string]interface{}{"admin": "AT", "ingest": []string{"IT"}},
		"admin":  map[string]interface{}{"username": "u", "password": "p"},
		"settings": map[string]interface{}{
			"recordIntervalMinutes": 7, "uploadIntervalMinutes": 45,
			"fixTimeoutSeconds": 30, "retentionDays": 14,
		},
		"logLevel":         "info",
		"deviceLogLevels":  map[string]interface{}{"dev-x": "off"},
	})
	// v1 形态:严格等于 0.2.0 解析键集,不得出现新键
	v1, err := cm.ClientConfig("dev-a", nil, 1)
	if err != nil {
		t.Fatal(err)
	}
	if v1["recordIntervalMinutes"] != 7 || v1["uploadIntervalMinutes"] != 45 {
		t.Fatalf("flat keys wrong: %v", v1)
	}
	for _, k := range []string{"adaptive", "intervals", "logLevel", "fixedLocations"} {
		if _, exists := v1[k]; exists {
			t.Fatalf("v1 config leaked v2-only key %q: %v", k, v1)
		}
	}
	wantV1 := map[string]bool{"version": true, "recordIntervalMinutes": true, "uploadIntervalMinutes": true,
		"fixTimeoutSeconds": true, "retentionDays": true, "plugins": true}
	for k := range v1 {
		if !wantV1[k] {
			t.Fatalf("unexpected v1 key %q", k)
		}
	}

	// v2 形态:增键齐全
	out, _ := cm.ClientConfig("dev-a", []FixedLocation{{Name: "home", Lat: 1, Lon: 2, RadiusMeters: 200}}, 2)
	if out["logLevel"] != "info" {
		t.Fatalf("logLevel=%v", out["logLevel"])
	}
	if out["adaptive"] == nil || out["intervals"] == nil || out["fixedLocations"] == nil {
		t.Fatalf("v2 keys missing: %v", out)
	}
	b, _ := json.Marshal(out)
	for _, leak := range []string{"tokens", "admin", "ingest", "deviceSettings", "pluginRollout"} {
		if json.Valid(b) && containsStr(string(b), leak) {
			t.Fatalf("client config leaks %q: %s", leak, b)
		}
	}
	// 设备级 logLevel 覆盖
	out2, _ := cm.ClientConfig("dev-x", nil, 2)
	if out2["logLevel"] != "off" {
		t.Fatalf("device logLevel override=%v", out2["logLevel"])
	}
}

func TestLogLevelDefaultsAndInvalid(t *testing.T) {
	cm := writeCfg(t, map[string]interface{}{"logLevel": "verbose"})
	cfg, err := cm.Get()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.LogLevel != "warn" {
		t.Fatalf("invalid level should fall back warn, got %q", cfg.LogLevel)
	}
}

func TestMigrateDeviceRefs(t *testing.T) {
	p := filepath.Join(t.TempDir(), "config.json")
	raw := map[string]interface{}{
		"tokens": map[string]interface{}{"admin": "AT", "ingest": []string{"IT"}},
		"admin":  map[string]interface{}{"username": "u", "password": "p"},
		"pluginRollout": map[string]interface{}{
			"location": map[string]interface{}{"version": 4, "rolloutStage": "testing", "targetDevices": []string{"old-1"}},
		},
		"deviceSettings":  map[string]interface{}{"old-1": map[string]interface{}{"recordIntervalMinutes": 5}},
		"devicePlugins":   map[string]interface{}{"old-1": map[string]interface{}{"sensor": map[string]interface{}{"intervalMinutes": 30, "enabled": true}}},
		"deviceLogLevels": map[string]interface{}{"old-1": "info"},
	}
	b, _ := json.Marshal(raw)
	os.WriteFile(p, b, 0600)
	cm := NewConfigManager(p)
	if err := cm.MigrateDeviceRefs("old-1", "new-2"); err != nil {
		t.Fatal(err)
	}
	// 重新从盘读原始 JSON 验证(绕过缓存)
	b2, _ := os.ReadFile(p)
	var got map[string]interface{}
	json.Unmarshal(b2, &got)

	tg := got["pluginRollout"].(map[string]interface{})["location"].(map[string]interface{})["targetDevices"].([]interface{})
	if len(tg) != 2 || tg[1] != "new-2" {
		t.Fatalf("targets=%v", tg)
	}
	if _, ok := got["deviceSettings"].(map[string]interface{})["new-2"]; !ok {
		t.Fatal("deviceSettings not migrated")
	}
	if _, ok := got["devicePlugins"].(map[string]interface{})["new-2"]; !ok {
		t.Fatal("devicePlugins not migrated")
	}
	if got["deviceLogLevels"].(map[string]interface{})["new-2"] != "info" {
		t.Fatal("deviceLogLevels not migrated")
	}
	// 凭据必须原样保留
	toks := got["tokens"].(map[string]interface{})
	if toks["admin"] != "AT" {
		t.Fatalf("creds lost: %v", toks)
	}
	if got["admin"].(map[string]interface{})["password"] != "p" {
		t.Fatal("admin password lost on Save")
	}

	// 幂等:再次迁移不重复 append
	if err := cm.MigrateDeviceRefs("old-1", "new-2"); err != nil {
		t.Fatal(err)
	}
	b3, _ := os.ReadFile(p)
	json.Unmarshal(b3, &got)
	tg = got["pluginRollout"].(map[string]interface{})["location"].(map[string]interface{})["targetDevices"].([]interface{})
	if len(tg) != 2 {
		t.Fatalf("targets duplicated: %v", tg)
	}
}

func TestDeviceIntervalsOverride(t *testing.T) {
	cm := writeCfg(t, map[string]interface{}{
		"tokens":    map[string]interface{}{"admin": "A", "ingest": []string{"I"}},
		"intervals": map[string]interface{}{"moving": 1, "fixedLocationDay": 1, "fixedLocationNight": 1, "normal": 1},
		"deviceIntervals": map[string]interface{}{
			"prod-dev": map[string]interface{}{"moving": 1, "fixedLocationDay": 30, "fixedLocationNight": 120, "normal": 15},
		},
	})
	// 测试设备吃全局 1/1/1/1
	out, _ := cm.ClientConfig("test-dev", nil, 2)
	iv := out["intervals"].(IntervalsConfig)
	if iv.Normal != 1 {
		t.Fatalf("global intervals leaked: %+v", iv)
	}
	// 非测试设备被钉回生产档
	out2, _ := cm.ClientConfig("prod-dev", nil, 2)
	iv2 := out2["intervals"].(IntervalsConfig)
	if iv2.Normal != 15 || iv2.FixedLocationNight != 120 {
		t.Fatalf("device intervals override failed: %+v", iv2)
	}
}

func containsStr(h, n string) bool {
	for i := 0; i+len(n) <= len(h); i++ {
		if h[i:i+len(n)] == n {
			return true
		}
	}
	return false
}
