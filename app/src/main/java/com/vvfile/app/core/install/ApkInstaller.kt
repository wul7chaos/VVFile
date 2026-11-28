package com.vvfile.app.core.install

import com.vvfile.app.core.shell.CommandRunner
import com.vvfile.app.core.shell.ShellExecutor
import com.vvfile.app.core.shell.ShellResult
import com.vvfile.app.data.model.ApkNames
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 一次安装的结果；[message] 直接可展示。 */
data class InstallResult(
    val success: Boolean,
    val message: String,
    /** 原始输出，排查失败原因时有用。 */
    val raw: String = "",
)

/** 安装的三个阶段；[label] 直接给进度条用。 */
enum class InstallPhase(val label: String) {
    /** 共享存储里的包先复制到 `/data/local/tmp`（大包最慢的一段）。 */
    STAGING("正在准备安装包"),

    /** `pm install` 本身，系统不吐进度，只能转圈。 */
    INSTALLING("正在安装"),

    /** 删掉临时副本。 */
    CLEANING("正在收尾"),
}

/**
 * 安装进度。
 *
 * [fraction] 为 null 表示这一段没法量（`pm install` 全程不输出任何中间状态），
 * 交给 UI 显示不确定进度的转圈条；复制阶段按已复制的字节数算真进度。
 */
data class InstallProgress(
    val phase: InstallPhase,
    val copiedBytes: Long = 0L,
    val totalBytes: Long = 0L,
) {
    val fraction: Float?
        get() = if (totalBytes > 0L && phase == InstallPhase.STAGING) {
            (copiedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

/**
 * APK 安装：有 root 时走 `pm install`，绕开系统安装器（免点确认、能装系统目录里的包）；
 * 没 root 时由调用方交给系统安装器。
 *
 * 只处理单 APK；拆分包（`.apks` / `.xapk`）需要 `pm install-create/write/commit`，
 * 这里不做。
 *
 * **共享存储里的包要先搬到 `/data/local/tmp`**：`/storage/emulated/0` 是 FUSE 挂载，
 * 文件标签是 `u:object_r:fuse:s0`，而 system_server 跑在 `u:r:system_server:s0`，
 * 读不了这份文件——`pm install` 会直接报
 * `System server has no access to read file context ... Consider using a file under /data/local/tmp/`。
 * 所以安装前用 root 复制一份过去，装完删掉。
 */
object ApkInstaller {

    const val INSTALL_TIMEOUT_MS: Long = 300_000L

    /** 复制大包可能慢一些，给足时间。 */
    private const val STAGE_TIMEOUT_MS: Long = 180_000L
    private const val CLEANUP_TIMEOUT_MS: Long = 60_000L

    private const val PM_FALLBACK = "/system/bin/pm"
    private const val STAGE_DIR = "/data/local/tmp"
    private const val STAGE_PREFIX = "vvfile-install-"

    private const val STAGE_FAILED = "安装包没法复制到 /data/local/tmp（root 未授权、空间不足或只读）"

    /**
     * 是否安装包；大小写不敏感。
     *
     * 除了 `.apk`，也认下载器加的序号尾巴（`xxx.apk.1`、`xxx.apk.2`）——内容就是正常 APK，
     * 规则见 [ApkNames]。
     */
    fun isApkFile(path: String): Boolean = ApkNames.isApkPath(path)

    /**
     * 路径是否落在 FUSE 共享存储上（系统服务读不了这些位置）。
     *
     * `/data/...`、`/system/...` 这类系统服务本来就能读，不必复制。
     */
    fun needsStaging(path: String): Boolean =
        path.startsWith("/storage/") || path.startsWith("/sdcard/") || path.startsWith("/mnt/")

    /**
     * 拼安装命令。
     *
     * `-r` 覆盖安装并保留数据；不带 `-d`（降级）和 `-g`（授予全部运行时权限），
     * 那是用户明确要的才该加的开关。路径一律单引号转义。
     */
    fun buildCommand(path: String, pmBinary: String = "pm"): String =
        "$pmBinary install -r ${ShellExecutor.shellQuote(path)}"

    /** 把 `pm install` 的输出翻译成结果；`Success` 之外的都算失败并带上原因。 */
    fun parse(result: ShellResult): InstallResult {
        val text = result.combinedOutput.trim()
        val success = result.isSuccess && text.lineSequence().any { it.trim() == SUCCESS }
        if (success) {
            return InstallResult(success = true, message = "安装成功", raw = text)
        }
        return InstallResult(
            success = false,
            message = failureMessage(text, result.exitCode),
            raw = text,
        )
    }

    /**
     * root 通道安装。
     *
     * [onProgress] 会在准备 / 安装 / 收尾三个阶段各报一次状态，复制阶段按字节持续上报。
     * 回调可能来自 IO 线程，实现方自行决定要不要切线程（Compose 的状态写入是安全的）。
     */
    suspend fun installWithRoot(
        path: String,
        runner: CommandRunner = ShellExecutor(),
        timeoutMs: Long = INSTALL_TIMEOUT_MS,
        onProgress: (InstallProgress) -> Unit = {},
    ): InstallResult {
        var staged: String? = null
        try {
            var target = path
            if (needsStaging(path)) {
                staged = stage(path, runner, onProgress)
                    ?: return InstallResult(success = false, message = STAGE_FAILED)
                target = staged
            }

            var result = install(target, runner, timeoutMs, onProgress)
            // 少数 ROM 上 /data 里的包也会被拒；那种情况同样搬一次再来
            if (staged == null && unreadablePackage(result)) {
                staged = stage(path, runner, onProgress)
                    ?: return InstallResult(success = false, message = STAGE_FAILED)
                result = install(staged, runner, timeoutMs, onProgress)
            }
            return parse(result)
        } finally {
            if (staged != null) {
                onProgress(InstallProgress(InstallPhase.CLEANING))
                cleanup(staged, runner)
            }
        }
    }

    /** `pm install`；root 会话的 PATH 里未必有 pm，缺了就换绝对路径再来一次。 */
    private suspend fun install(
        target: String,
        runner: CommandRunner,
        timeoutMs: Long,
        onProgress: (InstallProgress) -> Unit,
    ): ShellResult {
        // 系统安装器全程不吐中间状态，只能给不确定进度
        onProgress(InstallProgress(InstallPhase.INSTALLING))
        var result = runner.exec(buildCommand(target), asRoot = true, timeoutMs = timeoutMs)
        if (pmMissing(result)) {
            result = runner.exec(
                buildCommand(target, pmBinary = PM_FALLBACK),
                asRoot = true,
                timeoutMs = timeoutMs,
            )
        }
        return result
    }

    /**
     * 复制到 `/data/local/tmp` 并放开读权限，装完由调用方删掉。
     *
     * 优先「自己读、自己写」而不是 `cp`：`cp` 不吐任何进度，几十上百兆的包会让界面
     * 长时间停在 0%。这里把字节流写进 `su -c "cat > 目标"` 的 stdin，
     * 每写一块就报一次进度，用户能看到它在动。文件读不了（权限/特殊位置）才退回 `cp`。
     */
    private suspend fun stage(
        path: String,
        runner: CommandRunner,
        onProgress: (InstallProgress) -> Unit,
    ): String? {
        val target = "$STAGE_DIR/$STAGE_PREFIX${System.currentTimeMillis()}.apk"
        val source = File(path)
        val total = runCatching { source.length() }.getOrDefault(0L)
        val streamed = total > 0L && runCatching { source.canRead() }.getOrDefault(false) &&
            streamCopy(source, target, total, onProgress)
        if (streamed) return target

        onProgress(InstallProgress(InstallPhase.STAGING))
        val command = "cp ${ShellExecutor.shellQuote(path)} ${ShellExecutor.shellQuote(target)}" +
            " && chmod 644 ${ShellExecutor.shellQuote(target)}"
        val result = runner.exec(command, asRoot = true, timeoutMs = STAGE_TIMEOUT_MS)
        return if (result.isSuccess) target else null
    }

    /**
     * 把 [source] 的字节写进 `su -c "cat > 目标"` 的 stdin。
     *
     * 返回 false 表示没走通（su 起不来、写失败、退出码非 0），由调用方退回 `cp`。
     */
    private suspend fun streamCopy(
        source: File,
        target: String,
        total: Long,
        onProgress: (InstallProgress) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val command = "cat > ${ShellExecutor.shellQuote(target)}" +
            " && chmod 644 ${ShellExecutor.shellQuote(target)}"
        val argv = arrayOf(ShellExecutor.suBinary(), "-c", ShellExecutor.rootCommandLine(command))
        val process = runCatching { ProcessBuilder(*argv).start() }.getOrNull() ?: return@withContext false

        onProgress(InstallProgress(InstallPhase.STAGING, 0L, total))
        var copied = 0L
        var lastBytes = 0L
        var lastAt = System.currentTimeMillis()
        val ok = runCatching {
            process.outputStream.use { sink ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        sink.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        // 按「距上次 120ms」或「又走了 1%」上报：足够顺滑，也不至于把重组刷爆
                        val enoughTime = now - lastAt >= PROGRESS_INTERVAL_MS
                        val enoughData = copied - lastBytes >= total / 100
                        if (enoughTime || enoughData || copied >= total) {
                            lastAt = now
                            lastBytes = copied
                            onProgress(InstallProgress(InstallPhase.STAGING, copied, total))
                        }
                    }
                }
            }
            process.waitFor(STAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

        if (!ok) {
            runCatching { process.destroyForcibly() }
        }
        onProgress(InstallProgress(InstallPhase.STAGING, copied, total))
        ok
    }

    private suspend fun cleanup(staged: String, runner: CommandRunner) {
        runCatching {
            runner.exec(
                "rm -f ${ShellExecutor.shellQuote(staged)}",
                asRoot = true,
                timeoutMs = CLEANUP_TIMEOUT_MS,
            )
        }
    }

    /** system_server 打不开安装包时的报错特征。 */
    fun unreadablePackage(result: ShellResult): Boolean {
        val text = result.combinedOutput.lowercase()
        return text.contains("no access to read file") ||
            text.contains("can't open file") ||
            text.contains("cannot open file") ||
            text.contains("unable to open file")
    }

    private fun pmMissing(result: ShellResult): Boolean {
        if (!result.started) return true
        val text = result.combinedOutput.lowercase()
        return result.exitCode == 127 ||
            text.contains("pm: not found") ||
            text.contains("pm: inaccessible")
    }

    private fun failureMessage(text: String, exitCode: Int): String {
        val failure = Regex("Failure \\[([^]]+)]\\s*(?::\\s*(.*))?").find(text)
        if (failure != null) {
            val code = failure.groupValues[1].trim()
            val detail = failure.groupValues[2].trim()
            return if (detail.isBlank()) code else "$code：$detail"
        }
        return when {
            text.isBlank() -> "安装失败（exit $exitCode）"
            else -> text.lineSequence().last { it.isNotBlank() }.trim()
        }
    }

    private const val SUCCESS = "Success"

    /** 流式写入的块大小；8 KB 一个来回，进度足够细也不会拖慢复制。 */
    private const val COPY_BUFFER_BYTES = 8 * 1024

    /** 两次进度上报的最小间隔，避免大包时把 Compose 重组刷爆。 */
    private const val PROGRESS_INTERVAL_MS = 120L
}
