#!/usr/bin/env python3
"""位置记录上报服务 —— 纯标准库、单文件。

- 只监听 127.0.0.1,由反向代理(Caddy)对外提供 HTTPS;
- 数据落 SQLite(root/data/location.db);
- 配置在 root/config.json(令牌 + 全局设置 + 按设备覆盖),保存后自动生效,无需重启;
- 每次上报的响应都带当前生效配置,客户端据此调整记录/上报频率。

用法:
  python3 location_server.py [--root DIR] [--host 127.0.0.1] [--port 8790] [--prefix /location/v1]
"""
from __future__ import annotations

import argparse
import hmac
import json
import logging
import math
import os
import re
import shutil
import sqlite3
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlsplit

LOG = logging.getLogger("location-server")

SUPPORTED_PROTOCOL = 1
MAX_BODY_BYTES = 2 * 1024 * 1024
MAX_POINTS = 1000
MAX_QUERY_ROWS = 5000
TS_MIN = 946684800000  # 2000-01-01T00:00:00Z,早于它的定位时间戳视为无效
TS_FUTURE_TOLERANCE = 86_400_000
DEVICE_ID_RE = re.compile(r"^[A-Za-z0-9._:-]{1,64}$")
POINTS_PATH_RE = re.compile(r"^/devices/([^/]+)/points$")

# 配置项范围与默认值,与 Android 客户端的钳制范围保持一致
SETTING_LIMITS = {
    "recordIntervalMinutes": (1, 1440, 10),
    "uploadIntervalMinutes": (1, 7 * 1440, 60),
    "fixTimeoutSeconds": (5, 300, 45),
    "retentionDays": (0, 3650, 30),
}

DEVICE_COLS = ("device_id", "name", "app_version", "config_version", "first_seen", "last_seen", "last_ts",
               "point_count", "lat", "lon", "acc", "provider", "android_sdk", "diag")
POINT_COLS = ("ts", "lat", "lon", "acc", "alt", "spd", "brg", "provider", "recv_ts")

SCHEMA = """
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
"""


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


def now_ms() -> int:
    return int(time.time() * 1000)


def clamp_int(value, lo: int, hi: int, default: int) -> int:
    """任意 JSON 值 → [lo, hi] 内的整数;看不懂就用默认值。"""
    if value is None or isinstance(value, bool):
        return default
    try:
        n = math.floor(float(value) + 0.5)
    except (TypeError, ValueError, OverflowError):
        return default
    if not math.isfinite(n):
        return default
    return max(lo, min(hi, int(n)))


def _num(value):
    if value is None or isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    f = float(value)
    return f if math.isfinite(f) else None


def _q_int(query, name, default):
    values = query.get(name)
    if not values:
        return default
    try:
        return int(values[0])
    except ValueError:
        raise ApiError(400, "bad_request", f"query parameter {name!r} must be an integer")


def parse_point(item, now: int):
    """单条定位记录校验;不合法返回 None。
    只丢这一条而不是拒绝整批:一条脏数据不该卡住客户端的上报队列。"""
    if not isinstance(item, dict):
        return None
    ts = item.get("ts")
    if isinstance(ts, bool) or not isinstance(ts, int) or not TS_MIN <= ts <= now + TS_FUTURE_TOLERANCE:
        return None
    lat, lon = _num(item.get("lat")), _num(item.get("lon"))
    if lat is None or not -90.0 <= lat <= 90.0 or lon is None or not -180.0 <= lon <= 180.0:
        return None
    acc, alt, spd, brg = (_num(item.get(k)) for k in ("acc", "alt", "spd", "brg"))
    if acc is not None and not 0.0 <= acc <= 10_000_000.0:
        return None
    if alt is not None and not -100_000.0 <= alt <= 1_000_000.0:
        return None
    if spd is not None and not 0.0 <= spd <= 2_000.0:
        return None
    if brg is not None and not 0.0 <= brg <= 360.0:
        return None
    provider = item.get("provider")
    if not isinstance(provider, str):
        provider = None
    return (ts, lat, lon, acc, alt, spd, brg, provider[:32] if provider else None)


def normalize_settings(raw) -> dict:
    return {key: clamp_int(raw.get(key), lo, hi, default) for key, (lo, hi, default) in SETTING_LIMITS.items()} \
        if isinstance(raw, dict) else {key: default for key, (lo, hi, default) in SETTING_LIMITS.items()}


def normalize_config(raw: dict, version: int) -> dict:
    if not isinstance(raw, dict):
        raise ValueError("config.json must be a JSON object")
    tokens = raw.get("tokens") or {}
    ingest = tokens.get("ingest") or []
    if isinstance(ingest, str):
        ingest = [ingest]
    settings = normalize_settings(raw.get("settings"))
    device_settings = raw.get("deviceSettings") or {}
    if not isinstance(device_settings, dict):
        raise ValueError("deviceSettings must be an object")
    return {
        "version": version,
        "admin_token": str(tokens.get("admin") or ""),
        "ingest_tokens": [str(t) for t in ingest if t],
        "settings": settings,
        "device_settings": {str(k): normalize_settings({**settings, **v}) for k, v in device_settings.items()},
        "server_retention_days": clamp_int(raw.get("serverRetentionDays", 365), 0, 36500, 365),
    }


def effective_config(cfg: dict, device_id: str) -> dict:
    """全局设置叠加该设备的覆盖项。version 取自 config.json 的 mtime,改文件即升版。"""
    return {"version": cfg["version"], **cfg["device_settings"].get(device_id, cfg["settings"])}


class Config:
    """config.json 的内存镜像,按 mtime+size 判断是否需要重载。"""

    def __init__(self, path: str):
        self.path = path
        self._lock = threading.Lock()
        self._stamp = None
        self._data = {}

    def get(self) -> dict:
        try:
            st = os.stat(self.path)
        except OSError as e:
            raise ApiError(500, "config_unavailable", f"cannot read config.json: {e}")
        stamp = (st.st_mtime_ns, st.st_size)
        with self._lock:
            if stamp == self._stamp:
                return self._data
            with open(self.path, encoding="utf-8") as f:
                raw = json.load(f)
            data = normalize_config(raw, int(st.st_mtime))
            self._data = data
            self._stamp = stamp
            LOG.info("config loaded: version=%d ingest_tokens=%d devices_overridden=%d",
                     data["version"], len(data["ingest_tokens"]), len(data["device_settings"]))
            return data


class AppRelease:
    """已发布的最新 APK:root/app/latest.json(发布信息) + root/app/latest.apk。按 mtime 缓存,替换文件即生效。"""

    def __init__(self, root: str):
        self.manifest_path = os.path.join(root, "app", "latest.json")
        self.apk_path = os.path.join(root, "app", "latest.apk")
        self._lock = threading.Lock()
        self._stamp = None
        self._info = None

    def get(self):
        """@return 发布信息 dict;未发布、清单损坏或 APK 不在时为 None"""
        try:
            st = os.stat(self.manifest_path)
        except OSError:
            return None
        stamp = (st.st_mtime_ns, st.st_size)
        with self._lock:
            if stamp == self._stamp:
                return self._info
            info = None
            try:
                with open(self.manifest_path, encoding="utf-8") as f:
                    raw = json.load(f)
                code = clamp_int(raw.get("versionCode"), 1, 2**31 - 1, 0)
                sha = str(raw.get("sha256", "")).lower()
                if code and len(sha) == 64 and all(c in "0123456789abcdef" for c in sha) and os.path.isfile(self.apk_path):
                    info = {"versionCode": code, "versionName": str(raw.get("versionName", ""))[:32],
                            "sha256": sha, "size": os.path.getsize(self.apk_path)}
            except (OSError, ValueError):
                info = None
            self._info = info
            self._stamp = stamp
            if info:
                LOG.info("app release published: v%s (%d) %d bytes", info["versionName"], info["versionCode"], info["size"])
            return info


class Store:
    """SQLite 存储。单连接 + 互斥锁:上报量很小(每设备每小时一次),简单比吞吐重要。"""

    def __init__(self, path: str):
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        self._lock = threading.Lock()
        self._last_prune = 0.0
        self._db = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        with self._lock:
            self._db.execute("PRAGMA journal_mode=WAL")
            self._db.execute("PRAGMA synchronous=NORMAL")
            self._db.executescript(SCHEMA)
            cols = {row[1] for row in self._db.execute("PRAGMA table_info(devices)")}
            for name, decl in (("android_sdk", "INTEGER"), ("diag", "TEXT")):  # 老库补列
                if name not in cols:
                    self._db.execute(f"ALTER TABLE devices ADD COLUMN {name} {decl}")

    def ingest(self, device_id, name, app_version, config_version, points, now: int,
               android_sdk=None, diag=None) -> int:
        """写入一批点并更新设备档案。同一设备同一时刻的点重复上报只算一次。@return 新增点数"""
        with self._lock:
            db = self._db
            db.execute("BEGIN")
            try:
                before = db.total_changes
                if points:
                    db.executemany(
                        "INSERT OR IGNORE INTO points(device_id,ts,lat,lon,acc,alt,spd,brg,provider,recv_ts) "
                        "VALUES(?,?,?,?,?,?,?,?,?,?)",
                        [(device_id, *p, now) for p in points],
                    )
                fresh = db.total_changes - before
                db.execute(
                    "INSERT INTO devices(device_id,name,app_version,config_version,first_seen,last_seen,"
                    "point_count,android_sdk,diag) VALUES(?,?,?,?,?,?,?,?,?) "
                    "ON CONFLICT(device_id) DO UPDATE SET name=excluded.name, app_version=excluded.app_version, "
                    "config_version=excluded.config_version, last_seen=excluded.last_seen, "
                    "point_count=devices.point_count+excluded.point_count, "
                    "android_sdk=excluded.android_sdk, diag=excluded.diag",
                    (device_id, name, app_version, config_version, now, now, fresh, android_sdk, diag),
                )
                if points:
                    db.execute("UPDATE devices SET last_ts=MAX(COALESCE(last_ts,0),?) WHERE device_id=?",
                               (max(p[0] for p in points), device_id))
                db.execute("COMMIT")
                return fresh
            except Exception:
                db.execute("ROLLBACK")
                raise

    def prune_if_due(self, retention_days: int, now: int):
        if retention_days <= 0:
            return
        with self._lock:
            if now - self._last_prune < 3_600_000:
                return
            self._last_prune = now
            cur = self._db.execute("DELETE FROM points WHERE ts < ?", (now - retention_days * 86_400_000,))
            if cur.rowcount:
                LOG.info("pruned %d points older than %d days", cur.rowcount, retention_days)

    def devices(self) -> list:
        with self._lock:
            rows = self._db.execute(
                "SELECT d.device_id,d.name,d.app_version,d.config_version,d.first_seen,d.last_seen,d.last_ts,"
                "d.point_count,p.lat,p.lon,p.acc,p.provider,d.android_sdk,d.diag "
                "FROM devices d LEFT JOIN points p ON p.device_id=d.device_id AND p.ts=d.last_ts "
                "ORDER BY d.last_seen DESC"
            ).fetchall()
        out = []
        for r in rows:
            d = dict(zip(DEVICE_COLS, r))
            if d.get("diag"):
                try:
                    d["diag"] = json.loads(d["diag"])
                except ValueError:
                    pass
            out.append(d)
        return out

    def points(self, device_id: str, since: int, until, limit: int) -> list:
        sql = "SELECT ts,lat,lon,acc,alt,spd,brg,provider,recv_ts FROM points WHERE device_id=? AND ts>=?"
        args = [device_id, since]
        if until is not None:
            sql += " AND ts<=?"
            args.append(until)
        sql += " ORDER BY ts DESC LIMIT ?"
        args.append(limit)
        with self._lock:
            rows = self._db.execute(sql, args).fetchall()
        return [dict(zip(POINT_COLS, r)) for r in rows]


class Handler(BaseHTTPRequestHandler):
    server_version = "kaicreator-location/1.0"
    protocol_version = "HTTP/1.1"
    timeout = 120  # 空闲的 keep-alive 连接两分钟后由服务端关闭,不让线程无限挂着

    def do_GET(self):
        self._handle("GET")

    def do_POST(self):
        self._handle("POST")

    def _handle(self, method: str):
        self._body_consumed = False
        try:
            self._route(method)
        except ApiError as e:
            self._send_json(e.status, {"ok": False, "error": {"code": e.code, "message": e.message}})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception:
            LOG.exception("unhandled error: %s %s", method, self.path)
            self._send_json(500, {"ok": False, "error": {"code": "internal", "message": "internal server error"}})

    def log_message(self, fmt, *args):
        LOG.debug("%s %s", self.address_string(), fmt % args)

    # ---------- 路由 ----------

    def _route(self, method: str):
        parts = urlsplit(self.path)
        prefix = self.server.prefix
        path = parts.path
        if path != prefix and not path.startswith(prefix + "/"):
            raise ApiError(404, "not_found", "unknown path")
        rest = path[len(prefix):]
        query = parse_qs(parts.query)

        if method == "POST" and rest == "/report":
            return self._report()
        if method == "GET":
            if rest in ("", "/"):
                return self._index()
            if rest == "/healthz":
                return self._send_json(200, {"ok": True})
            if rest == "/config":
                return self._config(query)
            if rest == "/devices":
                return self._devices()
            if rest == "/app/latest":
                return self._app_latest()
            if rest == "/app/download":
                return self._app_download()
            if rest.startswith("/plugin/"):
                return self._plugin_download(rest[len("/plugin/"):])
            m = POINTS_PATH_RE.match(rest)
            if m:
                return self._points(unquote(m.group(1)), query)
            raise ApiError(404, "not_found", "unknown path")
        raise ApiError(405, "method_not_allowed", f"{method} is not allowed here")

    def _bearer(self):
        header = self.headers.get("Authorization", "")
        if header[:7].lower() != "bearer ":
            return None
        return header[7:].strip()

    def _token_in(self, tokens) -> bool:
        token = self._bearer()
        return token is not None and any(t and hmac.compare_digest(token, t) for t in tokens)

    def _require_admin(self) -> dict:
        cfg = self.server.config.get()
        if not self._token_in([cfg["admin_token"]]):
            raise ApiError(401, "unauthorized", "admin token required")
        return cfg

    # ---------- POST /report ----------

    def _report(self):
        # 先把请求体读完再鉴权:HTTP/1.1 keep-alive 下,没读完的请求体会残留在连接里,
        # 反向代理复用这条连接时,下一个请求的请求行会被污染(实测出现过 '{}GET' → 501)。
        body = self._read_json()
        cfg = self.server.config.get()
        if not self._token_in(cfg["ingest_tokens"]):
            raise ApiError(401, "unauthorized", "invalid or missing bearer token")
        if not isinstance(body, dict):
            raise ApiError(400, "bad_request", "body must be a JSON object")
        version = body.get("v", 1)
        if isinstance(version, bool) or version != SUPPORTED_PROTOCOL:
            raise ApiError(400, "unsupported_version",
                           f"protocol version {version!r} is not supported (server: {SUPPORTED_PROTOCOL})")
        device_id = body.get("deviceId")
        if not isinstance(device_id, str) or not DEVICE_ID_RE.match(device_id):
            raise ApiError(400, "bad_request", "deviceId must be 1-64 chars of [A-Za-z0-9._:-]")
        raw_points = body.get("points", [])
        if not isinstance(raw_points, list):
            raise ApiError(400, "bad_request", "points must be an array")
        if len(raw_points) > MAX_POINTS:
            raise ApiError(413, "too_many_points", f"at most {MAX_POINTS} points per request")

        raw_records = body.get("records", [])
        if not isinstance(raw_records, list):
            raise ApiError(400, "bad_request", "records must be an array")

        now = now_ms()
        points, rejected = [], 0
        for item in raw_points:
            point = parse_point(item, now)
            if point is None:
                rejected += 1
            else:
                points.append(point)

        name = str(body.get("deviceName") or "")[:128]
        app_version = str(body.get("appVersion") or "")[:32]
        config_version = clamp_int(body.get("configVersion"), 0, 2**31 - 1, 0)
        # 诊断信息(Android 版本、权限状态、上次采样时刻…):设备不正常时不用去读手机上的状态页
        android_sdk = clamp_int(body.get("androidSdk"), 0, 1000, -1)
        diag_raw = body.get("diag")
        diag = json.dumps(diag_raw, ensure_ascii=False)[:2048] if isinstance(diag_raw, dict) else None
        fresh = self.server.store.ingest(device_id, name, app_version, config_version, points, now,
                                         android_sdk if android_sdk >= 0 else None, diag)
        self.server.store.prune_if_due(cfg["server_retention_days"], now)
        if rejected:
            LOG.warning("report from %s: %d of %d points rejected as invalid", device_id, rejected, len(raw_points))
        LOG.info("report device=%s points=%d new=%d config_version=%d", device_id, len(points), fresh, config_version)

        # records:其它采集插件的记录(不是定位),最简处理:原样入库,单条带 plugin / ts / data 三个字段
        if raw_records:
            with self.server.store._lock:
                for r in raw_records:
                    plugin = str(r.get("plugin", ""))[:32]
                    ts = r.get("ts")
                    data = r.get("data")
                    if plugin and isinstance(ts, int) and ts > 0:
                        self.server.store._db.execute(
                            "INSERT OR IGNORE INTO records(plugin,ts,data) VALUES(?,?,?)",
                            (plugin, ts, json.dumps(data, ensure_ascii=False) if data is not None else "{}"),
                        )

        app = self.server.app.get()
        if app:
            app = dict(app, url=self.server.prefix + "/app/download")
        # 最简插件下发:读取 root/plugins/ 下已发布的 .spk 文件,按名字列出来
        plugin_offers = self._list_plugin_offers()
        self._send_json(200, {
            "ok": True,
            "accepted": len(points),
            "rejected": rejected,
            "serverTime": now,
            "config": effective_config(cfg, device_id),
            "app": app,
            "recordsAccepted": True,
            "plugins": plugin_offers,
        })

    def _list_plugin_offers(self) -> list:
        """读取 root/plugins/ 下 *.spk 文件,从文件名解析 name 和 version(name-vNNN.spk)。"""
        offers = []
        plugin_dir = os.path.join(self.server.root, "plugins")
        if not os.path.isdir(plugin_dir):
            return offers
        import hashlib
        for fname in sorted(os.listdir(plugin_dir)):
            if not fname.endswith(".spk"):
                continue
            stem = fname[:-4]
            if "-v" not in stem:
                continue
            name, ver_str = stem.rsplit("-v", 1)
            try:
                version = int(ver_str)
            except ValueError:
                continue
            path = os.path.join(plugin_dir, fname)
            sha = hashlib.sha256()
            with open(path, "rb") as f:
                sha.update(f.read())
            offers.append({"name": name, "version": version, "url": self.server.prefix + "/plugin/" + fname, "sha256": sha.hexdigest()})
        return offers

    def _read_json(self):
        length_header = self.headers.get("Content-Length")
        try:
            length = int(length_header) if length_header is not None else -1
        except ValueError:
            length = -1
        if length < 0:
            self.close_connection = True
            raise ApiError(411, "length_required", "Content-Length is required")
        if length > MAX_BODY_BYTES:
            self.close_connection = True  # body 不读,直接断开
            raise ApiError(413, "too_large", f"body exceeds {MAX_BODY_BYTES} bytes")
        raw = self.rfile.read(length)
        self._body_consumed = True
        try:
            return json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            raise ApiError(400, "bad_json", "body is not valid JSON")

    # ---------- 查询 ----------

    def _config(self, query):
        cfg = self.server.config.get()
        if not self._token_in(cfg["ingest_tokens"] + [cfg["admin_token"]]):
            raise ApiError(401, "unauthorized", "invalid or missing bearer token")
        device_id = (query.get("deviceId") or [""])[0]
        self._send_json(200, {"ok": True, "config": effective_config(cfg, device_id)})

    def _devices(self):
        self._require_admin()
        self._send_json(200, {"ok": True, "devices": self.server.store.devices()})

    # ---------- App 发布(客户端自动更新) ----------

    def _app_latest(self):
        cfg = self.server.config.get()
        if not self._token_in(cfg["ingest_tokens"] + [cfg["admin_token"]]):
            raise ApiError(401, "unauthorized", "invalid or missing bearer token")
        app = self.server.app.get()
        if app:
            app = dict(app, url=self.server.prefix + "/app/download")
        self._send_json(200, {"ok": True, "app": app})

    def _plugin_download(self, filename: str):
        cfg = self.server.config.get()
        if not self._token_in(cfg["ingest_tokens"] + [cfg["admin_token"]]):
            raise ApiError(401, "unauthorized", "invalid or missing bearer token")
        if "/" in filename or ".." in filename:
            raise ApiError(400, "bad_request", "invalid plugin filename")
        path = os.path.join(self.server.root, "plugins", filename)
        if not os.path.isfile(path):
            raise ApiError(404, "not_found", "plugin not found")
        size = os.path.getsize(path)
        with open(path, "rb") as f:
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            shutil.copyfileobj(f, self.wfile)

    def _app_download(self):
        cfg = self.server.config.get()
        if not self._token_in(cfg["ingest_tokens"] + [cfg["admin_token"]]):
            raise ApiError(401, "unauthorized", "invalid or missing bearer token")
        try:
            size = os.path.getsize(self.server.app.apk_path)
        except OSError:
            raise ApiError(404, "not_found", "no app published")
        with open(self.server.app.apk_path, "rb") as f:
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            shutil.copyfileobj(f, self.wfile)

    def _points(self, device_id, query):
        self._require_admin()
        since = _q_int(query, "since", 0)
        until = _q_int(query, "until", None)
        limit = max(1, min(MAX_QUERY_ROWS, _q_int(query, "limit", 500)))
        self._send_json(200, {"ok": True, "deviceId": device_id,
                              "points": self.server.store.points(device_id, since, until, limit)})

    # ---------- 页面与响应 ----------

    def _index(self):
        try:
            with open(self.server.index_path, "rb") as f:
                data = f.read()
        except OSError:
            raise ApiError(404, "not_found", "index.html not found")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(data)

    def _send_json(self, status: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        # 请求体没读完(如体积超限直接拒绝):这条连接不能复用,关掉以免残留字节污染下一个请求
        if self.command == "POST" and not self._body_consumed:
            self.close_connection = True
        self.wfile.write(data)


def make_server(root: str, host: str = "127.0.0.1", port: int = 0, prefix: str = "/location/v1") -> ThreadingHTTPServer:
    prefix = prefix.rstrip("/")
    if not prefix.startswith("/"):
        raise ValueError("prefix must start with /")
    httpd = ThreadingHTTPServer((host, port), Handler)
    httpd.prefix = prefix
    httpd.config = Config(os.path.join(root, "config.json"))
    httpd.store = Store(os.path.join(root, "data", "location.db"))
    httpd.app = AppRelease(root)
    httpd.index_path = os.path.join(root, "index.html")
    httpd.root = root
    return httpd


def main():
    ap = argparse.ArgumentParser(description="位置记录上报服务")
    ap.add_argument("--root", default=os.path.dirname(os.path.abspath(__file__)),
                    help="存放 config.json / index.html / data/ 的目录(默认:脚本所在目录)")
    ap.add_argument("--host", default="127.0.0.1", help="监听地址(默认 127.0.0.1,由反向代理对外提供 HTTPS)")
    ap.add_argument("--port", type=int, default=8790)
    ap.add_argument("--prefix", default="/location/v1", help="对外路径前缀(需与反向代理一致)")
    args = ap.parse_args()

    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    httpd = make_server(args.root, args.host, args.port, args.prefix)
    LOG.info("listening on http://%s:%d prefix=%s root=%s", args.host, httpd.server_address[1],
             httpd.prefix, os.path.abspath(args.root))
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
