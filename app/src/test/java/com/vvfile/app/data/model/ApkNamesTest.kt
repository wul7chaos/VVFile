package com.vvfile.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 安装包命名规则：下载器加的序号尾巴不能挡住「这是 APK」这件事。 */
class ApkNamesTest {

    @Test
    fun `普通 apk 与大小写都算`() {
        assertTrue(ApkNames.isApkName("a.apk"))
        assertTrue(ApkNames.isApkName("Base.APK"))
        assertTrue(ApkNames.isApkPath("/sdcard/Download/x.apk"))
    }

    @Test
    fun `下载器序号尾巴也认`() {
        assertTrue(ApkNames.isApkName("xxx.apk.1"))
        assertTrue(ApkNames.isApkName("xxx.apk.2"))
        assertTrue(ApkNames.isApkName("xxx.apk.12"))
        assertTrue(ApkNames.isApkName("xxx.apk.1.1"))
        assertTrue(ApkNames.isApkPath("/sdcard/Download/微信.apk.3"))
    }

    @Test
    fun `别的扩展名不能被序号蒙混`() {
        assertFalse(ApkNames.isApkName("a.apks"))
        assertFalse(ApkNames.isApkName("a.apk.zip"))
        assertFalse(ApkNames.isApkName("a.zip.1"))
        assertFalse(ApkNames.isApkName("apk"))
        assertFalse(ApkNames.isApkName("apk.1"))
        assertFalse(ApkNames.isApkName("a.1"))
        assertFalse(ApkNames.isApkName(""))
        // 序号最多剥三层，再多就不认（防止病态文件名）
        assertFalse(ApkNames.isApkName("a.apk.1.1.1.1"))
    }

    @Test
    fun `带序号的算需要改用标准后缀`() {
        assertFalse(ApkNames.hasDownloadSuffix("a.apk"))
        assertTrue(ApkNames.hasDownloadSuffix("a.apk.1"))
    }

    @Test
    fun `列表里显示成安装包图标`() {
        val entry = FileEntry(
            name = "xxx.apk.1",
            path = "/sdcard/Download/xxx.apk.1",
            isDirectory = false,
            size = 0L,
            lastModified = 0L,
        )
        assertEquals(FileKind.Apk, kindOf(entry))
    }
}
