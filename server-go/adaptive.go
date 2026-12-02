package main

import (
	"log"
	"math"
	"sort"
	"time"
)

// FixedLocation 固定点（家、办公室等）
type FixedLocation struct {
	Name         string  `json:"name"`
	Lat          float64 `json:"lat"`
	Lon          float64 `json:"lon"`
	RadiusMeters float64 `json:"radiusMeters"`
	Count        int     `json:"count"`
}

// AdaptiveManager 自适应采集管理器：根据设备历史轨迹学习固定点并优化参数
type AdaptiveManager struct {
	store *Store
}

// NewAdaptiveManager 创建自适应采集管理器
func NewAdaptiveManager(store *Store) *AdaptiveManager {
	return &AdaptiveManager{store: store}
}

// LearnFixedLocations 通过设备历史轨迹聚类，自动学习固定点
// 距离 < 200 米的点归为一类，出现次数最多的几个地点自动识别为固定点
func (am *AdaptiveManager) LearnFixedLocations(deviceID string, days int) []FixedLocation {
	if days <= 0 {
		days = 7
	}
	since := nowMillis() - int64(days)*86400000
	points, err := am.store.Points(deviceID, since, 0, 5000)
	if err != nil {
		log.Printf("learn fixed locations error: %v", err)
		return nil
	}
	if len(points) < 3 {
		return nil
	}

	// 简单的聚类：距离 < 200 米的点归为一类
	type cluster struct {
		lat, lon float64
		count    int
	}
	var clusters []cluster

	for _, p := range points {
		found := false
		for i := range clusters {
			if haversine(p.Lat, p.Lon, clusters[i].lat, clusters[i].lon) < 200 {
				clusters[i].count++
				found = true
				break
			}
		}
		if !found {
			clusters = append(clusters, cluster{lat: p.Lat, lon: p.Lon, count: 1})
		}
	}

	// 按出现次数排序，取前 3 个
	sort.Slice(clusters, func(i, j int) bool {
		return clusters[i].count > clusters[j].count
	})

	var locations []FixedLocation
	for i, c := range clusters {
		if i >= 3 {
			break
		}
		locations = append(locations, FixedLocation{
			Name:         generateLocationName(i),
			Lat:          c.lat,
			Lon:          c.lon,
			RadiusMeters: 200,
			Count:        c.count,
		})
	}

	log.Printf("learned %d fixed locations for device %s", len(locations), deviceID)
	return locations
}

// OptimizeAdaptiveParams 根据设备历史轨迹优化移动检测参数
func (am *AdaptiveManager) OptimizeAdaptiveParams(deviceID string) AdaptiveConfig {
	cfg := AdaptiveConfig{
		Enabled:                  true,
		MovingThresholdMeters:    1000,
		StationaryThresholdMeters: 200,
		StationaryCountRequired:  3,
		HighFreqTimeoutMinutes:   0,
		AccuracyFilterMeters:     200,
		// v6 粗测先行参数(location v6+ 插件读取;老插件忽略,无副作用)
		CoarseGateMeters:   200,
		CoarseMaxAccMeters: 400,
	}

	// 获取最近的定位点
	points, err := am.store.Points(deviceID, nowMillis()-7*86400000, 0, 100)
	if err != nil || len(points) < 5 {
		return cfg
	}

	// 分析设备的活动模式
	var distances []float64
	for i := 1; i < len(points); i++ {
		d := haversine(points[i].Lat, points[i].Lon, points[i-1].Lat, points[i-1].Lon)
		distances = append(distances, d)
	}

	// 计算平均距离
	var sum float64
	for _, d := range distances {
		sum += d
	}
	avgDistance := sum / float64(len(distances))

	// 根据设备活动模式调整阈值
	if avgDistance < 50 {
		// 设备基本静止，调大阈值避免 GPS 漂移误触发
		cfg.MovingThresholdMeters = 1000
	} else if avgDistance < 200 {
		// 设备小范围活动，用标准阈值
		cfg.MovingThresholdMeters = 1000
	} else {
		// 设备经常移动，可以用较小阈值
		cfg.MovingThresholdMeters = 500
	}

	return cfg
}

// haversine 计算两个坐标之间的距离（米）
func haversine(lat1, lon1, lat2, lon2 float64) float64 {
	const r = 6371000.0 // 地球半径（米）
	dLat := toRadians(lat2 - lat1)
	dLon := toRadians(lon2 - lon1)
	a := math.Sin(dLat/2)*math.Sin(dLat/2) +
		math.Cos(toRadians(lat1))*math.Cos(toRadians(lat2))*
			math.Sin(dLon/2)*math.Sin(dLon/2)
	return r * 2 * math.Atan2(math.Sqrt(a), math.Sqrt(1-a))
}

func toRadians(degrees float64) float64 {
	return degrees * math.Pi / 180
}

func generateLocationName(index int) string {
	names := []string{"家", "办公室", "常用地点"}
	if index < len(names) {
		return names[index]
	}
	return "地点"
}

func nowMillis() int64 {
	return timeNow().UnixNano() / 1000000
}

// timeNow 返回当前时间（用于测试时可替换）
var timeNow = time.Now
