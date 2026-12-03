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
	db           *sql.DB
	lastPrune    time.Time
	lastLogPrune time.Time
}

// LogLine 客户端上报的一条应用日志(seq 客户端单调,主键去重幂等)
type LogLine struct {
	Seq   int64  `json:"seq"`
	TS    int64  `json:"ts"`
	Level string `json:"level"`
	Msg   string `json:"msg"`
}

// LogEntry 查询返回的日志行
type LogEntry struct {
	Seq   int64  `json:"seq"`
	TS    int64  `json:"ts"`
	Level string `json:"level"`
	Msg   string `json:"msg"`
	RecvTS int64  `json:"recv_ts"`
}

// Device 设备档案
type Device struct {
	DeviceID      string          `json:"device_id"`
	Name          string          `json:"name"`
	Nickname      string          `json:"nickname"`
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
    diag TEXT,
    nickname TEXT
);
CREATE TABLE IF NOT EXISTS device_alias(
    old_device_id TEXT PRIMARY KEY,
    new_device_id TEXT NOT NULL,
    merged_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS app_logs(
    device_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    ts INTEGER NOT NULL,
    level TEXT NOT NULL,
    msg TEXT NOT NULL,
    recv_ts INTEGER NOT NULL,
    PRIMARY KEY(device_id, seq)
);
CREATE INDEX IF NOT EXISTS app_logs_recv ON app_logs(recv_ts);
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
	// 写并发硬化:单连接串行化 Go 侧写入 + 5s busy 等待外部写者(运维脚本/备份),
	// 否则并发上报撞上 busy_timeout=0 直接 SQLITE_BUSY(实测出现过一次)
	db.SetMaxOpenConns(1)
	if _, err := db.Exec("PRAGMA busy_timeout=5000"); err != nil {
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
	for _, col := range []struct{ name, decl string }{{"android_sdk", "INTEGER"}, {"diag", "TEXT"}, {"nickname", "TEXT"}} {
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
		d.point_count,p.lat,p.lon,p.acc,p.provider,d.android_sdk,d.diag,COALESCE(d.nickname,'')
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
		var nickname string
		if err := rows.Scan(&d.DeviceID, &d.Name, &d.AppVersion, &d.ConfigVersion, &d.FirstSeen, &d.LastSeen, &d.LastTS,
			&d.PointCount, &lat, &lon, &acc, &provider, &androidSDK, &diag, &nickname); err != nil {
			return nil, err
		}
		d.Nickname = nickname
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

// SetNickname 设置/清除(空串)设备昵称。设备不存在返回 sql.ErrNoRows。
func (s *Store) SetNickname(deviceID, nickname string) error {
	res, err := s.db.Exec("UPDATE devices SET nickname=? WHERE device_id=?", nickname, deviceID)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return sql.ErrNoRows
	}
	return nil
}

// PointsCount 时间范围内的定位点总数(供历史分页展示)
func (s *Store) PointsCount(deviceID string, since, until int64) (int64, error) {
	q := "SELECT COUNT(*) FROM points WHERE device_id=? AND ts>=?"
	args := []interface{}{deviceID, since}
	if until > 0 {
		q += " AND ts<=?"
		args = append(args, until)
	}
	var n int64
	if err := s.db.QueryRow(q, args...).Scan(&n); err != nil {
		return 0, err
	}
	return n, nil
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

// MergeDevice 把旧设备 ID(如重装前的随机 UUID)的历史数据一次性归并到新的稳定 ID。
// 幂等:device_alias 命中直接跳过;ts 冲突由 UPDATE OR IGNORE+DELETE 残留处理。
// 返回实际发生归并的旧 ID 列表(无历史数据的旧 ID 不返回,客户端游标同样会清)。
func (s *Store) MergeDevice(newID string, legacyIDs []string, now int64) ([]string, error) {
	merged := []string{}
	for _, old := range legacyIDs {
		if old == "" || old == newID {
			continue
		}
		var mapped string
		err := s.db.QueryRow("SELECT new_device_id FROM device_alias WHERE old_device_id=?", old).Scan(&mapped)
		if err == nil {
			continue // 已归并过,幂等跳过
		} else if err != sql.ErrNoRows {
			return merged, err
		}

		tx, err := s.db.Begin()
		if err != nil {
			return merged, err
		}
		hadData := false
		var cnt int
		if err := tx.QueryRow("SELECT COUNT(*) FROM points WHERE device_id=?", old).Scan(&cnt); err != nil {
			tx.Rollback()
			return merged, err
		}
		if cnt > 0 {
			hadData = true
			// ts 重复的点新行已有 → OR IGNORE 跳过,残留统一删除
			if _, err := tx.Exec("UPDATE OR IGNORE points SET device_id=? WHERE device_id=?", newID, old); err != nil {
				tx.Rollback()
				return merged, err
			}
			if _, err := tx.Exec("DELETE FROM points WHERE device_id=?", old); err != nil {
				tx.Rollback()
				return merged, err
			}
		}

		// devices 行归并:新行不存在则整行改名(身份延续);存在则聚合字段后删旧行
		var (
			oName, oAppVer, oDiag sql.NullString
			oNick                 sql.NullString
			oFirst, oLast, oLastTS, oCount sql.NullInt64
			oSDK                     sql.NullInt64
			hasOld                   = true
		)
		err = tx.QueryRow(`SELECT name,app_version,first_seen,last_seen,last_ts,point_count,android_sdk,COALESCE(diag,''),COALESCE(nickname,'')
			FROM devices WHERE device_id=?`, old).
			Scan(&oName, &oAppVer, &oFirst, &oLast, &oLastTS, &oCount, &oSDK, &oDiag, &oNick)
		if err == sql.ErrNoRows {
			hasOld = false
		} else if err != nil {
			tx.Rollback()
			return merged, err
		}
		if hasOld {
			var (
				nFirst, nLast, nLastTS sql.NullInt64
				nName, nAppVer, nDiag  sql.NullString
				nNick                  sql.NullString
				nSDK                   sql.NullInt64
				hasNew                 = true
			)
			err = tx.QueryRow(`SELECT name,app_version,first_seen,last_seen,last_ts,COALESCE(diag,''),android_sdk,COALESCE(nickname,'')
				FROM devices WHERE device_id=?`, newID).
				Scan(&nName, &nAppVer, &nFirst, &nLast, &nLastTS, &nDiag, &nSDK, &nNick)
			if err == sql.ErrNoRows {
				hasNew = false
			} else if err != nil {
				tx.Rollback()
				return merged, err
			}
			if !hasNew {
				if _, err := tx.Exec("UPDATE devices SET device_id=? WHERE device_id=?", newID, old); err != nil {
					tx.Rollback()
					return merged, err
				}
			} else {
				first := oFirst.Int64
				if nFirst.Valid && nFirst.Int64 < first {
					first = nFirst.Int64
				}
				last := oLast.Int64
				if nLast.Valid && nLast.Int64 > last {
					last = nLast.Int64
				}
				lastTS := oLastTS.Int64
				if nLastTS.Valid && nLastTS.Int64 > lastTS {
					lastTS = nLastTS.Int64
				}
				mergeStr := func(n, o sql.NullString) string {
					if n.Valid && n.String != "" {
						return n.String
					}
					if o.Valid {
						return o.String
					}
					return ""
				}
				sdk := interface{}(nil)
				if nSDK.Valid {
					sdk = nSDK.Int64
				} else if oSDK.Valid {
					sdk = oSDK.Int64
				}
				diag := mergeStr(nDiag, oDiag)
				if diag == "" {
					diag = "{}"
				}
				// 昵称是管理员资产:新 ID 未设置时继承旧 ID 的
				if _, err := tx.Exec(`UPDATE devices SET name=?,app_version=?,first_seen=?,last_seen=?,last_ts=?,android_sdk=?,diag=?,nickname=?
					WHERE device_id=?`,
					mergeStr(nName, oName), mergeStr(nAppVer, oAppVer), first, last, lastTS, sdk, diag, mergeStr(nNick, oNick), newID); err != nil {
					tx.Rollback()
					return merged, err
				}
				if _, err := tx.Exec("DELETE FROM devices WHERE device_id=?", old); err != nil {
					tx.Rollback()
					return merged, err
				}
			}
			// point_count 以实际迁移后的行数为准,避免累加误差
			if _, err := tx.Exec(`UPDATE devices SET point_count=(SELECT COUNT(*) FROM points WHERE points.device_id=devices.device_id) WHERE device_id=?`, newID); err != nil {
				tx.Rollback()
				return merged, err
			}
			hadData = true
		}

		if _, err := tx.Exec("INSERT INTO device_alias(old_device_id,new_device_id,merged_at) VALUES(?,?,?)", old, newID, now); err != nil {
			tx.Rollback()
			return merged, err
		}
		if err := tx.Commit(); err != nil {
			return merged, err
		}
		if hadData {
			merged = append(merged, old)
		}
	}
	return merged, nil
}

// InsertLogs 幂等写入设备日志;level 白名单归一,msg 截 600。单次上限 3000 行。
func (s *Store) InsertLogs(deviceID string, logs []LogLine, now int64) (int, error) {
	if deviceID == "" || len(logs) == 0 {
		return 0, nil
	}
	if len(logs) > 3000 {
		logs = logs[len(logs)-3000:]
	}
	tx, err := s.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	n := 0
	for _, l := range logs {
		if l.Seq <= 0 || l.Msg == "" {
			continue
		}
		switch l.Level {
		case "D", "I", "W", "E":
		default:
			l.Level = "I"
		}
		msg := l.Msg
		if len(msg) > 600 {
			msg = msg[:600]
		}
		ts := l.TS
		if ts <= 0 {
			ts = now
		}
		if _, err := tx.Exec("INSERT OR IGNORE INTO app_logs(device_id,seq,ts,level,msg,recv_ts) VALUES(?,?,?,?,?,?)",
			deviceID, l.Seq, ts, l.Level, msg, now); err != nil {
			return 0, err
		}
		n++
	}
	return n, tx.Commit()
}

// DeviceLogs 查询设备日志:seq 倒序,可选 since/level 过滤,limit 钳 1..2000。
func (s *Store) DeviceLogs(deviceID string, since int64, level string, limit int) ([]LogEntry, error) {
	if limit <= 0 || limit > 2000 {
		limit = 500
	}
	q := "SELECT seq,ts,level,msg,recv_ts FROM app_logs WHERE device_id=?"
	args := []interface{}{deviceID}
	if since > 0 {
		q += " AND ts>=?"
		args = append(args, since)
	}
	if level == "E" || level == "W" {
		q += " AND level IN ('E','W')"
	}
	q += " ORDER BY seq DESC LIMIT ?"
	args = append(args, limit)
	rows, err := s.db.Query(q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []LogEntry{}
	for rows.Next() {
		var e LogEntry
		if err := rows.Scan(&e.Seq, &e.TS, &e.Level, &e.Msg, &e.RecvTS); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, nil
}

// PruneLogs 每小时最多跑一次:删除 7 天前的日志,并把每设备超出 20000 行的旧行裁掉。
func (s *Store) PruneLogs(now int64) {
	if now-s.lastLogPrune.UnixMilli() < 3600000 {
		return
	}
	s.lastLogPrune = time.Now()
	if _, err := s.db.Exec("DELETE FROM app_logs WHERE recv_ts < ?", now-7*86400000); err != nil {
		log.Printf("prune logs error: %v", err)
	}
	devices, err := s.db.Query("SELECT device_id, COUNT(*) FROM app_logs GROUP BY device_id HAVING COUNT(*) > 20000")
	if err != nil {
		log.Printf("prune logs count error: %v", err)
		return
	}
	var over []string
	for devices.Next() {
		var id string
		var c int
		if err := devices.Scan(&id, &c); err == nil {
			over = append(over, id)
		}
	}
	devices.Close()
	for _, id := range over {
		if _, err := s.db.Exec(`DELETE FROM app_logs WHERE device_id=? AND seq NOT IN (
			SELECT seq FROM app_logs WHERE device_id=? ORDER BY seq DESC LIMIT 20000)`, id, id); err != nil {
			log.Printf("prune logs trim error device=%s: %v", id, err)
		}
	}
}

// Close 关闭数据库
func (s *Store) Close() error {
	return s.db.Close()
}
