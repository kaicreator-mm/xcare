package main

import (
	"encoding/json"
	"log"
	"os"
	"sync"
)

// Config 服务器配置
type Config struct {
	Version            int64                      `json:"version"`
	Tokens             Tokens                     `json:"tokens"`
	Admin              AdminConfig                `json:"admin"`
	Settings           Settings                   `json:"settings"`
	DeviceSettings     map[string]Settings        `json:"deviceSettings"`
	ServerRetentionDays int                       `json:"serverRetentionDays"`
	PluginRollout      map[string]PluginRollout   `json:"pluginRollout"`
	Adaptive           AdaptiveConfig             `json:"adaptive"`
	Intervals          IntervalsConfig            `json:"intervals"`
}

// AdminConfig 管理员账号配置
type AdminConfig struct {
	Username string `json:"username"`
	Password string `json:"password"`
}

// Tokens 鉴权令牌
type Tokens struct {
	Admin  string   `json:"admin"`
	Ingest []string `json:"ingest"`
}

// AdminToken 获取管理令牌
func (c *Config) AdminToken() string {
	return c.Tokens.Admin
}

// IngestTokens 获取接入令牌列表
func (c *Config) IngestTokens() []string {
	return c.Tokens.Ingest
}

// Settings 设备配置
type Settings struct {
	RecordIntervalMinutes int `json:"recordIntervalMinutes"`
	UploadIntervalMinutes int `json:"uploadIntervalMinutes"`
	FixTimeoutSeconds     int `json:"fixTimeoutSeconds"`
	RetentionDays         int `json:"retentionDays"`
}

// PluginRollout 插件灰度发布配置
type PluginRollout struct {
	Version       int      `json:"version"`
	TargetDevices []string `json:"targetDevices"`
	RolloutStage  string   `json:"rolloutStage"` // testing / released
}

// AdaptiveConfig 自适应采集参数
type AdaptiveConfig struct {
	Enabled                  bool    `json:"enabled"`
	MovingThresholdMeters    float64 `json:"movingThresholdMeters"`
	StationaryThresholdMeters float64 `json:"stationaryThresholdMeters"`
	StationaryCountRequired  int     `json:"stationaryCountRequired"`
	HighFreqTimeoutMinutes   int     `json:"highFreqTimeoutMinutes"`
	AccuracyFilterMeters     float64 `json:"accuracyFilterMeters"`
}

// IntervalsConfig 采集时段频率配置
type IntervalsConfig struct {
	Moving               int `json:"moving"`
	FixedLocationDay     int `json:"fixedLocationDay"`
	FixedLocationNight   int `json:"fixedLocationNight"`
	Normal               int `json:"normal"`
}

// ConfigManager 配置管理器，按 mtime+size 判断是否需要重载
type ConfigManager struct {
	path  string
	mu    sync.RWMutex
	stamp int64
	data  *Config
}

// NewConfigManager 创建配置管理器
func NewConfigManager(path string) *ConfigManager {
	return &ConfigManager{path: path}
}

// Get 获取配置（自动热加载）
func (cm *ConfigManager) Get() (*Config, error) {
	st, err := os.Stat(cm.path)
	if err != nil {
		return nil, err
	}
	stamp := st.ModTime().UnixNano() + st.Size()

	cm.mu.RLock()
	if cm.stamp == stamp && cm.data != nil {
		data := cm.data
		cm.mu.RUnlock()
		return data, nil
	}
	cm.mu.RUnlock()

	cm.mu.Lock()
	defer cm.mu.Unlock()

	// 双重检查
	if cm.stamp == stamp && cm.data != nil {
		return cm.data, nil
	}

	raw, err := os.ReadFile(cm.path)
	if err != nil {
		return nil, err
	}

	var cfg Config
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return nil, err
	}

	// 默认值
	if cfg.Settings.RecordIntervalMinutes == 0 {
		cfg.Settings.RecordIntervalMinutes = 10
	}
	if cfg.Settings.UploadIntervalMinutes == 0 {
		cfg.Settings.UploadIntervalMinutes = 60
	}
	if cfg.Settings.FixTimeoutSeconds == 0 {
		cfg.Settings.FixTimeoutSeconds = 45
	}
	if cfg.Settings.RetentionDays == 0 {
		cfg.Settings.RetentionDays = 30
	}
	if cfg.ServerRetentionDays == 0 {
		cfg.ServerRetentionDays = 365
	}

	// 自适应采集默认值
	if cfg.Adaptive.MovingThresholdMeters == 0 {
		cfg.Adaptive.MovingThresholdMeters = 1000
	}
	if cfg.Adaptive.StationaryThresholdMeters == 0 {
		cfg.Adaptive.StationaryThresholdMeters = 200
	}
	if cfg.Adaptive.StationaryCountRequired == 0 {
		cfg.Adaptive.StationaryCountRequired = 3
	}
	if cfg.Adaptive.AccuracyFilterMeters == 0 {
		cfg.Adaptive.AccuracyFilterMeters = 200
	}

	// 管理员账号默认值
	if cfg.Admin.Username == "" {
		cfg.Admin.Username = "admin"
	}
	if cfg.Admin.Password == "" {
		cfg.Admin.Password = "admin123"
	}

	// 采集时段频率默认值
	if cfg.Intervals.Moving == 0 {
		cfg.Intervals.Moving = 1
	}
	if cfg.Intervals.FixedLocationDay == 0 {
		cfg.Intervals.FixedLocationDay = 30
	}
	if cfg.Intervals.FixedLocationNight == 0 {
		cfg.Intervals.FixedLocationNight = 120
	}
	if cfg.Intervals.Normal == 0 {
		cfg.Intervals.Normal = 15
	}

	cfg.Version = st.ModTime().Unix()
	cm.data = &cfg
	cm.stamp = stamp

	log.Printf("config loaded: version=%d ingest_tokens=%d devices_overridden=%d",
		cfg.Version, len(cfg.IngestTokens()), len(cfg.DeviceSettings))

	return &cfg, nil
}

// EffectiveConfig 获取某设备生效的配置（全局 + 设备覆盖）
func (cm *ConfigManager) EffectiveConfig(deviceID string) (*Config, error) {
	cfg, err := cm.Get()
	if err != nil {
		return nil, err
	}
	if deviceSettings, ok := cfg.DeviceSettings[deviceID]; ok {
		// 合并全局配置和设备覆盖
		merged := *cfg
		if deviceSettings.RecordIntervalMinutes > 0 {
			merged.Settings.RecordIntervalMinutes = deviceSettings.RecordIntervalMinutes
		}
		if deviceSettings.UploadIntervalMinutes > 0 {
			merged.Settings.UploadIntervalMinutes = deviceSettings.UploadIntervalMinutes
		}
		if deviceSettings.FixTimeoutSeconds > 0 {
			merged.Settings.FixTimeoutSeconds = deviceSettings.FixTimeoutSeconds
		}
		if deviceSettings.RetentionDays > 0 {
			merged.Settings.RetentionDays = deviceSettings.RetentionDays
		}
		return &merged, nil
	}
	return cfg, nil
}

// Save 保存配置（写回 config.json）
func (cm *ConfigManager) Save(cfg *Config) error {
	cm.mu.Lock()
	defer cm.mu.Unlock()

	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}

	// 保留 tokens（不序列化到文件）
	var fileCfg map[string]interface{}
	if err := json.Unmarshal(raw, &fileCfg); err != nil {
		return err
	}
	// 重新添加 tokens（从现有配置读取）
	existing, err := cm.Get()
	if err == nil {
		fileCfg["tokens"] = map[string]interface{}{
			"admin":  existing.Tokens.Admin,
			"ingest": existing.Tokens.Ingest,
		}
	}

	raw, err = json.MarshalIndent(fileCfg, "", "  ")
	if err != nil {
		return err
	}

	// 原子写入
	tmp := cm.path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0600); err != nil {
		return err
	}
	if err := os.Rename(tmp, cm.path); err != nil {
		return err
	}

	cm.stamp = 0 // 强制下次重新加载
	return nil
}
