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

// ListOffers 根据设备 ID 过滤插件清单（灰度发布）
func (pm *PluginManager) ListOffers(deviceID string) []PluginOffer {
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

		// 灰度发布:凡在 pluginRollout 声明过的插件,**只下发声明版本的文件**——
		// 其余版本(含遗留旧 spk)一律跳过,防止升级 rollout 后旧文件全员逃逸下发
		if rollout, ok := cfg.PluginRollout[name]; ok {
			if rollout.Version != version {
				continue
			}
			if rollout.RolloutStage == "testing" && len(rollout.TargetDevices) > 0 {
				// 灰度验证中:只对指定设备可见
				found := false
				for _, target := range rollout.TargetDevices {
					if deviceID == target {
						found = true
						break
					}
				}
				if !found {
					continue // 跳过,不对其它设备可见
				}
			}
			// released 阶段:声明版本对所有设备可见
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
