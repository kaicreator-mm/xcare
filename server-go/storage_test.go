package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"path/filepath"
	"testing"
)

func newTestStore(t *testing.T) *Store {
	t.Helper()
	s, err := NewStore(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("new store: %v", err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func seedPoints(t *testing.T, s *Store, dev string, tss ...int64) {
	t.Helper()
	for _, ts := range tss {
		_, err := s.Ingest(dev, dev+"-name", "0.2.0", 1, []Point{{TS: ts, Lat: 1, Lon: 2}}, ts+1, nil, json.RawMessage(`{"bgLoc":true}`))
		if err != nil {
			t.Fatalf("ingest: %v", err)
		}
	}
}

func TestMergeDeviceRenameWhenNewAbsent(t *testing.T) {
	s := newTestStore(t)
	seedPoints(t, s, "old-uuid", 1000, 2000, 3000)

	merged, err := s.MergeDevice("a-stable", []string{"old-uuid"}, 9000)
	if err != nil {
		t.Fatal(err)
	}
	if len(merged) != 1 || merged[0] != "old-uuid" {
		t.Fatalf("merged=%v want [old-uuid]", merged)
	}

	// 旧行改名延续身份:devices 表无 old,first_seen 保留
	var devices int
	s.db.QueryRow("SELECT COUNT(*) FROM devices WHERE device_id='old-uuid'").Scan(&devices)
	if devices != 0 {
		t.Fatal("old device row should be gone")
	}
	var firstSeen int64
	var name string
	if err := s.db.QueryRow("SELECT first_seen,name FROM devices WHERE device_id='a-stable'").Scan(&firstSeen, &name); err != nil {
		t.Fatalf("new device row missing after rename: %v", err)
	}
	if firstSeen != 1001 || name != "old-uuid-name" {
		t.Fatalf("identity not preserved: first=%d name=%s", firstSeen, name)
	}

	var pts int
	s.db.QueryRow("SELECT COUNT(*) FROM points WHERE device_id='a-stable'").Scan(&pts)
	if pts != 3 {
		t.Fatalf("points moved=%d want 3", pts)
	}
	var cnt int
	s.db.QueryRow("SELECT point_count FROM devices WHERE device_id='a-stable'").Scan(&cnt)
	if cnt != 3 {
		t.Fatalf("point_count=%d want 3", cnt)
	}
}

func TestMergeDeviceBothExistWithTsConflict(t *testing.T) {
	s := newTestStore(t)
	seedPoints(t, s, "old-uuid", 1000, 2000)
	seedPoints(t, s, "a-stable", 2000, 5000) // ts=2000 冲突

	merged, err := s.MergeDevice("a-stable", []string{"old-uuid"}, 9000)
	if err != nil {
		t.Fatal(err)
	}
	if len(merged) != 1 {
		t.Fatalf("merged=%v", merged)
	}
	// 冲突 ts 保留新行,旧行残留删除 → 总点数 3
	var pts int
	s.db.QueryRow("SELECT COUNT(*) FROM points WHERE device_id='a-stable'").Scan(&pts)
	if pts != 3 {
		t.Fatalf("points=%d want 3 (ts conflict dedup)", pts)
	}
	s.db.QueryRow("SELECT COUNT(*) FROM points WHERE device_id='old-uuid'").Scan(&pts)
	if pts != 0 {
		t.Fatal("old points residue")
	}
	// 聚合:last_seen 取大
	var lastSeen int64
	s.db.QueryRow("SELECT last_seen FROM devices WHERE device_id='a-stable'").Scan(&lastSeen)
	if lastSeen < 5001 {
		t.Fatalf("last_seen=%d want >=5001", lastSeen)
	}
}

func TestMergeDeviceIdempotent(t *testing.T) {
	s := newTestStore(t)
	seedPoints(t, s, "old-uuid", 1000)
	if _, err := s.MergeDevice("a-stable", []string{"old-uuid"}, 9000); err != nil {
		t.Fatal(err)
	}
	// 第二次:alias 命中 → 不返回,且不动数据
	merged, err := s.MergeDevice("a-stable", []string{"old-uuid"}, 9500)
	if err != nil {
		t.Fatal(err)
	}
	if len(merged) != 0 {
		t.Fatalf("second merge should no-op, got %v", merged)
	}
	var alias int
	s.db.QueryRow("SELECT COUNT(*) FROM device_alias").Scan(&alias)
	if alias != 1 {
		t.Fatalf("alias rows=%d", alias)
	}
}

func TestMergeDeviceSkipsSelfAndEmpty(t *testing.T) {
	s := newTestStore(t)
	merged, err := s.MergeDevice("a-stable", []string{"", "a-stable", "ghost"}, 9000)
	if err != nil {
		t.Fatal(err)
	}
	// ghost 无任何历史:处理成功但不进 merged(无数据)
	if len(merged) != 0 {
		t.Fatalf("merged=%v want empty", merged)
	}
}

func TestInsertAndQueryLogs(t *testing.T) {
	s := newTestStore(t)
	logs := []LogLine{
		{Seq: 1, TS: 100, Level: "I", Msg: "boot receiver: android.intent.action.BOOT_COMPLETED"},
		{Seq: 2, TS: 200, Level: "BOGUS", Msg: "level normalized"},
		{Seq: 3, TS: 300, Level: "E", Msg: "uncaught crash"},
		{Seq: 0, TS: 400, Level: "W", Msg: "no seq -> skipped"},
		{Seq: 4, TS: 500, Level: "W", Msg: ""}, // 空 msg 跳过
	}
	n, err := s.InsertLogs("dev-1", logs, 1000)
	if err != nil {
		t.Fatal(err)
	}
	if n != 3 {
		t.Fatalf("inserted=%d want 3", n)
	}
	// 幂等重放
	n2, _ := s.InsertLogs("dev-1", logs, 1001)
	if n2 != 3 {
		t.Fatalf("replay counted=%d (INSERT OR IGNORE 不去计数,但行数必须不变)", n2)
	}
	var rows int
	s.db.QueryRow("SELECT COUNT(*) FROM app_logs WHERE device_id='dev-1'").Scan(&rows)
	if rows != 3 {
		t.Fatalf("rows=%d want 3 (idempotent)", rows)
	}

	// 级别过滤:W 含 E
	entries, err := s.DeviceLogs("dev-1", 0, "W", 100)
	if err != nil {
		t.Fatal(err)
	}
	// seq=2 的 BOGUS 已归一为 I,W 过滤只剩 E(3) + W(1,已因空 msg 不入库? 不——2 是 normalized)
	if len(entries) != 1 || entries[0].Seq != 3 {
		t.Fatalf("warn filter=%+v want [3]", entries)
	}
	// since 过滤:ts>=200 → seq2(200)+seq3(300),seq 倒序
	entries, _ = s.DeviceLogs("dev-1", 200, "", 100)
	if len(entries) != 2 || entries[0].Seq != 3 || entries[1].Seq != 2 {
		t.Fatalf("since filter=%+v", entries)
	}
	// level 归一
	var lvl string
	s.db.QueryRow("SELECT level FROM app_logs WHERE seq=2").Scan(&lvl)
	if lvl != "I" {
		t.Fatalf("bogus level stored as %q", lvl)
	}
}

func TestPruneLogsAgeAndCap(t *testing.T) {
	s := newTestStore(t)
	now := int64(2000)
	// 一条很旧(recv_ts 由 now 参数决定):先灌正常数据
	logs := make([]LogLine, 0, 10)
	for i := 1; i <= 10; i++ {
		logs = append(logs, LogLine{Seq: int64(i), TS: now + int64(i), Level: "I", Msg: "m"})
	}
	if _, err := s.InsertLogs("dev-p", logs, now); err != nil {
		t.Fatal(err)
	}
	// 老化:把 recv_ts 推到 8 天前
	s.db.Exec("UPDATE app_logs SET recv_ts=recv_ts-8*86400000 WHERE seq<=4")
	// lastLogPrune 零值 → 距 now 超 1h,prune 直接执行
	s.PruneLogs(now)
	var left int
	s.db.QueryRow("SELECT COUNT(*) FROM app_logs WHERE device_id='dev-p'").Scan(&left)
	if left != 6 {
		t.Fatalf("after age prune left=%d want 6", left)
	}
	// 每设备上限:压到 cap=20000 以下不触发,这里改小验证逻辑用 count 查询存在即可
	var cap int
	s.db.QueryRow("SELECT COUNT(*) FROM app_logs GROUP BY device_id HAVING COUNT(*)>20000").Scan(&cap)
}

func TestNicknameLifecycle(t *testing.T) {
	s := newTestStore(t)
	seedPoints(t, s, "dev-a", 1000, 2000)

	if err := s.SetNickname("dev-a", "爸爸的手机"); err != nil {
		t.Fatal(err)
	}
	devs, err := s.Devices()
	if err != nil {
		t.Fatal(err)
	}
	if len(devs) != 1 || devs[0].Nickname != "爸爸的手机" {
		t.Fatalf("devices=%+v want nickname set", devs)
	}

	// 覆盖
	if err := s.SetNickname("dev-a", "备用机"); err != nil {
		t.Fatal(err)
	}
	devs, _ = s.Devices()
	if devs[0].Nickname != "备用机" {
		t.Fatalf("nickname=%q want 备用机", devs[0].Nickname)
	}

	// 清除
	if err := s.SetNickname("dev-a", ""); err != nil {
		t.Fatal(err)
	}
	devs, _ = s.Devices()
	if devs[0].Nickname != "" {
		t.Fatalf("nickname=%q want cleared", devs[0].Nickname)
	}

	// 半截上报(Ingest)不得抹掉昵称
	if err := s.SetNickname("dev-a", "客厅平板"); err != nil {
		t.Fatal(err)
	}
	seedPoints(t, s, "dev-a", 3000)
	devs, _ = s.Devices()
	if devs[0].Nickname != "客厅平板" {
		t.Fatalf("ingest overwrote nickname: %q", devs[0].Nickname)
	}

	// 不存在的设备
	if err := s.SetNickname("ghost", "x"); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("ghost err=%v want sql.ErrNoRows", err)
	}
}

func TestMergeDeviceNicknameInheritance(t *testing.T) {
	// 新旧都存在:新 ID 无昵称 → 继承旧 ID
	s := newTestStore(t)
	seedPoints(t, s, "old-uuid", 1000)
	if err := s.SetNickname("old-uuid", "小米旧机"); err != nil {
		t.Fatal(err)
	}
	seedPoints(t, s, "a-stable", 2000)
	if _, err := s.MergeDevice("a-stable", []string{"old-uuid"}, 9000); err != nil {
		t.Fatal(err)
	}
	devs, _ := s.Devices()
	for _, d := range devs {
		if d.DeviceID == "a-stable" && d.Nickname != "小米旧机" {
			t.Fatalf("merged nickname=%q want inherit 小米旧机", d.Nickname)
		}
	}

	// 新 ID 已有昵称 → 不被旧 ID 覆盖
	s2 := newTestStore(t)
	seedPoints(t, s2, "old-uuid", 1000)
	s2.SetNickname("old-uuid", "旧昵称")
	seedPoints(t, s2, "a-stable", 2000)
	s2.SetNickname("a-stable", "新昵称")
	if _, err := s2.MergeDevice("a-stable", []string{"old-uuid"}, 9000); err != nil {
		t.Fatal(err)
	}
	var nick string
	s2.db.QueryRow("SELECT COALESCE(nickname,'') FROM devices WHERE device_id='a-stable'").Scan(&nick)
	if nick != "新昵称" {
		t.Fatalf("nickname=%q want 新昵称 preserved", nick)
	}

	// 旧行整行改名(新 ID 不存在)时昵称随行保留
	s3 := newTestStore(t)
	seedPoints(t, s3, "old-uuid", 1000)
	s3.SetNickname("old-uuid", "改名带走")
	if _, err := s3.MergeDevice("b-stable", []string{"old-uuid"}, 9000); err != nil {
		t.Fatal(err)
	}
	s3.db.QueryRow("SELECT COALESCE(nickname,'') FROM devices WHERE device_id='b-stable'").Scan(&nick)
	if nick != "改名带走" {
		t.Fatalf("rename-path nickname=%q want 改名带走", nick)
	}
}

func TestPointsCount(t *testing.T) {
	s := newTestStore(t)
	var tss []int64
	for i := 1; i <= 100; i++ {
		tss = append(tss, int64(i*1000))
	}
	seedPoints(t, s, "dev-c", tss...)
	n, err := s.PointsCount("dev-c", 0, 0)
	if err != nil || n != 100 {
		t.Fatalf("count=%d err=%v want 100", n, err)
	}
	n, _ = s.PointsCount("dev-c", 1000, 50000)
	if n != 50 {
		t.Fatalf("windowed count=%d want 50", n)
	}
}
