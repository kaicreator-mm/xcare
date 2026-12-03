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
	Plugins            map[string]PluginSetting   `json:"plugins"`
	DevicePlugins      map[string]map[string]PluginSetting `json:"devicePlugins"`
	ServerRetentionDays int                       `json:"serverRetentionDays"`
	PluginRollout      map[string]PluginRollout   `json:"pluginRollout"`
	Adaptive           AdaptiveConfig             `json:"adaptive"`
	Intervals          IntervalsConfig            `json:"intervals"`
	LogLevel           string                     `json:"logLevel"`          // off/error/warn/info(默认 warn)
	DeviceLogLevels    map[string]string          `json:"deviceLogLevels"`   // 按设备覆盖(事故期调 info 全量)
	DeviceIntervals    map[string]IntervalsConfig `json:"deviceIntervals"`   // 按设备覆盖采集周期(把非测试设备钉回生产档,不影响全局测试组)
}

// PluginSetting 单个采集插件的启停与周期(客户端 AppConfig.PluginSetting 对应)
type PluginSetting struct {
	Enabled         *bool `json:"enabled"`
	IntervalMinutes int   `json:"intervalMinutes,omitempty"`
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
	// CompatVersion:v1 协议(0.2.0 兼容线)设备的固定下发版本——设计性冻结,
	// 与主线版本演进完全解耦;0 = v1 设备不下发该插件。
	CompatVersion int `json:"compatVersion,omitempty"`
}

// AdaptiveConfig 自适应采集参数
type AdaptiveConfig struct {
	Enabled                  bool    `json:"enabled"`
	MovingThresholdMeters    float64 `json:"movingThresholdMeters"`
	StationaryThresholdMeters float64 `json:"stationaryThresholdMeters"`
	StationaryCountRequired  int     `json:"stationaryCountRequired"`
	HighFreqTimeoutMinutes   int     `json:"highFreqTimeoutMinutes"`
	AccuracyFilterMeters     float64 `json:"accuracyFilterMeters"`
	// v6 粗测先行(location 插件 v6+):两次粗定位距离 ≤ Gate 且 Acc ≤ MaxAcc 时跳过 GPS
	CoarseGateMeters   float64 `json:"coarseGateMeters"`
	CoarseMaxAccMeters float64 `json:"coarseMaxAccMeters"`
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
	if cfg.Adaptive.CoarseGateMeters == 0 {
		cfg.Adaptive.CoarseGateMeters = 200
	}
	if cfg.Adaptive.CoarseMaxAccMeters == 0 {
		cfg.Adaptive.CoarseMaxAccMeters = 400
	}

	// 管理员账号默认值
	if cfg.Admin.Username == "" {
		cfg.Admin.Username = "admin"
	}
	if cfg.Admin.Password == "" {
		cfg.Admin.Password = "admin123"
	}

	// 日志级别:非法值回落 warn
	switch cfg.LogLevel {
	case "off", "error", "warn", "info":
	default:
		cfg.LogLevel = "warn"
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

// defaultPluginIntervals 与客户端 AppConfig.DEFAULT_PLUGIN_INTERVAL_MIN 同表;
// 表内插件按此默认,未显式配置时服务器也把生效值算出来下发/展示。
var defaultPluginIntervals = map[string]int{
	"cellwifi": 5,
	"sensor":   5,
	"apps":     1440,
}

// MigrateDeviceRefs 设备 ID 归并后,把 config.json 里引用旧 ID 的地方追加新 ID
// (pluginRollout.targetDevices / deviceSettings / devicePlugins / deviceLogLevels)。
// 旧引用保留:历史数据查询仍按旧 ID 命中。无变化时不落盘。
func (cm *ConfigManager) MigrateDeviceRefs(oldID, newID string) error {
	cfg, err := cm.Get()
	if err != nil {
		return err
	}
	changed := false
	for name, r := range cfg.PluginRollout {
		hit := false
		for _, t := range r.TargetDevices {
			if t == newID {
				hit = true
				break
			}
		}
		if !hit {
			for _, t := range r.TargetDevices {
				if t == oldID {
					r.TargetDevices = append(r.TargetDevices, newID)
					cfg.PluginRollout[name] = r
					changed = true
					break
				}
			}
		}
	}
	if v, ok := cfg.DeviceSettings[oldID]; ok {
		if _, exists := cfg.DeviceSettings[newID]; !exists {
			cfg.DeviceSettings[newID] = v
			changed = true
		}
	}
	if v, ok := cfg.DevicePlugins[oldID]; ok {
		if _, exists := cfg.DevicePlugins[newID]; !exists {
			cfg.DevicePlugins[newID] = v
			changed = true
		}
	}
	if v, ok := cfg.DeviceLogLevels[oldID]; ok {
		if _, exists := cfg.DeviceLogLevels[newID]; !exists {
			cfg.DeviceLogLevels[newID] = v
			changed = true
		}
	}
	if v, ok := cfg.DeviceIntervals[oldID]; ok {
		if _, exists := cfg.DeviceIntervals[newID]; !exists {
			cfg.DeviceIntervals[newID] = v
			changed = true
		}
	}
	if changed {
		return cm.Save(cfg)
	}
	return nil
}

// EffectivePlugins 某设备生效的逐插件配置(默认值 ← 全局 ← 设备覆盖)
func (cm *ConfigManager) EffectivePlugins(deviceID string) (map[string]PluginSetting, error) {
	cfg, err := cm.Get()
	if err != nil {
		return nil, err
	}
	out := make(map[string]PluginSetting, len(cfg.Plugins)+5)
	// 默认周期(表内插件;其余插件不预置,落客户端全局 recordInterval)
	for name, iv := range defaultPluginIntervals {
		en := true
		out[name] = PluginSetting{Enabled: &en, IntervalMinutes: iv}
	}
	apply := func(m map[string]PluginSetting) {
		for k, v := range m {
			base := out[k]
			if v.Enabled != nil {
				base.Enabled = v.Enabled
			}
			if v.IntervalMinutes > 0 {
				base.IntervalMinutes = v.IntervalMinutes
			}
			out[k] = base
		}
	}
	apply(cfg.Plugins)
	apply(cfg.DevicePlugins[deviceID])
	return out, nil
}

// ClientConfig 生成上报响应里的 config 对象:扁平键名(与客户端 AppConfig.fromJson
// 契约一致),且**绝不包含 tokens/admin 等凭据**。
// protocol=1 只输出 0.2.0 现解析的键(严格兼容线);protocol>=2 追加
// adaptive/intervals/fixedLocations/logLevel(0.3.0+)。
func (cm *ConfigManager) ClientConfig(deviceID string, fixedLocations []FixedLocation, protocol int) (map[string]interface{}, error) {
	cfg, err := cm.EffectiveConfig(deviceID)
	if err != nil {
		return nil, err
	}
	plugins, err := cm.EffectivePlugins(deviceID)
	if err != nil {
		return nil, err
	}
	logLevel := cfg.LogLevel
	if dev, ok := cfg.DeviceLogLevels[deviceID]; ok && dev != "" {
		switch dev {
		case "off", "error", "warn", "info":
			logLevel = dev
		}
	}
	intervals := cfg.Intervals
	if dev, ok := cfg.DeviceIntervals[deviceID]; ok && dev.Moving > 0 {
		intervals = dev
	}
	// v1 兼容线:严格等于 0.2.0 客户端 AppConfig.fromJson 实际解析的键集,不多发一个
	out := map[string]interface{}{
		"version":               cfg.Version,
		"recordIntervalMinutes": cfg.Settings.RecordIntervalMinutes,
		"uploadIntervalMinutes": cfg.Settings.UploadIntervalMinutes,
		"fixTimeoutSeconds":     cfg.Settings.FixTimeoutSeconds,
		"retentionDays":         cfg.Settings.RetentionDays,
		"plugins":               plugins,
	}
	if protocol >= 2 {
		out["adaptive"] = cfg.Adaptive
		out["intervals"] = intervals
		out["logLevel"] = logLevel
		if len(fixedLocations) > 0 {
			out["fixedLocations"] = fixedLocations
		}
	}
	return out, nil
}

// Save 保存配置（写回 config.json）。
// 注意:不能在这里调 cm.Get()(写锁内再取读锁会死锁);凭据一律取自当前缓存/磁盘旧文件,
// 防止 PUT 半截配置把 tokens/admin 冲掉后落回代码默认值。
func (cm *ConfigManager) Save(cfg *Config) error {
	cm.mu.Lock()
	defer cm.mu.Unlock()

	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	var fileCfg map[string]interface{}
	if err := json.Unmarshal(raw, &fileCfg); err != nil {
		return err
	}

	keep := map[string]interface{}{"tokens": nil, "admin": nil}
	if cm.data != nil {
		keep["tokens"] = map[string]interface{}{
			"admin":  cm.data.Tokens.Admin,
			"ingest": cm.data.Tokens.Ingest,
		}
		keep["admin"] = map[string]interface{}{
			"username": cm.data.Admin.Username,
			"password": cm.data.Admin.Password,
		}
	} else if old, err := os.ReadFile(cm.path); err == nil {
		var diskCfg map[string]interface{}
		if json.Unmarshal(old, &diskCfg) == nil {
			if v, ok := diskCfg["tokens"]; ok {
				keep["tokens"] = v
			}
			if v, ok := diskCfg["admin"]; ok {
				keep["admin"] = v
			}
		}
	}
	// 凭据只认现存配置(文件或缓存):API 传入的 tokens/admin 一律视为不可信,
	// 防止 POST /config 半截请求体把凭据清空后落回代码默认值
	if keep["tokens"] != nil {
		fileCfg["tokens"] = keep["tokens"]
	}
	if keep["admin"] != nil {
		fileCfg["admin"] = keep["admin"]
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

	cm.data = nil // 凭据兜底已失效,下次 Get 从盘重读
	cm.stamp = 0
	return nil
}
