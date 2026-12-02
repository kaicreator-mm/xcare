"""location_server.py 的单元测试:临时目录里起一个真实 HTTP 服务,用 urllib 把协议全流程打一遍。

运行: cd server && python -m unittest -v test_location_server
"""
import hashlib
import http.client
import json
import os
import shutil
import sqlite3
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

import location_server as srv
import patch_caddy

INGEST = "test-ingest-token"
ADMIN = "test-admin-token"
PREFIX = "/location/v1"


def write_config(root, settings=None, device_settings=None, **overrides):
    config = {
        "tokens": {"admin": ADMIN, "ingest": [INGEST]},
        "settings": {"recordIntervalMinutes": 10, "uploadIntervalMinutes": 60,
                     "fixTimeoutSeconds": 45, "retentionDays": 30},
        "deviceSettings": device_settings or {},
        "serverRetentionDays": 365,
    }
    if settings:
        config["settings"].update(settings)
    config.update(overrides)
    with open(os.path.join(root, "config.json"), "w", encoding="utf-8") as f:
        json.dump(config, f)
    return os.path.join(root, "config.json")


def point(ts, lat=31.2304, lon=121.4737, **extra):
    return {"ts": ts, "lat": lat, "lon": lon, "acc": 12.5, "provider": "gps", **extra}


# 测试点的基准时间:一小时前。必须是近期时间戳——服务端会清理超过保留期的旧点,太老的点入库即被删。
BASE_TS = srv.now_ms() - 3_600_000


class ServerTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="location-server-test-")
        self.config_path = write_config(self.root)
        self.httpd = srv.make_server(self.root)
        self.port = self.httpd.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}{PREFIX}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=5)
        self.httpd.store._db.close()  # Windows 上连接还开着时文件删不掉
        shutil.rmtree(self.root, ignore_errors=True)

    def call(self, method, path, body=None, token=None):
        req = urllib.request.Request(self.base + path, method=method)
        if token:
            req.add_header("Authorization", "Bearer " + token)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, data, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            with e:
                return e.code, json.loads(e.read().decode("utf-8"))

    def report(self, points, device_id="dev-1", token=INGEST, **extra):
        body = {"v": 1, "deviceId": device_id, "deviceName": "Pixel test", "points": points}
        body.update(extra)
        return self.call("POST", "/report", body, token)

    # ---------- 鉴权 ----------

    def test_healthz_needs_no_token(self):
        status, body = self.call("GET", "/healthz")
        self.assertEqual((200, {"ok": True}), (status, body))

    def test_report_requires_valid_ingest_token(self):
        self.assertEqual(401, self.report([], token=None)[0])
        self.assertEqual(401, self.report([], token="wrong")[0])
        self.assertEqual(401, self.report([], token=ADMIN)[0])  # 管理令牌不能当接入令牌用

    def test_admin_endpoints_require_admin_token(self):
        self.assertEqual(401, self.call("GET", "/devices")[0])
        self.assertEqual(401, self.call("GET", "/devices", token=INGEST)[0])  # 接入令牌不能查数据
        self.assertEqual(200, self.call("GET", "/devices", token=ADMIN)[0])

    def test_fails_closed_when_no_ingest_token_configured(self):
        write_config(self.root, tokens={"admin": ADMIN, "ingest": []})
        self.assertEqual(401, self.report([])[0])

    # ---------- 上报 ----------

    def test_report_stores_points_and_returns_effective_config(self):
        status, body = self.report([point(BASE_TS), point(BASE_TS + 600_000)])
        self.assertEqual(200, status)
        self.assertEqual(2, body["accepted"])
        self.assertEqual(0, body["rejected"])
        self.assertEqual({"version": body["config"]["version"], "recordIntervalMinutes": 10,
                          "uploadIntervalMinutes": 60, "fixTimeoutSeconds": 45, "retentionDays": 30}, body["config"])
        self.assertAlmostEqual(time.time(), body["serverTime"] / 1000, delta=30)

        status, body = self.call("GET", "/devices/dev-1/points", token=ADMIN)
        self.assertEqual([BASE_TS + 600_000, BASE_TS], [p["ts"] for p in body["points"]])
        self.assertEqual(12.5, body["points"][0]["acc"])

    def test_reuploading_same_points_is_idempotent(self):
        pts = [point(BASE_TS), point(BASE_TS + 600_000)]
        self.report(pts)
        self.report(pts)
        status, body = self.call("GET", "/devices", token=ADMIN)
        self.assertEqual(1, len(body["devices"]))
        self.assertEqual(2, body["devices"][0]["point_count"])

    def test_empty_report_is_accepted_to_fetch_config(self):
        status, body = self.report([])
        self.assertEqual((200, 0), (status, body["accepted"]))
        self.assertEqual(10, body["config"]["recordIntervalMinutes"])

    def test_device_specific_settings_override_global_ones(self):
        write_config(self.root, settings={"recordIntervalMinutes": 15},
                     device_settings={"dev-x": {"recordIntervalMinutes": 2}})
        self.assertEqual(2, self.report([], device_id="dev-x")[1]["config"]["recordIntervalMinutes"])
        self.assertEqual(60, self.report([], device_id="dev-x")[1]["config"]["uploadIntervalMinutes"])  # 未覆盖的沿用全局
        self.assertEqual(15, self.report([], device_id="dev-y")[1]["config"]["recordIntervalMinutes"])

    def test_invalid_points_are_dropped_but_valid_ones_stored(self):
        now = srv.now_ms()
        pts = [
            point(now - 1000),
            point(now - 2000, lat=999),          # 纬度越界
            point(now - 3000, lon="abc"),        # 非数字
            {"ts": "1700000000000", "lat": 1.0, "lon": 1.0},  # ts 必须是整数
            {"ts": 1, "lat": 1.0, "lon": 1.0},   # 太久以前
            "garbage",
        ]
        status, body = self.report(pts)
        self.assertEqual((200, 1, 5), (status, body["accepted"], body["rejected"]))
        status, body = self.call("GET", "/devices/dev-1/points", token=ADMIN)
        self.assertEqual(1, len(body["points"]))

    def test_structural_errors_reject_whole_request(self):
        self.assertEqual(400, self.report([], v=2)[0])                              # 协议版本不支持
        self.assertEqual(400, self.report([], v=True)[0])                          # true 不是版本号 1
        self.assertEqual(400, self.report([], device_id="bad id with spaces")[0])   # deviceId 非法
        status, body = self.call("POST", "/report", [1, 2], INGEST)                 # body 不是对象
        self.assertEqual((400, "bad_request"), (status, body["error"]["code"]))
        status, body = self.call("POST", "/report", {"v": 1, "deviceId": "dev-1", "points": {}}, INGEST)
        self.assertEqual((400, "bad_request"), (status, body["error"]["code"]))

    def test_too_many_points_rejected(self):
        status, body = self.report([point(BASE_TS + i) for i in range(srv.MAX_POINTS + 1)])
        self.assertEqual((413, "too_many_points"), (status, body["error"]["code"]))

    def test_oversized_body_rejected_without_reading_it(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.putrequest("POST", PREFIX + "/report")
        conn.putheader("Authorization", "Bearer " + INGEST)
        conn.putheader("Content-Length", str(srv.MAX_BODY_BYTES + 1))
        conn.endheaders()
        resp = conn.getresponse()
        self.assertEqual(413, resp.status)
        self.assertEqual("too_large", json.loads(resp.read())["error"]["code"])
        conn.close()

    def test_non_json_body_rejected(self):
        req = urllib.request.Request(self.base + "/report", method="POST", data=b"not json")
        req.add_header("Authorization", "Bearer " + INGEST)
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            urllib.request.urlopen(req, timeout=10)
        with ctx.exception:
            self.assertEqual(400, ctx.exception.code)

    # ---------- 查询 ----------

    def test_devices_lists_last_point_and_history_filters_by_time(self):
        base = BASE_TS
        for i in range(5):
            self.report([point(base + i * 60_000, lat=31.0 + i)])
        status, body = self.call("GET", "/devices", token=ADMIN)
        d = body["devices"][0]
        self.assertEqual(("dev-1", 5, base + 4 * 60_000, 35.0), (d["device_id"], d["point_count"], d["last_ts"], d["lat"]))

        status, body = self.call("GET", f"/devices/dev-1/points?since={base + 2 * 60_000}&until={base + 3 * 60_000}", token=ADMIN)
        self.assertEqual([base + 3 * 60_000, base + 2 * 60_000], [p["ts"] for p in body["points"]])

        status, body = self.call("GET", f"/devices/dev-1/points?limit=1", token=ADMIN)
        self.assertEqual([base + 4 * 60_000], [p["ts"] for p in body["points"]])
        self.assertEqual(400, self.call("GET", "/devices/dev-1/points?limit=abc", token=ADMIN)[0])

    def test_unknown_path_and_method(self):
        self.assertEqual(404, self.call("GET", "/nope", token=ADMIN)[0])
        self.assertEqual(404, self.call("GET", "/location/v9/report")[0])
        self.assertEqual(405, self.call("POST", "/devices", {}, ADMIN)[0])

    def test_keepalive_connection_survives_a_rejected_post_with_body(self):
        # 回归:早期版本在读完请求体之前就鉴权,401 之后残留的请求体会把同一连接上的下一个请求
        # 污染成 '{}GET /…' → 501(经 Caddy 复用后端连接时在线上实际出现)。
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request("POST", PREFIX + "/report", body=json.dumps({"v": 1, "deviceId": "dev-1", "points": []}),
                     headers={"Content-Type": "application/json"})  # 无令牌
        resp = conn.getresponse()
        self.assertEqual(401, resp.status)
        resp.read()
        # 同一条连接继续用
        conn.request("GET", PREFIX + "/healthz")
        resp = conn.getresponse()
        self.assertEqual(200, resp.status)
        self.assertEqual({"ok": True}, json.loads(resp.read()))
        conn.request("POST", PREFIX + "/report", body="not json",
                     headers={"Content-Type": "application/json", "Authorization": "Bearer " + INGEST})
        resp = conn.getresponse()
        self.assertEqual(400, resp.status)
        resp.read()
        conn.request("GET", PREFIX + "/healthz")
        resp = conn.getresponse()
        self.assertEqual(200, resp.status)
        resp.read()
        conn.close()

    # ---------- App 发布(客户端自动更新) ----------

    def publish(self, payload: bytes) -> dict:
        app_dir = os.path.join(self.root, "app")
        os.makedirs(app_dir, exist_ok=True)
        with open(os.path.join(app_dir, "latest.apk"), "wb") as f:
            f.write(payload)
        manifest = {"versionCode": 3, "versionName": "0.2.0", "sha256": hashlib.sha256(payload).hexdigest()}
        with open(os.path.join(app_dir, "latest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f)
        return manifest

    def test_app_endpoints_when_nothing_published(self):
        self.assertEqual((200, {"ok": True, "app": None}), self.call("GET", "/app/latest", token=INGEST))
        self.assertEqual(404, self.call("GET", "/app/download", token=INGEST)[0])
        self.assertEqual(401, self.call("GET", "/app/latest")[0])       # APK 里预填了接入令牌,不能匿名下载
        self.assertEqual(401, self.call("GET", "/app/download")[0])
        status, body = self.report([])
        self.assertIsNone(body["app"])

    def test_published_app_is_served_and_hinted_in_every_report(self):
        payload = b"PK\x03\x04 this is not a real apk but a fixture"
        self.publish(payload)
        status, body = self.call("GET", "/app/latest", token=INGEST)
        self.assertEqual(200, status)
        self.assertEqual({"versionCode": 3, "versionName": "0.2.0", "url": PREFIX + "/app/download",
                          "sha256": hashlib.sha256(payload).hexdigest(), "size": len(payload)}, body["app"])
        status, body = self.report([])
        self.assertEqual(3, body["app"]["versionCode"])
        self.assertEqual("0.2.0", body["app"]["versionName"])
        req = urllib.request.Request(self.base + "/app/download", headers={"Authorization": "Bearer " + INGEST})
        with urllib.request.urlopen(req, timeout=10) as resp:
            self.assertEqual("application/vnd.android.package-archive", resp.headers["Content-Type"])
            self.assertEqual(payload, resp.read())

    def test_broken_release_is_ignored(self):
        payload = b"PK\x03\x04 fixture"
        manifest = self.publish(payload)
        manifest["sha256"] = "not-a-sha256"  # 清单损坏:当作未发布
        with open(os.path.join(self.root, "app", "latest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f)
        time.sleep(0.02)
        st = os.stat(os.path.join(self.root, "app", "latest.json"))
        os.utime(os.path.join(self.root, "app", "latest.json"), (st.st_atime, st.st_mtime + 2))
        self.assertIsNone(self.report([])[1]["app"])
        os.remove(os.path.join(self.root, "app", "latest.apk"))  # 只有清单没有 APK 同样不算发布
        self.assertEqual(404, self.call("GET", "/app/download", token=INGEST)[0])

    def test_report_stores_android_version_and_diagnostics(self):
        diag = {"bgLoc": True, "battExempt": False, "lastTickAt": 1796179695000}
        status, _ = self.report([point(BASE_TS)], androidSdk=34, androidRelease="14", diag=diag)
        self.assertEqual(200, status)
        d = self.call("GET", "/devices", token=ADMIN)[1]["devices"][0]
        self.assertEqual(34, d["android_sdk"])
        self.assertEqual(diag, d["diag"])
        # 不带诊断的老客户端:字段为空而不是报错
        self.assertEqual(200, self.report([], device_id="dev-old")[0])
        old = [x for x in self.call("GET", "/devices", token=ADMIN)[1]["devices"] if x["device_id"] == "dev-old"][0]
        self.assertIsNone(old["android_sdk"])
        self.assertIsNone(old["diag"])

    def test_old_database_gets_new_device_columns(self):
        old_db = os.path.join(self.root, "old.db")
        db = sqlite3.connect(old_db)
        db.execute("CREATE TABLE devices(device_id TEXT PRIMARY KEY, name TEXT, app_version TEXT, "
                   "config_version INTEGER, last_ts INTEGER, first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, "
                   "point_count INTEGER NOT NULL DEFAULT 0)")
        db.execute("INSERT INTO devices VALUES('d1','n','1',0,NULL,1,1,0)")
        db.commit()
        db.close()
        store = srv.Store(old_db)
        try:
            cols = {row[1] for row in store._db.execute("PRAGMA table_info(devices)")}
            self.assertTrue({"android_sdk", "diag"} <= cols)
            self.assertEqual(1, len(store.devices()))  # 老数据仍可读
        finally:
            store._db.close()

    # ---------- 配置热加载 ----------

    def test_config_reloads_after_file_changes(self):
        first = self.report([])[1]["config"]
        time.sleep(0.05)
        write_config(self.root, settings={"recordIntervalMinutes": 3, "uploadIntervalMinutes": 20})
        st = os.stat(self.config_path)
        os.utime(self.config_path, (st.st_atime, st.st_mtime + 2))  # 保证 mtime 变化(即配置版本升版)
        second = self.report([])[1]["config"]
        self.assertEqual(3, second["recordIntervalMinutes"])
        self.assertEqual(20, second["uploadIntervalMinutes"])
        self.assertGreater(second["version"], first["version"])

    def test_out_of_range_settings_are_clamped_like_on_the_client(self):
        write_config(self.root, settings={"recordIntervalMinutes": 0, "uploadIntervalMinutes": 999999,
                                          "fixTimeoutSeconds": "abc", "retentionDays": True})
        cfg = self.report([])[1]["config"]
        self.assertEqual((1, 10080, 45, 30), (cfg["recordIntervalMinutes"], cfg["uploadIntervalMinutes"],
                                             cfg["fixTimeoutSeconds"], cfg["retentionDays"]))

    def test_index_page_is_served_at_prefix_root(self):
        with open(os.path.join(self.root, "index.html"), "w", encoding="utf-8") as f:
            f.write("<html>位置记录</html>")
        with urllib.request.urlopen(self.base + "/", timeout=10) as resp:
            self.assertEqual("text/html; charset=utf-8", resp.headers["Content-Type"])
            self.assertIn("位置记录", resp.read().decode("utf-8"))


CADDYFILE = """{
	https_port 8443
}

ci.kaicreator.com:8443 {
	# BEGIN KAICREATOR OAUTH PUBLIC PAGES
	@kaicreator_oauth_pages path /about.html
	route @kaicreator_oauth_pages {
		root * /var/www/kaicreator-ci
		file_server
	}
	# END KAICREATOR OAUTH PUBLIC PAGES
	encode zstd gzip
	reverse_proxy 127.0.0.1:8000
}

mcp.kaicreator.com:8443 {
	reverse_proxy 127.0.0.1:3100
}
"""


class CaddyPatchTest(unittest.TestCase):
    def ci_block(self, text):
        start = text.index("ci.kaicreator.com:8443 {")
        return text[start:text.index("\n}", start)]

    def test_inserts_route_before_woodpecker_proxy_in_ci_block_only(self):
        new, changed = patch_caddy.patch(CADDYFILE)
        self.assertTrue(changed)
        block = self.ci_block(new)
        # 路由块紧跟在 encode 之后、Woodpecker 兜底代理之前
        self.assertEqual("\tencode zstd gzip\n" + patch_caddy.BLOCK + "\treverse_proxy 127.0.0.1:8000",
                         block[-len("\tencode zstd gzip\n" + patch_caddy.BLOCK + "\treverse_proxy 127.0.0.1:8000"):])
        # 原有的 OAuth 公共页面路由原样保留
        self.assertIn("# BEGIN KAICREATOR OAUTH PUBLIC PAGES", block)
        self.assertIn("file_server", block)
        # 其它站点块不受影响
        self.assertEqual(self.ci_block(CADDYFILE).replace(
            "\treverse_proxy 127.0.0.1:8000", patch_caddy.BLOCK + "\treverse_proxy 127.0.0.1:8000"), block)
        self.assertEqual(1, new.count("reverse_proxy 127.0.0.1:3100"))
        self.assertTrue(new.endswith("mcp.kaicreator.com:8443 {\n\treverse_proxy 127.0.0.1:3100\n}\n"))

    def test_is_idempotent(self):
        once, _ = patch_caddy.patch(CADDYFILE)
        twice, changed = patch_caddy.patch(once)
        self.assertFalse(changed)
        self.assertEqual(once, twice)

    def test_refuses_to_guess_when_anchors_are_ambiguous(self):
        # ci 站点块出现两次:不猜是哪个
        with self.assertRaises(SystemExit):
            patch_caddy.patch(CADDYFILE + "\nci.kaicreator.com:8443 {\n}\n")
        # 把 mcp 块也改成 ci 且换成 8000 端口:块里有两处锚点,同样不猜
        duplicated_anchor = CADDYFILE.replace("mcp.kaicreator.com:8443", "ci.kaicreator.com:8443")
        duplicated_anchor = duplicated_anchor.replace("reverse_proxy 127.0.0.1:3100", "reverse_proxy 127.0.0.1:8000")
        duplicated_anchor = duplicated_anchor.replace("mcp.kaicreator.com", "ci.kaicreator.com")
        with self.assertRaises(SystemExit):
            patch_caddy.patch(duplicated_anchor)

    def test_caddyfile_fixture_still_matches_reality(self):
        # 线上 Caddyfile 若改了结构(站点块/锚点变化),这个夹具要跟着更新,避免测试与现实脱节
        self.assertEqual(1, CADDYFILE.count("ci.kaicreator.com:8443 {"))
        self.assertEqual(1, CADDYFILE.count("\treverse_proxy 127.0.0.1:8000"))


class HelperTest(unittest.TestCase):
    def test_clamp_int_accepts_ints_floats_numeric_strings_and_rejects_garbage(self):
        c = srv.clamp_int
        self.assertEqual(3, c(2.6, 1, 10, 5))
        self.assertEqual(7, c(" 7 ", 1, 10, 5))
        self.assertEqual(10, c(1e300, 1, 10, 5))
        self.assertEqual(1, c(-1e300, 1, 10, 5))
        for garbage in (None, True, "abc", [], float("nan"), float("inf")):
            self.assertEqual(5, c(garbage, 1, 10, 5), garbage)

    def test_normalize_config_accepts_single_ingest_token_string(self):
        cfg = srv.normalize_config({"tokens": {"ingest": "only-one"}}, version=7)
        self.assertEqual((["only-one"], 7), (cfg["ingest_tokens"], cfg["version"]))


if __name__ == "__main__":
    unittest.main()
