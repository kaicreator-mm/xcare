package com.kaicreator.location.plugin

import com.kaicreator.location.BuildConfig
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.zip.ZipFile

/** 从 ZIP 包里读出一个条目的全部字节;条目不存在返回 null */
internal fun ZipFile.readEntry(name: String): ByteArray? {
    val entry = getEntry(name) ?: return null
    return getInputStream(entry).use { it.readBytes() }
}

/**
 * 插件包验签。宿主内置一把公钥,只有用对应私钥签过的插件才会被加载——
 * 插件是在手机上执行的代码,这是静默下发的安全底线:服务器或传输通道被攻破也推不了恶意插件。
 *
 * 签名对象 = SHA-256(清单 + 全部 classes*.dex),与 tools/PluginTool.java 的算法一致:
 * 依次喂入 plugin.json 的内容,然后按文件名排序,逐个喂入 DEX 的文件名和内容。
 */
internal object PluginSignature {
    private val DEX_RE = Regex("classes[0-9]*\\.dex")

    fun verify(zip: ZipFile): Boolean {
        try {
            val manifest = zip.readEntry("plugin.json") ?: return false
            val signature = zip.readEntry("plugin.sig") ?: return false
            val dexNames = zip.entries().asSequence()
                .filter { DEX_RE.matches(it.name) }
                .map { it.name }
                .sorted()
                .toList()
            if (dexNames.isEmpty()) return false
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(manifest)
            for (name in dexNames) {
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(zip.readEntry(name) ?: return false)
            }
            val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(hexToBytes(BuildConfig.PLUGIN_PUBLIC_KEY)))
            return Signature.getInstance("SHA256withECDSA").apply {
                initVerify(publicKey)
                update(digest.digest())
            }.verify(signature)
        } catch (e: Exception) {
            return false
        }
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
    }
}
