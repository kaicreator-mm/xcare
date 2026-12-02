package com.kaicreator.location.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 更新信息的准入校验:三者缺一都不能触发下载安装 */
class UpdateInfoTest {

    private val sha = "a".repeat(64)
    private val url = "/location/v1/app/download"

    @Test
    fun acceptsCompleteInfo() {
        assertTrue(UpdateInfo.isUsable(3, url, sha))
        assertTrue(UpdateInfo.isUsable(3, url, sha.uppercase()))
    }

    @Test
    fun rejectsMissingOrMalformedFields() {
        assertFalse("版本号必须为正", UpdateInfo.isUsable(0, url, sha))
        assertFalse("下载地址不能空", UpdateInfo.isUsable(3, "", sha))
        assertFalse("下载地址不能空", UpdateInfo.isUsable(3, null, sha))
        assertFalse("校验和必须是 64 位十六进制", UpdateInfo.isUsable(3, url, "abc"))
        assertFalse("校验和缺失", UpdateInfo.isUsable(3, url, null))
        assertFalse("下载地址过长视为异常", UpdateInfo.isUsable(3, "x".repeat(2049), sha))
    }
}
