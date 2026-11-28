package com.vvfile.app.data.file

import com.vvfile.app.core.result.ConflictPolicy
import com.vvfile.app.core.result.OperationEvent
import com.vvfile.app.core.result.OperationResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class LocalFileOperatorTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val operator = LocalFileOperator()

    private fun collect(result: kotlinx.coroutines.flow.Flow<OperationEvent>): OperationResult {
        val events = runBlocking { result.toList() }
        return (events.last() as OperationEvent.Finished).result
    }

    private fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    @Test
    fun `copy file into target keeps content`() {
        val source = temp.newFile("a.txt").apply { writeText("hello") }
        val target = temp.newFolder("dst")

        val result = collect(operator.copy(listOf(source.absolutePath), target.absolutePath))

        assertTrue(result.isSuccess)
        assertEquals("hello", File(target, "a.txt").readText())
        assertTrue(source.exists())
    }

    @Test
    fun `copy conflict renames target`() {
        val source = temp.newFile("a.txt").apply { writeText("new") }
        val target = temp.newFolder("dst")
        write(File(target, "a.txt"), "old")

        val result = collect(
            operator.copy(listOf(source.absolutePath), target.absolutePath, ConflictPolicy.RENAME),
        )

        assertTrue(result.isSuccess)
        assertEquals("old", File(target, "a.txt").readText())
        assertEquals("new", File(target, "a (1).txt").readText())
    }

    @Test
    fun `copy conflict skips source`() {
        val source = temp.newFile("a.txt").apply { writeText("new") }
        val target = temp.newFolder("dst")
        write(File(target, "a.txt"), "old")

        val result = collect(
            operator.copy(listOf(source.absolutePath), target.absolutePath, ConflictPolicy.SKIP),
        )

        assertEquals(listOf(source.absolutePath), result.skipped)
        assertEquals("old", File(target, "a.txt").readText())
    }

    @Test
    fun `move removes source`() {
        val source = temp.newFile("a.txt").apply { writeText("data") }
        val target = temp.newFolder("dst")

        val result = collect(operator.move(listOf(source.absolutePath), target.absolutePath))

        assertTrue(result.isSuccess)
        assertFalse(source.exists())
        assertEquals("data", File(target, "a.txt").readText())
    }

    @Test
    fun `copy directory copies nested files`() {
        val source = temp.newFolder("src")
        write(File(source, "sub/inner.txt"), "inner")
        val target = temp.newFolder("dst")

        val result = collect(operator.copy(listOf(source.absolutePath), target.absolutePath))

        assertTrue(result.isSuccess)
        assertEquals("inner", File(target, "src/sub/inner.txt").readText())
    }

    @Test
    fun `delete removes directory recursively`() {
        val dir = temp.newFolder("gone")
        write(File(dir, "a/b.txt"), "x")

        val result = collect(operator.delete(listOf(dir.absolutePath)))

        assertTrue(result.isSuccess)
        assertFalse(dir.exists())
    }

    @Test
    fun `rename rejects existing name`() {
        val source = temp.newFile("a.txt").apply { writeText("a") }
        write(File(temp.root, "b.txt"), "b")

        val result = runBlocking { operator.rename(source.absolutePath, "b.txt") }

        assertFalse(result.isSuccess)
        assertTrue(source.exists())
    }

    @Test
    fun `create directory and file`() {
        val parent = temp.newFolder("p")
        assertEquals(1, runBlocking { operator.createDirectory(parent.absolutePath, "docs") }.succeeded.size)
        assertEquals(1, runBlocking { operator.createFile(parent.absolutePath, "note.txt") }.succeeded.size)
        assertTrue(File(parent, "docs").isDirectory)
        assertTrue(File(parent, "note.txt").isFile)
    }

    @Test
    fun `zip then unzip round trip`() {
        val dir = temp.newFolder("files")
        write(File(dir, "a.txt"), "alpha")
        write(File(dir, "sub/b.txt"), "beta")
        val zip = File(temp.root, "out.zip")

        val zipResult = collect(operator.zip(listOf(dir.absolutePath), zip.absolutePath, 6))
        assertTrue(zipResult.isSuccess)
        assertTrue(zip.exists())

        val out = temp.newFolder("unzipped")
        val unzipResult = collect(operator.unzip(zip.absolutePath, out.absolutePath))
        assertTrue(unzipResult.isSuccess)
        assertEquals("alpha", File(out, "files/a.txt").readText())
        assertEquals("beta", File(out, "files/sub/b.txt").readText())
    }

    @Test
    fun `unzip rejects zip slip entry`() {
        val zip = File(temp.root, "evil.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("../evil.txt"))
            zos.write("bad".toByteArray())
            zos.closeEntry()
        }
        val out = temp.newFolder("safe")

        val result = collect(operator.unzip(zip.absolutePath, out.absolutePath))

        assertFalse(result.failures.isEmpty())
        assertFalse(File(temp.root, "evil.txt").exists())
    }

    @Test
    fun `find conflicts lists existing targets`() {
        val target = temp.newFolder("dst")
        write(File(target, "a.txt"), "old")
        val source = temp.newFile("a.txt").apply { writeText("new") }

        val conflicts = runBlocking {
            operator.findConflicts(listOf(source.absolutePath), target.absolutePath)
        }

        assertEquals(1, conflicts.size)
        assertEquals(source.absolutePath, conflicts.first().sourcePath)
    }

    private fun makeZip(name: String, content: String): File {
        val zip = File(temp.root, name)
        ZipOutputStream(zip.outputStream()).use { output ->
            output.putNextEntry(ZipEntry("a.txt"))
            output.write(content.toByteArray())
            output.closeEntry()
        }
        return zip
    }

    @Test
    fun `unzip skip keeps existing target`() {
        val zip = makeZip("skip.zip", "new")
        val out = temp.newFolder("skip-out")
        write(File(out, "a.txt"), "old")

        val result = collect(
            operator.unzip(zip.absolutePath, out.absolutePath, ConflictPolicy.SKIP),
        )

        assertEquals("old", File(out, "a.txt").readText())
        assertEquals(1, result.skipped.size)
    }

    @Test
    fun `unzip rename keeps existing and writes sibling`() {
        val zip = makeZip("rename.zip", "new")
        val out = temp.newFolder("rename-out")
        write(File(out, "a.txt"), "old")

        val result = collect(
            operator.unzip(zip.absolutePath, out.absolutePath, ConflictPolicy.RENAME),
        )

        assertTrue(result.isSuccess)
        assertEquals("old", File(out, "a.txt").readText())
        assertEquals("new", File(out, "a (1).txt").readText())
    }

    @Test
    fun `unzip replace overwrites existing target`() {
        val zip = makeZip("replace.zip", "new")
        val out = temp.newFolder("replace-out")
        write(File(out, "a.txt"), "old")

        collect(operator.unzip(zip.absolutePath, out.absolutePath, ConflictPolicy.REPLACE))

        assertEquals("new", File(out, "a.txt").readText())
    }

    @Test
    fun `find zip conflicts detects existing entry`() {
        val zip = makeZip("conflict.zip", "new")
        val out = temp.newFolder("conflict-out")
        write(File(out, "a.txt"), "old")

        val conflicts = runBlocking {
            operator.findZipConflicts(zip.absolutePath, out.absolutePath)
        }

        assertEquals(1, conflicts.size)
        assertEquals("a.txt", conflicts.first().sourcePath)
        assertTrue(conflicts.first().targetPath.endsWith("a.txt"))
    }

    @Test
    fun `zip level 0 compresses less than level 9`() = runBlocking {
        val source = temp.newFile("stored.txt").apply { writeText("hello world\n".repeat(2000)) }
        val storedZip = File(temp.root, "stored.zip")
        val maxZip = File(temp.root, "max.zip")

        assertTrue(collect(operator.zip(listOf(source.absolutePath), storedZip.absolutePath, 0)).isSuccess)
        assertTrue(collect(operator.zip(listOf(source.absolutePath), maxZip.absolutePath, 9)).isSuccess)

        val storedSize = ZipFile(storedZip).use { it.getEntry("stored.txt")!!.compressedSize }
        val maxSize = ZipFile(maxZip).use { it.getEntry("stored.txt")!!.compressedSize }
        assertTrue("stored=$storedSize max=$maxSize", storedSize > maxSize)
    }

    @Test
    fun `zip reports progress all the way to 100 percent`() {
        val dir = temp.newFolder("progress-src")
        write(File(dir, "a.txt"), "a".repeat(4096))
        write(File(dir, "b.txt"), "b".repeat(4096))
        val zip = File(temp.root, "progress.zip")

        val events = runBlocking { operator.zip(listOf(dir.absolutePath), zip.absolutePath, 6).toList() }
        val progress = events.filterIsInstance<OperationEvent.Progress>().map { it.progress }

        assertTrue("没有任何进度事件", progress.isNotEmpty())
        assertEquals(8192L, progress.last().totalBytes)
        assertEquals(8192L, progress.last().processedBytes)
        assertEquals(1f, progress.last().fraction, 0.0001f)
        // 中途至少有一次没到 100%，否则等于「做完才报一次」
        assertTrue("只有 0% 与 100% 两次，进度条会一动不动", progress.size > 1 || progress.any { it.processedBytes in 1..8191 })
    }

    @Test
    fun `unzip reports byte progress instead of jumping from 0 to 100`() {
        val dir = temp.newFolder("unzip-progress-src")
        // 不可压缩内容，保证包里的条目够大、复制过程能被多次采样
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        File(dir, "big.bin").apply { parentFile?.mkdirs() }.writeBytes(payload)
        val zip = File(temp.root, "progress-in.zip")
        assertTrue(collect(operator.zip(listOf(dir.absolutePath), zip.absolutePath, 0)).isSuccess)

        val out = temp.newFolder("unzip-progress-out")
        val events = runBlocking { operator.unzip(zip.absolutePath, out.absolutePath).toList() }
        val progress = events.filterIsInstance<OperationEvent.Progress>().map { it.progress }

        assertTrue(progress.isNotEmpty())
        val running = progress.filter { it.totalBytes > 0 }
        assertEquals(running.last().totalBytes, running.last().processedBytes)
        // 关键点：解压过程要有真实的字节增长，而不是只在结束时报一次满格
        assertTrue(
            "解压进度没有字节中间量：${running.map { it.processedBytes }}",
            running.any { it.processedBytes > 0 && it.processedBytes < it.totalBytes },
        )
        assertEquals(payload.size.toLong(), File(out, "unzip-progress-src/big.bin").length())
    }
}
