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
	got := offerNames(pm.ListOffers("dev-x"))
	if v, ok := got["location"]; !ok || v != 6 {
		t.Fatalf("target device offers=%v want location v6", got)
	}
	if _, ok := got["device"]; !ok {
		t.Fatalf("undeclared plugin should always offer: %v", got)
	}

	// 非目标设备:location 完全不出现(含旧 v4)
	got2 := offerNames(pm.ListOffers("dev-other"))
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
	got3 := offerNames(pm2.ListOffers("anyone"))
	if v, ok := got3["location"]; !ok || v != 6 {
		t.Fatalf("released offers=%v want v6 for all", got3)
	}
}
