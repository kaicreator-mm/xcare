package main

import (
	"database/sql"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"
)

// Store SQLite 存储层。单连接 + 互斥锁：上报量很小，简单比吞吐重要。
type Store struct {
	db        *sql.DB
	lastPrune time.Time
}

// Device 设备档案
type Device struct {
	DeviceID      string          `json:"device_id"`
	Name          string          `json:"name"`
	AppVersion    string          `json:"app_version"`
	ConfigVersion int64           `json:"config_version"`
	FirstSeen     int64           `json:"first_seen"`
	LastSeen      int64           `json:"last_seen"`
	LastTS        *int64          `json:"last_ts"`
	PointCount    int64           `json:"point_count"`
	Lat           *float64        `json:"lat"`
	Lon           *float64        `json:"lon"`
	Acc           *float64        `json:"acc"`
	Provider      *string         `json:"provider"`
	AndroidSDK    *int            `json:"android_sdk"`
	Diag          json.RawMessage `json:"diag"`
}

// Point 定位记录
type Point struct {
	TS       int64    `json:"ts"`
	Lat      float64  `json:"lat"`
	Lon      float64  `json:"lon"`
	Acc      *float64 `json:"acc"`
	Alt      *float64 `json:"alt"`
	Spd      *float64 `json:"spd"`
	Brg      *float64 `json:"brg"`
	Provider *string  `json:"provider"`
	RecvTS   int64    `json:"recv_ts"`
}

// Record 其它采集插件的记录
type Record struct {
	Plugin string          `json:"plugin"`
	TS     int64           `json:"ts"`
	Data   json.RawMessage `json:"data"`
}

const schema = `
CREATE TABLE IF NOT EXISTS points(
    device_id TEXT NOT NULL,
    ts INTEGER NOT NULL,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    acc REAL, alt REAL, spd REAL, brg REAL, provider TEXT,
    recv_ts INTEGER NOT NULL,
    PRIMARY KEY(device_id, ts)
);
CREATE INDEX IF NOT EXISTS points_ts ON points(ts);
CREATE TABLE IF NOT EXISTS records(
    plugin TEXT NOT NULL,
    ts INTEGER NOT NULL,
    data TEXT NOT NULL,
    synced INTEGER NOT NULL DEFAULT 0,
    synced_at INTEGER,
    PRIMARY KEY(plugin, ts)
);
CREATE INDEX IF NOT EXISTS records_synced_ts ON records(synced, ts);
CREATE TABLE IF NOT EXISTS devices(
    device_id TEXT PRIMARY KEY,
    name TEXT, app_version TEXT, config_version INTEGER, last_ts INTEGER,
    first_seen INTEGER NOT NULL,
    last_seen INTEGER NOT NULL,
    point_count INTEGER NOT NULL DEFAULT 0,
    android_sdk INTEGER,
    diag TEXT
);
`

// NewStore 创建存储层
func NewStore(path string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", path)
	if err != nil {
		return nil, err
	}
	if _, err := db.Exec("PRAGMA journal_mode=WAL"); err != nil {
		return nil, err
	}
	if _, err := db.Exec("PRAGMA synchronous=NORMAL"); err != nil {
		return nil, err
	}
	if _, err := db.Exec(schema); err != nil {
		return nil, err
	}
	// 老库补列
	var cols []string
	rows, err := db.Query("PRAGMA table_info(devices)")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, typ string
		var notnull, pk int
		var dflt interface{}
		if err := rows.Scan(&cid, &name, &typ, &notnull, &dflt, &pk); err != nil {
			return nil, err
		}
		cols = append(cols, name)
	}
	colSet := make(map[string]bool)
	for _, c := range cols {
		colSet[c] = true
	}
	for _, col := range []struct{ name, decl string }{{"android_sdk", "INTEGER"}, {"diag", "TEXT"}} {
		if !colSet[col.name] {
			if _, err := db.Exec(fmt.Sprintf("ALTER TABLE devices ADD COLUMN %s %s", col.name, col.decl)); err != nil {
				return nil, err
			}
		}
	}
	return &Store{db: db}, nil
}

// Ingest 写入一批定位点并更新设备档案。同一设备同一时刻的点重复上报只算一次。
func (s *Store) Ingest(deviceID, name, appVersion string, configVersion int64, points []Point, now int64, androidSDK *int, diag json.RawMessage) (int, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	fresh := 0
	for _, p := range points {
		_, err := tx.Exec(
			"INSERT OR IGNORE INTO points(device_id,ts,lat,lon,acc,alt,spd,brg,provider,recv_ts) VALUES(?,?,?,?,?,?,?,?,?,?)",
			deviceID, p.TS, p.Lat, p.Lon, p.Acc, p.Alt, p.Spd, p.Brg, p.Provider, now,
		)
		if err != nil {
			return 0, err
		}
		fresh++
	}

	var maxTS int64
	for _, p := range points {
		if p.TS > maxTS {
			maxTS = p.TS
		}
	}

	// 空 name/app_version/diag 不覆盖既有值:缺字段的半截上报(异常客户端/重放)
	// 不应抹掉设备诊断,否则插件状态、权限展示全部丢失直到下次正常上报
	_, err = tx.Exec(
		`INSERT INTO devices(device_id,name,app_version,config_version,first_seen,last_seen,point_count,android_sdk,diag)
		VALUES(?,?,?,?,?,?,?,?,?)
		ON CONFLICT(device_id) DO UPDATE SET
		name=COALESCE(NULLIF(excluded.name,''), devices.name),
		app_version=COALESCE(NULLIF(excluded.app_version,''), devices.app_version),
		config_version=excluded.config_version, last_seen=excluded.last_seen,
		point_count=devices.point_count+excluded.point_count,
		android_sdk=COALESCE(excluded.android_sdk, devices.android_sdk),
		diag=CASE WHEN excluded.diag='' OR excluded.diag IS NULL THEN devices.diag ELSE excluded.diag END`,
		deviceID, name, appVersion, configVersion, now, now, fresh, androidSDK, string(diag),
	)
	if err != nil {
		return 0, err
	}

	if maxTS > 0 {
		_, err = tx.Exec("UPDATE devices SET last_ts=MAX(COALESCE(last_ts,0),?) WHERE device_id=?", maxTS, deviceID)
		if err != nil {
			return 0, err
		}
	}

	return fresh, tx.Commit()
}

// IngestRecords 写入其它采集插件的记录
func (s *Store) IngestRecords(records []Record) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	for _, r := range records {
		_, err := tx.Exec(
			"INSERT OR IGNORE INTO records(plugin,ts,data) VALUES(?,?,?)",
			r.Plugin, r.TS, string(r.Data),
		)
		if err != nil {
			return err
		}
	}
	return tx.Commit()
}

// Devices 获取所有设备列表（含最新位置）
func (s *Store) Devices() ([]Device, error) {
	rows, err := s.db.Query(`
		SELECT d.device_id,d.name,d.app_version,d.config_version,d.first_seen,d.last_seen,d.last_ts,
		d.point_count,p.lat,p.lon,p.acc,p.provider,d.android_sdk,d.diag
		FROM devices d LEFT JOIN points p ON p.device_id=d.device_id AND p.ts=d.last_ts
		ORDER BY d.last_seen DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var devices []Device
	for rows.Next() {
		var d Device
		var lat, lon, acc *float64
		var provider *string
		var androidSDK *int
		var diag *string
		if err := rows.Scan(&d.DeviceID, &d.Name, &d.AppVersion, &d.ConfigVersion, &d.FirstSeen, &d.LastSeen, &d.LastTS,
			&d.PointCount, &lat, &lon, &acc, &provider, &androidSDK, &diag); err != nil {
			return nil, err
		}
		d.Lat = lat
		d.Lon = lon
		d.Acc = acc
		d.Provider = provider
		d.AndroidSDK = androidSDK
		if diag != nil && *diag != "" {
			d.Diag = json.RawMessage(*diag)
		} else {
			d.Diag = json.RawMessage("{}")
		}
		devices = append(devices, d)
	}
	return devices, nil
}

// Points 获取设备的历史定位点
func (s *Store) Points(deviceID string, since, until int64, limit int) ([]Point, error) {
	query := "SELECT ts,lat,lon,acc,alt,spd,brg,provider,recv_ts FROM points WHERE device_id=? AND ts>=?"
	args := []interface{}{deviceID, since}
	if until > 0 {
		query += " AND ts<=?"
		args = append(args, until)
	}
	query += " ORDER BY ts DESC LIMIT ?"
	args = append(args, limit)

	rows, err := s.db.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []Point
	for rows.Next() {
		var p Point
		if err := rows.Scan(&p.TS, &p.Lat, &p.Lon, &p.Acc, &p.Alt, &p.Spd, &p.Brg, &p.Provider, &p.RecvTS); err != nil {
			return nil, err
		}
		points = append(points, p)
	}
	return points, nil
}

// PruneIfDue 清理过期定位点
func (s *Store) PruneIfDue(retentionDays int, now int64) {
	if retentionDays <= 0 {
		return
	}
	if now-s.lastPrune.UnixMilli() < 3600000 {
		return
	}
	s.lastPrune = time.Now()
	before := now - int64(retentionDays)*86400000
	result, err := s.db.Exec("DELETE FROM points WHERE ts < ?", before)
	if err != nil {
		log.Printf("prune error: %v", err)
		return
	}
	if n, _ := result.RowsAffected(); n > 0 {
		log.Printf("pruned %d points older than %d days", n, retentionDays)
	}
}

// Close 关闭数据库
func (s *Store) Close() error {
	return s.db.Close()
}
