package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func writeSpk(t *testing.T, dir, name string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, name), []byte("fake-spk-content-"+name), 0644); err != nil {
		t.Fatal(err)
	}
}

func newPM(t *testing.T, cfgRaw map[string]interface{}) (*PluginManager, string) {
	t.Helper()
	root := t.TempDir()
	pdir := filepath.Join(root, "plugins")
	os.MkdirAll(pdir, 0755)
	cfgBytes, _ := json.Marshal(cfgRaw)
	cfgPath := filepath.Join(root, "config.json")
	if err := os.WriteFile(cfgPath, cfgBytes, 0600); err != nil {
		t.Fatal(err)
	}
	cm := NewConfigManager(cfgPath)
	return NewPluginManager(root, cm, nil), pdir
}

func offerNames(offers []PluginOffer) map[string]int {
	m := map[string]int{}
	for _, o := range offers {
		m[o.Name] = o.Version
	}
	return m
}

func TestListOffersRolloutGating(t *testing.T) {
	cfg := map[string]interface{}{
		"tokens": map[string]interface{}{"admin": "A", "ingest": []string{"I"}},
		"pluginRollout": map[string]interface{}{
			"location": map[string]interface{}{"version": 6, "rolloutStage": "testing", "targetDevices": []string{"dev-x"}},
		},
	}
	pm, pdir := newPM(t, cfg)
	writeSpk(t, pdir, "location-v4.spk") // 遗留旧版:必须被门掉(曾经的逃逸缺陷)
	writeSpk(t, pdir, "location-v6.spk")
	writeSpk(t, pdir, "device-v1.spk") // 无 rollout 声明:照常下发

	// 目标设备:只见 v6,不见 v4
	got := offerNames(pm.ListOffers("dev-x", 2))
	if v, ok := got["location"]; !ok || v != 6 {
		t.Fatalf("target device offers=%v want location v6", got)
	}
	if _, ok := got["device"]; !ok {
		t.Fatalf("undeclared plugin should always offer: %v", got)
	}

	// 非目标设备:location 完全不出现(含旧 v4)
	got2 := offerNames(pm.ListOffers("dev-other", 2))
	if _, ok := got2["location"]; ok {
		t.Fatalf("non-target must not see any location version: %v", got2)
	}

	// released 阶段:声明版本对所有设备可见,旧版依然隐藏
	cfg["pluginRollout"] = map[string]interface{}{
		"location": map[string]interface{}{"version": 6, "rolloutStage": "released", "targetDevices": []string{"dev-x"}},
	}
	b, _ := json.Marshal(cfg)
	os.WriteFile(filepath.Join(pm.root, "config.json"), b, 0600)
	pm2 := NewPluginManager(pm.root, NewConfigManager(filepath.Join(pm.root, "config.json")), nil)
	got3 := offerNames(pm2.ListOffers("anyone", 2))
	if v, ok := got3["location"]; !ok || v != 6 {
		t.Fatalf("released offers=%v want v6 for all", got3)
	}
	// released 阶段对 v1 同样不下发主线版本(compat 未配置 → v1 无)
	if _, ok := offerNames(pm2.ListOffers("legacy-1", 1))["location"]; ok {
		t.Fatal("v1 device must not receive mainline version even when released")
	}

	// compatVersion=4:v1 设备固定吃 v4 基线(不受 target/stage 影响),v2 各线不受扰
	cfg["pluginRollout"] = map[string]interface{}{
		"location": map[string]interface{}{"version": 6, "rolloutStage": "testing", "targetDevices": []string{"dev-x"}, "compatVersion": 4},
	}
	b2, _ := json.Marshal(cfg)
	os.WriteFile(filepath.Join(pm.root, "config.json"), b2, 0600)
	pm3 := NewPluginManager(pm.root, NewConfigManager(filepath.Join(pm.root, "config.json")), nil)
	v1Got := offerNames(pm3.ListOffers("legacy-honor", 1))
	if v, ok := v1Got["location"]; !ok || v != 4 {
		t.Fatalf("v1 device should get compat v4 baseline: %v", v1Got)
	}
	// 未声明插件(device)对 v1 行为不变
	if _, ok := v1Got["device"]; !ok {
		t.Fatalf("undeclared plugin must still offer to v1: %v", v1Got)
	}
	// v2 线:target 拿 v6、非 target 拿不到,与 compat 无耦合
	if v, ok := offerNames(pm3.ListOffers("dev-x", 2))["location"]; !ok || v != 6 {
		t.Fatal("v2 target must still get v6")
	}
	if _, ok := offerNames(pm3.ListOffers("dev-other", 2))["location"]; ok {
		t.Fatal("v2 non-target must not get v6")
	}
}
