package com.kaicreator.location.core

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 带令牌鉴权的文件下载:先写临时文件,SHA-256 对得上才改名到位。任何一步不对都返回 null。 */
internal object Downloader {

    /**
     * @param url 相对 [baseUrl] 的路径或完整地址
     * @param target 校验通过后落地的文件
     */
    fun download(context: Context, baseUrl: String, url: String, token: String, sha256Hex: String, target: File, maxBytes: Long): File? {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            val conn = (URL(URL(baseUrl), url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode != 200) {
                L.w("download ${target.name}: HTTP ${conn.responseCode}")
                return null
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        total += n
                        if (total > maxBytes) throw IOException("file too large")
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!hex.equals(sha256Hex, ignoreCase = true)) {
                L.w("download ${target.name}: sha256 mismatch (got $hex)")
                return null
            }
            target.delete()
            if (!tmp.renameTo(target)) return null
            L.i("downloaded ${target.name} ($total bytes, sha256 ok)")
            return target
        } catch (e: Exception) {
            L.w("download ${target.name} failed", e)
            return null
        } finally {
            tmp.delete()
        }
    }
}
