package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// PluginOffer 插件下发信息
type PluginOffer struct {
	Name    string `json:"name"`
	Version int    `json:"version"`
	URL     string `json:"url"`
	SHA256  string `json:"sha256"`
}

// PluginManager 插件管理器：负责插件清单、灰度发布
type PluginManager struct {
	root  string
	cm    *ConfigManager
	store *Store
}

// NewPluginManager 创建插件管理器
func NewPluginManager(root string, cm *ConfigManager, store *Store) *PluginManager {
	return &PluginManager{root: root, cm: cm, store: store}
}

// ListOffers 按设备与协议版本过滤插件清单。
// protocol>=2(0.3.0+):走主线——只发 rollout.Version,testing 阶段按 targetDevices 灰度;
// protocol==1(0.2.0 兼容线):只发 rollout.CompatVersion(设计性冻结基线,不受 target/阶段约束),
// 未配置 compatVersion 的插件对 v1 设备完全不下发。
func (pm *PluginManager) ListOffers(deviceID string, protocol int) []PluginOffer {
	offers := []PluginOffer{}
	pluginDir := filepath.Join(pm.root, "plugins")
	if _, err := os.Stat(pluginDir); os.IsNotExist(err) {
		return offers
	}

	cfg, err := pm.cm.Get()
	if err != nil {
		log.Printf("get config error: %v", err)
		return offers
	}

	entries, err := os.ReadDir(pluginDir)
	if err != nil {
		log.Printf("read plugin dir error: %v", err)
		return offers
	}

	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".spk") {
			continue
		}

		stem := strings.TrimSuffix(entry.Name(), ".spk")
		if !strings.Contains(stem, "-v") {
			continue
		}

		parts := strings.SplitN(stem, "-v", 2)
		if len(parts) != 2 {
			continue
		}
		name := parts[0]
		version, err := strconv.Atoi(parts[1])
		if err != nil {
			continue
		}

		// 按协议线选目标版本
		rollout, declared := cfg.PluginRollout[name]
		if !declared {
			// 未声明的插件:单一轨道,两线照常下发(行为与历史一致)
		} else {
			targetVersion := rollout.Version
			if protocol < 2 {
				// v1 兼容线:固定吃 compatVersion,主线升级永远不影响它
				if rollout.CompatVersion <= 0 {
					continue
				}
				targetVersion = rollout.CompatVersion
			} else if rollout.RolloutStage == "testing" && len(rollout.TargetDevices) > 0 {
				// 主线灰度验证:仅 target 设备可见声明版本
				found := false
				for _, t := range rollout.TargetDevices {
					if deviceID == t {
						found = true
						break
					}
				}
				if !found {
					continue
				}
			}
			if version != targetVersion {
				continue // 其余版本(遗留旧包)一律不下发
			}
		}

		// 计算 SHA-256
		path := filepath.Join(pluginDir, entry.Name())
		sha, err := fileSHA256(path)
		if err != nil {
			log.Printf("sha256 error for %s: %v", entry.Name(), err)
			continue
		}

		offers = append(offers, PluginOffer{
			Name:    name,
			Version: version,
			URL:     "/location/v1/plugin/" + entry.Name(),
			SHA256:  sha,
		})
	}

	return offers
}

// fileSHA256 计算文件的 SHA-256
func fileSHA256(path string) (string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	hash := sha256.Sum256(data)
	return hex.EncodeToString(hash[:]), nil
}

// PluginInfo 插件信息（用于配置管理）
type PluginInfo struct {
	Name            string `json:"name"`
	Version         int    `json:"version"`
	Loaded          bool   `json:"loaded"`
	Fail            int    `json:"fail"`
	Disabled        bool   `json:"disabled"`
	LastRunAt       int64  `json:"lastRunAt"`
	LastError       string `json:"error"`
	IntervalMinutes int    `json:"intervalMinutes,omitempty"`
}

// GetDevicePlugins 获取设备的插件列表和状态
func (pm *PluginManager) GetDevicePlugins(deviceID string) ([]PluginInfo, error) {
	// 从设备的 diag 字段中解析插件状态
	devices, err := pm.store.Devices()
	if err != nil {
		return nil, err
	}

	for _, d := range devices {
		if d.DeviceID == deviceID {
			if len(d.Diag) == 0 {
				return []PluginInfo{}, nil
			}
			var diag struct {
				Plugins []PluginInfo `json:"plugins"`
			}
			if err := json.Unmarshal(d.Diag, &diag); err != nil {
				return nil, err
			}
			// 叠加服务器侧生效配置,页面展示的是"将下发"的真实值
			eff, err := pm.cm.EffectivePlugins(deviceID)
			if err == nil {
				for i := range diag.Plugins {
					if s, ok := eff[diag.Plugins[i].Name]; ok {
						if s.IntervalMinutes > 0 {
							diag.Plugins[i].IntervalMinutes = s.IntervalMinutes
						}
						if s.Enabled != nil && !*s.Enabled {
							diag.Plugins[i].Disabled = true
						}
					}
				}
			}
			return diag.Plugins, nil
		}
	}
	return []PluginInfo{}, nil
}

// UpdatePluginConfig 更新某设备单个插件的启停/周期。
// 写 DevicePlugins(逐插件),不再误写全局记录间隔。
func (pm *PluginManager) UpdatePluginConfig(deviceID, pluginName string, enabled bool, intervalMinutes int) error {
	cfg, err := pm.cm.Get()
	if err != nil {
		return err
	}
	if cfg.DevicePlugins == nil {
		cfg.DevicePlugins = make(map[string]map[string]PluginSetting)
	}
	dev := cfg.DevicePlugins[deviceID]
	if dev == nil {
		dev = make(map[string]PluginSetting)
	}
	setting := dev[pluginName]
	en := enabled
	setting.Enabled = &en
	if intervalMinutes > 0 {
		setting.IntervalMinutes = intervalMinutes
	}
	dev[pluginName] = setting
	cfg.DevicePlugins[deviceID] = dev

	// 保存配置
	return pm.cm.Save(cfg)
}

// store 存储层引用（已在 PluginManager 结构体中添加）
