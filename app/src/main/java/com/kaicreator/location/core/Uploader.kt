package com.kaicreator.location.core

import android.os.Build
import com.kaicreator.location.BuildConfig
import com.kaicreator.location.data.LocationPoint
import com.kaicreator.location.data.StoredRecord
import com.kaicreator.location.plugin.RemotePlugin
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal sealed interface UploadResult {
    /**
     * [rejected] 是服务端拒绝的定位条数；[recordsAccepted]/[logsAccepted] 表示服务端是否实际持久化。
     * AckPresent 字段用于兼容未返回可选 ACK 的旧协议响应：缺失时保留本地数据，不推进游标；
     * 显式 false 表示本次持久化失败并触发退避重试。
     */
    data class Success(
        val accepted: Int,
        val rejected: Int,
        val config: AppConfig?,
        val recordsAccepted: Boolean,
        val recordsAckPresent: Boolean,
        val logsAccepted: Boolean,
        val logsAckPresent: Boolean,
        val app: UpdateInfo?,
        val plugins: List<RemotePlugin>,
        /** 服务器确认已完成归并的旧设备 ID(v2) */
        val mergedDevices: List<String> = emptyList(),
    ) : UploadResult

    data class Failure(val message: String) : UploadResult
}

/**
 * 把一批记录 POST 给服务器,并在成功时带回答复里的新配置、宿主更新与插件清单。
 * 绝不抛异常:任何失败都收敛成 [UploadResult.Failure],由调用方退避重试、数据留在本地。
 */
internal class Uploader(private val url: String, private val token: String) {

    /**
     * 一次上报。points 是定位记录,records 是其它采集插件的记录;两者都为空也照发(空上报):
     * 用来校验地址/令牌并取回最新配置。[diag] 是设备诊断,没有就不带。
     */
    fun report(
        deviceId: String,
        deviceName: String,
        points: List<LocationPoint>,
        records: List<StoredRecord>,
        cfg: AppConfig,
        diag: JSONObject?,
        legacyDeviceIds: List<String> = emptyList(),
        logsJson: JSONArray? = null,
    ): UploadResult {
        return try {
            val jsonStr = buildBody(deviceId, deviceName, points, records, cfg, diag, legacyDeviceIds, logsJson).toString()
            // Do not copy raw request data into diagnostics.
            val body = jsonStr.toByteArray(Charsets.UTF_8)
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("User-Agent", "kaicreator-location/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.SDK_INT})")
                setFixedLengthStreamingMode(body.size)
            }
            try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val text = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
                parseResponse(code, text, points.size)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            UploadResult.Failure(describe(e))
        }
    }

    private fun buildBody(
        deviceId: String,
        deviceName: String,
        points: List<LocationPoint>,
        records: List<StoredRecord>,
        cfg: AppConfig,
        diag: JSONObject?,
        legacyDeviceIds: List<String>,
        logsJson: JSONArray?,
    ): JSONObject = JSONObject().apply {
        put("v", BuildConfig.PROTOCOL_VERSION)
        if (legacyDeviceIds.isNotEmpty()) put("legacyDeviceIds", JSONArray(legacyDeviceIds))
        logsJson?.let { if (it.length() > 0) put("logs", it) }
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("appVersion", BuildConfig.VERSION_NAME)
        put("appVersionCode", BuildConfig.VERSION_CODE)
        // 当前生效的配置版本,便于服务端判断下发是否已生效
        put("configVersion", cfg.version)
        put("androidSdk", Build.VERSION.SDK_INT)
        put("androidRelease", Build.VERSION.RELEASE)
        diag?.let { put("diag", it) }
        put(
            "points",
            JSONArray(points.map { p ->
                JSONObject().apply {
                    put("ts", p.ts)
                    put("lat", p.lat)
                    put("lon", p.lon)
                    p.acc?.let { put("acc", it) }
                    p.alt?.let { put("alt", it) }
                    p.spd?.let { put("spd", it) }
                    p.brg?.let { put("brg", it) }
                    p.provider?.let { put("provider", it) }
                }
            })
        )
        if (records.isNotEmpty()) {
            put(
                "records",
                JSONArray(records.map { r ->
                    JSONObject().apply {
                        put("plugin", r.plugin)
                        put("ts", r.ts)
                        put("data", parseData(r.data))
                    }
                })
            )
        }
    }

    /** 存库的是 JSON 文本;万一某条不是合法 JSON,原样放进 raw 字段,不让一条坏数据毁掉整批 */
    private fun parseData(text: String): JSONObject = try {
        JSONObject(text)
    } catch (e: JSONException) {
        JSONObject().put("raw", text)
    }

    internal fun parseResponse(code: Int, text: String, sent: Int): UploadResult {
        if (code != 200) {
            val detail = try {
                JSONObject(text).optJSONObject("error")?.optString("message")
            } catch (e: JSONException) {
                null
            }
            return UploadResult.Failure("HTTP $code" + (detail?.let { ": $it" } ?: ""))
        }
        val obj = JSONObject(text)
        if (!obj.optBoolean("ok", false)) {
            return UploadResult.Failure(obj.optJSONObject("error")?.optString("message") ?: "服务器拒绝")
        }
        val merged = obj.optJSONArray("mergedDevices")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        } ?: emptyList()
        val accepted = obj.optInt("accepted", -1)
        val rejected = obj.optInt("rejected", -1)
        if (!SyncBatchAck.pointsComplete(sent, accepted, rejected)) {
            return UploadResult.Failure("incomplete point acknowledgement")
        }
        return UploadResult.Success(
            accepted = accepted,
            rejected = rejected,
            config = AppConfig.fromJson(obj.optJSONObject("config")),
            recordsAccepted = obj.optBoolean("recordsAccepted", false),
            recordsAckPresent = obj.has("recordsAccepted"),
            logsAccepted = obj.optBoolean("logsAccepted", false),
            logsAckPresent = obj.has("logsAccepted"),
            app = UpdateInfo.fromJson(obj.optJSONObject("app")),
            plugins = RemotePlugin.parseAll(obj.optJSONArray("plugins")),
            mergedDevices = merged,
        )
    }

    private fun readBody(stream: InputStream?): String =
        if (stream == null) "" else stream.use { s ->
            val buf = ByteArray(4096)
            val out = StringBuilder()
            while (out.length < MAX_RESPONSE_CHARS) {
                val n = s.read(buf)
                if (n < 0) break
                out.append(String(buf, 0, n, Charsets.UTF_8))
            }
            out.toString()
        }

    /** 取最底层的异常原因(比上层包装更有信息量,如 UnknownHostException / SSLHandshakeException) */
    private fun describe(e: Throwable): String {
        val root = generateSequence(e) { it.cause }.last()
        val msg = root.message?.takeIf { it.isNotBlank() }?.let { ": ${it.take(120)}" } ?: ""
        return (root.javaClass.simpleName + msg).take(160)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_RESPONSE_CHARS = 32_768
    }
}
