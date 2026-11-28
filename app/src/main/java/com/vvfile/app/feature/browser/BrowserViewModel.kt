package com.vvfile.app.feature.browser

import android.os.Environment
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vvfile.app.R
import com.vvfile.app.ServiceLocator
import com.vvfile.app.core.archive.ArchivePasswordRequiredException
import com.vvfile.app.core.archive.ArchivePasswordWrongException
import com.vvfile.app.feature.archive.ArchiveEncryption
import com.vvfile.app.feature.archive.ArchiveEntryInfo
import com.vvfile.app.feature.archive.ArchiveFormats
import com.vvfile.app.feature.archive.ArchiveIndex
import com.vvfile.app.feature.archive.ArchivePasswords
import com.vvfile.app.core.path.PathUtils
import com.vvfile.app.core.result.ConflictPolicy
import com.vvfile.app.core.result.OperationEvent
import com.vvfile.app.core.result.OperationPhase
import com.vvfile.app.core.result.OperationProgress
import com.vvfile.app.core.result.OperationResult
import com.vvfile.app.core.shell.RootAccess
import com.vvfile.app.core.shell.RootManager
import com.vvfile.app.core.shell.RootPolicy
import com.vvfile.app.data.file.RootPaths
import com.vvfile.app.data.model.FileEntry
import com.vvfile.app.data.model.SortField
import com.vvfile.app.data.model.SortSpec
import com.vvfile.app.data.prefs.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

class BrowserViewModel : ViewModel() {

    private val repository = ServiceLocator.fileRepository
    private val operator = ServiceLocator.fileOperator
    private val _state = MutableStateFlow(BrowserUiState())
    val state: StateFlow<BrowserUiState> = _state.asStateFlow()

    /**
     * 每个窗格每个目录的上次落点。
     *
     * 放 ViewModel 而不是 remember：转屏、进编辑器再返回时 Activity 会重建/离场，
     * 滚动位置该留着；这里不是 Compose 状态，写进去不会引起重组。
     */
    val scroll = ScrollMemory()

    private val loadJobs = mutableMapOf<PaneId, Job>()
    private val archiveJobs = mutableMapOf<PaneId, Job>()
    /** 解包内条目时暂存的「解出来交给谁」与缓存目录：密码框关掉后还要接着解。 */
    private var pendingArchiveOpen: ((String) -> Unit)? = null
    private var pendingArchiveCacheDir: String? = null
    private var operationJob: Job? = null
    private var pendingTransfer: PendingTransfer? = null
    private var pendingUnzip: PendingUnzip? = null
    private var pendingRootNavigation: Pair<PaneId, String>? = null
    private val defaultPath: String = runCatching {
        Environment.getExternalStorageDirectory().absolutePath
    }.getOrDefault("/storage/emulated/0")

    init {
        _state.update { it.copy(rootAvailable = RootManager.isAvailable()) }
        viewModelScope.launch {
            val prefs = ServiceLocator.prefs
            val settings = runCatching { prefs.settings.first() }.getOrNull()
            val remembered = if (settings?.restoreLastPath != false) {
                runCatching { prefs.lastPath() }.getOrNull()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val initial = settings?.startPath?.takeIf { it.isNotBlank() }
                ?: remembered
                ?: defaultPath
            // 冷启动时读 prefs 是异步的；这期间外部「定位」可能已经导航过了，
            // 那种情况下不能用「上次路径」把人家覆盖回去
            if (paneState(PaneId.LEFT).path.isEmpty()) navigate(PaneId.LEFT, initial)
            if (paneState(PaneId.RIGHT).path.isEmpty()) navigate(PaneId.RIGHT, initial)
            runCatching { repository.storageStats(initial) }
                .onSuccess { stats -> _state.update { it.copy(storage = stats) } }
        }
    }

    fun setActive(pane: PaneId) {
        // 单窗格模式下右窗格不可用，活动窗格始终为左窗格
        val target = pane
        if (_state.value.active == target) return
        _state.update { current ->
            // 离开带选择的窗格时结束其选择态，避免留下看不见的选中项
            val cleared = when (current.active) {
                PaneId.LEFT -> current.copy(left = current.left.copy(selected = emptySet()))
                PaneId.RIGHT -> current.copy(right = current.right.copy(selected = emptySet()))
            }
            cleared.copy(active = target)
        }
    }

    fun navigate(pane: PaneId, path: String) {
        val current = paneState(pane)
        if (path == current.path) return
        if (RootPaths.isRootOnly(path)) {
            when {
                RootAccess.policy == RootPolicy.DISABLED ->
                    return postMessage(UiMessage.Simple(R.string.ui_root_disabled))
                RootAccess.needsConfirmation() -> {
                    pendingRootNavigation = pane to path
                    _state.update { it.copy(rootPrompt = true) }
                    return
                }
            }
        }
        val history = current.history.take(current.historyIndex + 1) + path
        if (path.isNotBlank()) {
            viewModelScope.launch { ServiceLocator.prefs.setLastPath(path) }
        }
        load(pane, path, history, history.lastIndex)
    }

    fun confirmRootNavigation() {
        RootAccess.confirm()
        val pending = pendingRootNavigation ?: return
        pendingRootNavigation = null
        _state.update { it.copy(rootPrompt = false) }
        navigate(pending.first, pending.second)
    }

    fun dismissRootNavigation() {
        pendingRootNavigation = null
        _state.update { it.copy(rootPrompt = false) }
    }

    fun navigateUp(pane: PaneId) {
        val parent = File(paneState(pane).path).parent ?: return
        navigate(pane, parent)
    }

    fun goBack(pane: PaneId) {
        val current = paneState(pane)
        if (!current.canGoBack) return
        val index = current.historyIndex - 1
        load(pane, current.history[index], current.history, index)
    }

    fun goForward(pane: PaneId) {
        val current = paneState(pane)
        if (!current.canGoForward) return
        val index = current.historyIndex + 1
        load(pane, current.history[index], current.history, index)
    }

    fun refresh(pane: PaneId) {
        val current = paneState(pane)
        if (current.path.isEmpty()) return
        load(
            pane = pane,
            path = current.path,
            history = current.history,
            historyIndex = current.historyIndex,
            keepEntries = true,
            refreshing = true,
        )
    }

    fun refreshAll() {
        refresh(PaneId.LEFT)
        refresh(PaneId.RIGHT)
    }

    fun toggleHidden() {
        _state.update { it.copy(showHidden = !it.showHidden) }
        refreshAll()
    }

    /** 设置当前窗格的关键字/扩展名过滤；过滤变化时清空选择，避免操作到不可见条目。 */
    fun setFilter(pane: PaneId, query: String, extensions: String) {
        val target = pane
        updatePane(target) {
            it.copy(
                filterQuery = query.trim(),
                filterExtensions = extensions.trim(),
                selected = emptySet(),
            )
        }
    }

    fun setSort(field: SortField) {
        val current = _state.value
        val next = if (current.sort.field == field) {
            current.sort.copy(ascending = !current.sort.ascending)
        } else {
            SortSpec(field = field, ascending = true)
        }
        _state.update { s ->
            s.copy(
                sort = next,
                left = s.left.copy(entries = s.left.entries.sortedWith(next.comparator())),
                right = s.right.copy(entries = s.right.entries.sortedWith(next.comparator())),
            )
        }
    }

    /**
     * 把**未选中**窗格的路径同步成选中窗格的路径（底部「同步」）。
     *
     * 原来是「交换」：两边路径对调。实际用起来多是「我想在同一个目录里双窗格对照」，
     * 交换完还得再点回来，所以改成单向同步。
     */
    fun syncOtherPane() {
        val s = _state.value
        val source = if (s.active == PaneId.LEFT) s.left else s.right
        val target = if (s.active == PaneId.LEFT) PaneId.RIGHT else PaneId.LEFT
        if (source.path.isEmpty()) return
        if (paneState(target).path == source.path) return
        navigate(target, source.path)
        // 同步只该改对侧的路径，活动窗格必须留在原地：
        // 底栏按钮挨着窗格，误触到对侧窗格会把活动窗格抢走，这里兜一次
        if (_state.value.active != s.active) {
            _state.update { it.copy(active = s.active) }
        }
    }

    /** 应用设置页的默认值（启动与设置变化时调用）。 */
    fun applySettings(settings: Settings) {
        _state.update { s ->
            val sort = settings.sort
            s.copy(
                showHidden = settings.showHidden,
                dualPane = true,
                sort = sort,
                left = s.left.copy(entries = s.left.entries.sortedWith(sort.comparator())),
                right = s.right.copy(
                    entries = s.right.entries.sortedWith(sort.comparator()),
                    selected = s.right.selected,
                ),
                active = s.active,
            )
        }
        refreshAll()
        settings.startPath?.takeIf { it.isNotBlank() }?.let { path ->
            navigate(PaneId.LEFT, path)
            navigate(PaneId.RIGHT, path)
        }
    }

    /** 长按/选择态点击：切换单条选中状态，并把该窗格设为活动窗格。 */
    fun toggleSelect(pane: PaneId, path: String) {
        _state.update { s ->
            val target = pane
            val current = if (target == PaneId.LEFT) s.left else s.right
            val selected = if (path in current.selected) current.selected - path else current.selected + path
            s.withOnlySelection(target, selected)
        }
    }

    fun clearSelection(pane: PaneId) {
        updatePane(pane) { it.copy(selected = emptySet()) }
    }

    /**
     * 全选：只选**过滤后看得见**的条目。
     *
     * 以前用的是 `entries`（整个目录），过滤出几个文件后点全选会把被过滤掉的也一起选上，
     * 列表里看不见、却被算进「已选 N 项」，后面的复制/删除跟着误伤。反选早就按
     * [PaneState.visibleEntries] 算了，这里对齐。
     */
    fun selectAll(pane: PaneId) {
        _state.update { s ->
            val target = pane
            val current = if (target == PaneId.LEFT) s.left else s.right
            s.withOnlySelection(target, current.selectAllTargets)
        }
    }

    fun invertSelection(pane: PaneId) {
        _state.update { s ->
            val target = pane
            val current = if (target == PaneId.LEFT) s.left else s.right
            val visible = current.visibleEntries.map { it.path }.toSet()
            s.withOnlySelection(target, visible - current.selected)
        }
    }

    /** 选择态始终只属于一个窗格：写入目标窗格时清空对侧选择。 */
    private fun BrowserUiState.withOnlySelection(pane: PaneId, selected: Set<String>): BrowserUiState =
        if (pane == PaneId.LEFT) {
            copy(
                left = left.copy(selected = selected),
                right = right.copy(selected = emptySet()),
                active = PaneId.LEFT,
            )
        } else {
            copy(
                right = right.copy(selected = selected),
                left = left.copy(selected = emptySet()),
                active = PaneId.RIGHT,
            )
        }

    // -------------------------------------------------------------- 文件操作 --

    fun copySelectionToOtherPane() = startTransfer(OperationKind.COPY)

    fun moveSelectionToOtherPane() = startTransfer(OperationKind.MOVE)

    fun deleteSelection() {
        if (isBusy()) return notifyBusy()
        val paths = selectedPaths(activePaneState())
        if (paths.isEmpty()) return postMessage(UiMessage.Simple(R.string.ui_ops_nothing_selected))
        startFlow(OperationKind.DELETE) { operator.delete(paths) }
    }

    /**
     * 批量重命名。[renames] 是 (原绝对路径, 新名称)，新名称已由 [BatchRename] 校验过。
     *
     * 批内互换（a→b、b→a）直接改会互相覆盖，所以检测到目标名与批内某个源名相撞时，
     * 先把这批整体挪到临时名，再落到最终名。
     */
    fun batchRename(renames: List<Pair<String, String>>) {
        if (isBusy()) return notifyBusy()
        if (renames.isEmpty()) return
        viewModelScope.launch {
            var succeeded = 0
            var failed = 0
            var reason: String? = null
            val sources = renames.mapTo(HashSet()) { it.first }
            val needsStaging = renames.any { (path, name) ->
                val target = PathUtils.join(parentDir(path), name)
                target != path && target in sources
            }

            suspend fun apply(path: String, name: String) {
                val result = runCatching { operator.rename(path, name) }.getOrNull()
                if (result?.isSuccess == true) {
                    succeeded++
                } else {
                    failed++
                    reason = reason ?: result?.failures?.firstOrNull()?.reason ?: "重命名失败"
                }
            }

            try {
                if (needsStaging) {
                    val staged = ArrayList<Pair<String, String>>()
                    renames.forEachIndexed { index, item ->
                        val (path, name) = item
                        val tempName = "$STAGING_PREFIX$index.tmp"
                        val result = runCatching { operator.rename(path, tempName) }.getOrNull()
                        if (result?.isSuccess == true) {
                            staged += PathUtils.join(parentDir(path), tempName) to name
                        } else {
                            failed++
                            reason = reason ?: result?.failures?.firstOrNull()?.reason ?: "重命名失败"
                        }
                    }
                    staged.forEach { (tempPath, name) -> apply(tempPath, name) }
                } else {
                    renames.forEach { (path, name) -> apply(path, name) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failed++
                reason = reason ?: error.message
            }
            postMessage(UiMessage.Result(succeeded, failed, 0, false, reason))
            afterOperation()
        }
    }

    private fun parentDir(path: String): String {
        val index = path.lastIndexOf('/')
        return if (index <= 0) "/" else path.substring(0, index)
    }

    fun renameSelection(newName: String) {
        if (isBusy()) return notifyBusy()
        val entry = selectedEntries(activePaneState()).singleOrNull()
            ?: return postMessage(UiMessage.Simple(R.string.ui_ops_rename_requires_single))
        val name = validateName(newName) ?: return
        if (name == entry.name) return
        viewModelScope.launch {
            try {
                val result = operator.rename(entry.path, name)
                if (result.isSuccess) {
                    postMessage(UiMessage.Simple(R.string.ui_ops_rename_done))
                } else {
                    postResult(result)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                postMessage(UiMessage.Result(0, 1, 0, false, error.message))
            }
            afterOperation()
        }
    }

    fun createFolder(name: String) = createEntry(name, directory = true)

    fun createFile(name: String) = createEntry(name, directory = false)

    fun zipSelection(zipName: String, level: Int = 6) {
        if (isBusy()) return notifyBusy()
        val pane = activePaneState()
        val sources = selectedPaths(pane)
        if (sources.isEmpty()) return postMessage(UiMessage.Simple(R.string.ui_ops_nothing_selected))
        if (pane.path.isEmpty()) return postMessage(UiMessage.Simple(R.string.ui_ops_target_invalid))
        val name = validateName(zipName) ?: return
        val fileName = if (name.endsWith(".zip", ignoreCase = true)) name else "$name.zip"
        val targetZip = PathUtils.join(pane.path, fileName)
        if (File(targetZip).exists()) {
            return postMessage(UiMessage.Simple(R.string.ui_ops_zip_exists))
        }
        startFlow(OperationKind.ZIP) { operator.zip(sources, targetZip, level) }
    }

    /**
     * 解压当前选中的压缩包。
     *
     * [targetDir] 是目标目录（默认当前窗格）；[entries] 非空时只解这几条（包内相对路径），
     * 对齐 MT 的「解压选中条目」。两者都会一路带到 operator，密码回来之后同样沿用。
     */
    fun unzipSelection(targetDir: String? = null, entries: List<String>? = null) {
        if (isBusy()) return notifyBusy()
        val pane = activePaneState()
        // 两种入口：在文件列表里选中一个压缩包，或者这个窗格本来就展开着那个压缩包
        // （勾选条目解压时属于后者，pane.selected 是空的）
        val archivePath = selectedEntries(pane).singleOrNull()
            ?.takeIf { !it.isDirectory && ArchiveFormats.canExtract(File(it.path)) }
            ?.path
            ?: pane.archive?.path?.takeIf { ArchiveFormats.canExtract(File(it)) }
            ?: return postMessage(UiMessage.Simple(R.string.ui_ops_unzip_requires_zip))
        val wanted = entries?.takeIf { it.isNotEmpty() }
        // 窗格里展开压缩包时它自己不是目录条目，落点得用压缩包所在的目录
        val target = targetDir?.trim()?.takeIf { it.isNotEmpty() }
            ?: pane.archive?.path?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
            ?: pane.path
        if (target.isEmpty()) return postMessage(UiMessage.Simple(R.string.ui_ops_target_invalid))
        viewModelScope.launch {
            // 加密包先要密码：ZIP 看中央目录标志位，7z 连数据也要真读一下才知道
            val encrypted = withContext(Dispatchers.IO) {
                runCatching { ArchiveEncryption.needsPassword(archivePath) }.getOrDefault(false)
            }
            val cached = ArchivePasswords.get(archivePath)
            if (encrypted && cached == null) {
                _state.update {
                    it.copy(zipPasswordPrompt = ZipPasswordPrompt(archivePath, target, wanted))
                }
                return@launch
            }
            proceedUnzip(archivePath, target, cached, wanted)
        }
    }

    /** 密码框确认：先验一条，密码错就留在框上重来。 */
    fun submitZipPassword(password: String) {
        val prompt = _state.value.zipPasswordPrompt ?: return
        _state.update { it.copy(zipPasswordPrompt = null) }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ArchiveEncryption.verify(prompt.zipPath, password) }.getOrDefault(false)
            }
            if (!ok) {
                _state.update {
                    it.copy(zipPasswordPrompt = prompt.copy(wrong = true))
                }
                return@launch
            }
            ArchivePasswords.remember(prompt.zipPath, password)
            proceedUnzip(prompt.zipPath, prompt.targetDir, password, prompt.entries)
        }
    }

    fun dismissZipPassword() {
        _state.update { it.copy(zipPasswordPrompt = null) }
    }

    // ------------------------------------------------------------ 压缩包内嵌浏览 --

    /**
     * 在 [pane] 里打开压缩包。
     *
     * 不再整页盖住浏览器：这个窗格的列表直接换成包内条目，另一个窗格该干嘛干嘛。
     * 密码先取内存缓存（同一个包本次运行只问一次），读不出来再弹框。
     */
    fun openArchive(pane: PaneId, path: String) {
        archiveJobs[pane]?.cancel()
        updatePane(pane) {
            it.copy(
                archive = ArchiveView(path = path, name = File(path).name),
                selected = emptySet(),
            )
        }
        setActive(pane)
        loadArchive(pane, path, ArchivePasswords.get(path))
    }

    /** 退出压缩包浏览，回到包外那个目录的列表。 */
    fun closeArchive(pane: PaneId) {
        archiveJobs[pane]?.cancel()
        clearArchiveExtracting(pane)
        updatePane(pane) { it.copy(archive = null) }
    }

    /**
     * 勾选 / 取消勾选一条包内条目。
     *
     * 点目录条目不进下一层、而是勾上：勾选态下用户是在挑「要解出来的东西」，
     * 这时候跳目录只会让人丢选择。退出勾选态（[clearMarked]）之后再点才是进目录。
     */
    fun archiveSelect(pane: PaneId, entry: ArchiveEntryInfo) {
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            val marked = if (entry.name in view.marked) {
                view.marked - entry.name
            } else {
                view.marked + entry.name
            }
            current.copy(archive = view.copy(marked = marked))
        }
    }

    fun clearMarked(pane: PaneId) {
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            current.copy(archive = view.copy(marked = emptySet()))
        }
    }

    /** 勾选态下点条目：只切换勾选，不跳目录也不解开。 */
    fun archiveEntryClick(pane: PaneId, entry: ArchiveEntryInfo, onOpen: () -> Unit) {
        val view = paneState(pane).archive ?: return
        if (view.marked.isNotEmpty()) {
            archiveSelect(pane, entry)
            return
        }
        onOpen()
    }

    /** 重新读一遍包内条目（列表顶部刷新用）。 */
    fun reloadArchive(pane: PaneId) {
        val view = paneState(pane).archive ?: return
        loadArchive(pane, view.path, ArchivePasswords.get(view.path))
    }

    /** 进包里的一层目录。 */
    fun archiveEnter(pane: PaneId, dir: String) {
        val name = dir.trimEnd('/')
        if (name.isEmpty()) return
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            current.copy(archive = view.copy(currentDir = name))
        }
    }

    /**
     * 退一层；已经在包根返回 false，调用方据此决定是否退出压缩包
     * （底部「后退」「上级」和系统返回键都走这一条）。
     */
    fun archiveUp(pane: PaneId): Boolean {
        val view = paneState(pane).archive ?: return false
        if (view.currentDir.isEmpty()) return false
        updatePane(pane) {
            it.copy(archive = view.copy(currentDir = ArchiveIndex.parentOf(view.currentDir)))
        }
        return true
    }

    /**
     * 点包内条目：目录进下一层；文件解到 [cacheDir] 后把真实路径交给 [onReady]。
     *
     * 加密条目又没缓存密码时先问密码；解出来一条也就验过密码，本次运行内不再追问。
     */
    fun archiveTap(
        pane: PaneId,
        entry: ArchiveEntryInfo,
        cacheDir: String,
        onReady: (String) -> Unit,
    ) {
        if (entry.isDirectory) {
            archiveEnter(pane, entry.name)
            return
        }
        val view = paneState(pane).archive ?: return
        if (view.extracting != null) return
        val cached = ArchivePasswords.get(view.path)
        if (cached != null || !entry.encrypted) {
            pendingArchiveOpen = onReady
            pendingArchiveCacheDir = cacheDir
            extractArchiveEntry(pane, view.path, entry.name, cached, cacheDir)
        } else {
            pendingArchiveOpen = onReady
            pendingArchiveCacheDir = cacheDir
            _state.update {
                it.copy(
                    archivePrompt = ArchivePromptState(
                        pane = pane,
                        archivePath = view.path,
                        fileName = view.name,
                        entryName = entry.name,
                    ),
                )
            }
        }
    }

    /** 密码框确认：读列表的回去重读，解条目的接着解。 */
    fun submitArchivePassword(input: String) {
        val prompt = _state.value.archivePrompt ?: return
        _state.update { it.copy(archivePrompt = null) }
        val pane = prompt.pane
        val view = paneState(pane).archive ?: return
        if (view.path != prompt.archivePath) return
        val entryName = prompt.entryName
        if (entryName == null) {
            loadArchive(pane, prompt.archivePath, input)
            return
        }
        val cacheDir = pendingArchiveCacheDir ?: return
        extractArchiveEntry(pane, prompt.archivePath, entryName, input, cacheDir)
    }

    /** 取消密码输入：包已经打开的话留在原地，只是这一条不解了。 */
    fun dismissArchivePassword() {
        _state.update { it.copy(archivePrompt = null) }
        pendingArchiveOpen = null
        pendingArchiveCacheDir = null
    }

    private fun loadArchive(pane: PaneId, path: String, password: String?) {
        archiveJobs[pane]?.cancel()
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            current.copy(archive = view.copy(loading = true, error = null))
        }
        archiveJobs[pane] = viewModelScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { ArchiveIndex.read(path, password) }
                if (password != null) ArchivePasswords.remember(path, password)
                updatePane(pane) { current ->
                    val view = current.archive ?: return@updatePane current
                    if (view.path != path) {
                        current
                    } else {
                        current.copy(
                            archive = view.copy(
                                entries = entries,
                                loading = false,
                                error = null,
                                unlocked = view.unlocked || password != null,
                            ),
                        )
                    }
                }
            } catch (needed: ArchivePasswordRequiredException) {
                stopArchiveLoading(pane)
                _state.update {
                    it.copy(archivePrompt = ArchivePromptState(pane, path, File(path).name))
                }
            } catch (wrong: ArchivePasswordWrongException) {
                ArchivePasswords.forget(path)
                stopArchiveLoading(pane)
                _state.update {
                    it.copy(
                        archivePrompt = ArchivePromptState(
                            pane = pane,
                            archivePath = path,
                            fileName = File(path).name,
                            error = wrong.message ?: "密码不正确",
                        ),
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                updatePane(pane) { current ->
                    val view = current.archive ?: return@updatePane current
                    current.copy(
                        archive = view.copy(loading = false, error = error.toUserMessage(path)),
                    )
                }
            }
        }
    }

    /** 解一条包内文件；[onReady] 由 [archiveTap] 暂存，成功后调用。 */
    private fun extractArchiveEntry(
        pane: PaneId,
        archivePath: String,
        entryName: String,
        password: String?,
        cacheDir: String,
    ) {
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            current.copy(archive = view.copy(extracting = entryName))
        }
        viewModelScope.launch {
            try {
                val target = withContext(Dispatchers.IO) {
                    ArchiveIndex.extractTo(archivePath, entryName, File(cacheDir), password)
                }
                clearArchiveExtracting(pane)
                if (target == null) {
                    pendingArchiveOpen = null
                    pendingArchiveCacheDir = null
                    postMessage(UiMessage.Simple(R.string.ui_archive_entry_failed))
                    return@launch
                }
                if (password != null) {
                    ArchivePasswords.remember(archivePath, password)
                    updatePane(pane) { current ->
                        val view = current.archive ?: return@updatePane current
                        current.copy(archive = view.copy(unlocked = true))
                    }
                }
                val opener = pendingArchiveOpen
                pendingArchiveOpen = null
                pendingArchiveCacheDir = null
                opener?.invoke(target.absolutePath)
            } catch (needed: ArchivePasswordRequiredException) {
                clearArchiveExtracting(pane)
                _state.update {
                    it.copy(
                        archivePrompt = ArchivePromptState(
                            pane = pane,
                            archivePath = archivePath,
                            fileName = File(archivePath).name,
                            entryName = entryName,
                        ),
                    )
                }
            } catch (wrong: ArchivePasswordWrongException) {
                clearArchiveExtracting(pane)
                ArchivePasswords.forget(archivePath)
                _state.update {
                    it.copy(
                        archivePrompt = ArchivePromptState(
                            pane = pane,
                            archivePath = archivePath,
                            fileName = File(archivePath).name,
                            entryName = entryName,
                            error = wrong.message ?: "密码不正确",
                        ),
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                clearArchiveExtracting(pane)
                pendingArchiveOpen = null
                pendingArchiveCacheDir = null
                postMessage(UiMessage.Simple(R.string.ui_archive_entry_failed))
            }
        }
    }

    private fun stopArchiveLoading(pane: PaneId) {
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            current.copy(archive = view.copy(loading = false, error = null))
        }
    }

    private fun clearArchiveExtracting(pane: PaneId) {
        updatePane(pane) { current ->
            val view = current.archive ?: return@updatePane current
            current.copy(archive = view.copy(extracting = null))
        }
    }

    /** 冲突探测 + 起解压流程；[password] 一路带到 operator，加密条目靠它落地。 */
    private suspend fun proceedUnzip(
        zipPath: String,
        target: String,
        password: String?,
        entries: List<String>? = null,
    ) {
        try {
            val conflicts = operator.findZipConflicts(zipPath, target, password)
            if (conflicts.isEmpty()) {
                startFlow(OperationKind.UNZIP) {
                    operator.unzip(zipPath, target, ConflictPolicy.REPLACE, password, entries)
                }
            } else {
                pendingUnzip = PendingUnzip(zipPath, target, password, entries)
                _state.update {
                    it.copy(conflictPrompt = ConflictPrompt(OperationKind.UNZIP, conflicts.size))
                }
            }
        } catch (error: Exception) {
            if (isZipSlip(error)) {
                postMessage(UiMessage.Simple(R.string.ui_ops_zip_slip_rejected))
            } else {
                Log.e("VVFileUnzip", "probe failed", error)
                postMessage(UiMessage.Simple(R.string.ui_ops_unzip_probe_failed))
            }
        }
    }

    /** 冲突对话框的选择；policy 为 null 表示取消。 */
    fun resolveConflict(policy: ConflictPolicy?) {
        val pendingZip = pendingUnzip
        if (pendingZip != null) {
            pendingUnzip = null
            _state.update { it.copy(conflictPrompt = null) }
            if (policy == null) return
            startFlow(OperationKind.UNZIP) {
                operator.unzip(
                    pendingZip.zipPath,
                    pendingZip.targetDir,
                    policy,
                    pendingZip.password,
                    pendingZip.entries,
                )
            }
            return
        }
        val pending = pendingTransfer
        pendingTransfer = null
        _state.update { it.copy(conflictPrompt = null) }
        if (pending == null || policy == null) return
        runTransfer(pending.kind, pending.sources, pending.targetDir, policy)
    }

    fun cancelOperation() {
        operationJob?.cancel()
    }

    /** UI 展示完一次性提示后调用，避免重复 Toast。 */
    fun consumeMessage() {
        _state.update { if (it.message == null) it else it.copy(message = null) }
    }

    /**
     * 路径输入的候选：把输入拆成「所在目录 + 名字前缀」，列出该目录下匹配的条目。
     *
     * 目录候选带尾斜杠，便于继续往里输入；列不出内容（目录不存在/无权限）时返回空，
     * 交给面板只显示提示文案。
     */
    suspend fun suggestPaths(input: String): List<String> = withContext(Dispatchers.IO) {
        val (directory, prefix) = PathUtils.suggestionScope(input)
        val target = directory.ifEmpty { "/" }
        val entries = runCatching { repository.list(target, _state.value.showHidden) }
            .getOrNull()
            ?: return@withContext emptyList()
        entries.asSequence()
            .filter { prefix.isEmpty() || it.name.startsWith(prefix, ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .map { if (it.isDirectory) "${it.path}/" else it.path }
            .take(SUGGESTION_LIMIT)
            .toList()
    }

    /** 批量改权限：逐条应用同一个模式，最后汇总一条提示。 */
    fun changePermissions(paths: List<String>, mode: String) {
        if (isBusy()) return notifyBusy()
        if (paths.isEmpty()) return
        val trimmed = mode.trim()
        viewModelScope.launch {
            var succeeded = 0
            var failed = 0
            var reason: String? = null
            for (path in paths) {
                val result = runCatching { operator.chmod(path, trimmed) }.getOrNull()
                if (result?.isSuccess == true) {
                    succeeded++
                } else {
                    failed++
                    reason = reason ?: result?.failures?.firstOrNull()?.reason ?: "修改权限失败"
                }
            }
            postMessage(
                if (failed == 0) {
                    UiMessage.Simple(R.string.ui_ops_chmod_success)
                } else {
                    UiMessage.Result(succeeded, failed, 0, false, reason)
                },
            )
            afterOperation()
        }
    }

    private fun startTransfer(kind: OperationKind) {
        if (isBusy()) return notifyBusy()
        val s = _state.value
        val sourcePane = if (s.active == PaneId.LEFT) s.left else s.right
        val targetPane = if (s.active == PaneId.LEFT) s.right else s.left
        val sources = selectedPaths(sourcePane)
        if (sources.isEmpty()) return postMessage(UiMessage.Simple(R.string.ui_ops_nothing_selected))
        if (sourcePane.path == targetPane.path) {
            return postMessage(UiMessage.Simple(R.string.ui_ops_same_dir))
        }
        if (targetPane.path.isEmpty()) {
            return postMessage(UiMessage.Simple(R.string.ui_ops_target_invalid))
        }
        val targetDir = targetPane.path
        val normalizedTarget = PathUtils.normalize(targetDir)
        val intoSelf = sources.any { source ->
            val normalizedSource = PathUtils.normalize(source)
            normalizedSource == normalizedTarget || PathUtils.isAncestor(normalizedSource, normalizedTarget)
        }
        if (intoSelf) {
            return postMessage(UiMessage.Simple(R.string.ui_ops_into_self))
        }
        operationJob = viewModelScope.launch {
            val conflicts = try {
                operator.findConflicts(sources, targetDir)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                postMessage(UiMessage.Simple(R.string.ui_ops_conflict_check_failed))
                return@launch
            }
            if (conflicts.isEmpty()) {
                operationJob = null
                runTransfer(kind, sources, targetDir, ConflictPolicy.RENAME)
            } else {
                pendingTransfer = PendingTransfer(kind, sources, targetDir)
                _state.update { it.copy(conflictPrompt = ConflictPrompt(kind, conflicts.size)) }
            }
        }
    }

    private fun runTransfer(
        kind: OperationKind,
        sources: List<String>,
        targetDir: String,
        policy: ConflictPolicy,
    ) {
        startFlow(kind) {
            if (kind == OperationKind.COPY) {
                operator.copy(sources, targetDir, policy)
            } else {
                operator.move(sources, targetDir, policy)
            }
        }
    }

    private fun startFlow(kind: OperationKind, flowBuilder: () -> Flow<OperationEvent>) {
        if (isBusy()) return notifyBusy()
        _state.update { it.copy(operation = OperationUiState(kind = kind), conflictPrompt = null) }
        operationJob = viewModelScope.launch {
            try {
                flowBuilder().collect { event ->
                    when (event) {
                        is OperationEvent.Progress -> updateProgress(event.progress)
                        is OperationEvent.Finished -> onOperationFinished(event.result)
                    }
                }
            } catch (cancel: CancellationException) {
                _state.update { it.copy(operation = null) }
                postMessage(UiMessage.Simple(R.string.ui_ops_result_cancelled))
                afterOperation()
                throw cancel
            } catch (error: Exception) {
                _state.update { it.copy(operation = null) }
                postMessage(UiMessage.Result(0, 1, 0, false, errorMessage(error)))
                afterOperation()
            }
        }
    }

    private fun updateProgress(progress: OperationProgress) {
        _state.update { s ->
            val current = s.operation ?: return@update s
            s.copy(
                operation = current.copy(
                    progress = progress.fraction,
                    currentName = progress.currentName,
                    processedItems = progress.processedItems,
                    totalItems = progress.totalItems,
                    processedBytes = progress.processedBytes,
                    totalBytes = progress.totalBytes,
                    preparing = progress.phase == OperationPhase.PREPARING,
                ),
            )
        }
    }

    private fun onOperationFinished(result: OperationResult) {
        _state.update { it.copy(operation = null) }
        postResult(result)
        afterOperation()
    }

    /** 操作结束后刷新双窗格并退出选择态（目标窗格也刷新）。 */
    private fun afterOperation() {
        _state.update { s ->
            s.copy(
                left = s.left.copy(selected = emptySet()),
                right = s.right.copy(selected = emptySet()),
            )
        }
        refreshAll()
    }

    private fun createEntry(name: String, directory: Boolean) {
        if (isBusy()) return notifyBusy()
        val pane = activePaneState()
        if (pane.path.isEmpty()) return postMessage(UiMessage.Simple(R.string.ui_ops_target_invalid))
        val validated = validateName(name) ?: return
        viewModelScope.launch {
            try {
                val result = if (directory) {
                    operator.createDirectory(pane.path, validated)
                } else {
                    operator.createFile(pane.path, validated)
                }
                if (result.isSuccess) {
                    postMessage(
                        UiMessage.Simple(
                            if (directory) R.string.ui_ops_folder_created else R.string.ui_ops_file_created,
                        ),
                    )
                } else {
                    postResult(result)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                postMessage(UiMessage.Result(0, 1, 0, false, error.message))
            }
            afterOperation()
        }
    }

    private fun isBusy(): Boolean = operationJob?.isActive == true

    private fun notifyBusy() {
        postMessage(UiMessage.Simple(R.string.ui_ops_busy))
    }

    /** 校验并返回去除首尾空白的文件名；非法时推送提示并返回 null。 */
    private fun validateName(name: String): String? {
        val candidate = name.trim()
        return runCatching { PathUtils.validateFileName(candidate) }.getOrElse {
            postMessage(UiMessage.Simple(R.string.ui_ops_name_invalid))
            null
        }
    }

    private fun activePaneState(): PaneState =
        if (_state.value.active == PaneId.LEFT) _state.value.left else _state.value.right

    private fun selectedEntries(pane: PaneState): List<FileEntry> =
        pane.entries.filter { it.path in pane.selected }

    private fun selectedPaths(pane: PaneState): List<String> =
        selectedEntries(pane).map { it.path }

    private fun postMessage(message: UiMessage) {
        _state.update { it.copy(message = message) }
    }

    private fun postResult(result: OperationResult) {
        postMessage(
            UiMessage.Result(
                succeeded = result.succeeded.size,
                failed = result.failures.size,
                skipped = result.skipped.size,
                cancelled = result.cancelled,
                failureReason = result.failures.firstOrNull()?.reason,
            ),
        )
    }

    private fun isZipSlip(error: Exception): Boolean =
        error is java.util.zip.ZipException &&
            error.message?.contains("Invalid zip entry path", ignoreCase = true) == true

    private fun errorMessage(error: Exception): String =
        if (isZipSlip(error)) "压缩包包含非法路径，已拒绝解压" else error.message ?: "操作失败"

    private data class PendingTransfer(
        val kind: OperationKind,
        val sources: List<String>,
        val targetDir: String,
    )

    private data class PendingUnzip(
        val zipPath: String,
        val targetDir: String,
        val password: String? = null,
        val entries: List<String>? = null,
    )

    /** 文件打开在 M2 接入；此处只暴露判断给 UI。 */
    fun isDirectory(path: String): Boolean = File(path).isDirectory

    /** 外部「定位所在目录」要求的目标；下次加载该目录时用它做选中项。 */
    private var pendingLocate: String? = null

    /**
     * 从其他应用的「定位所在目录」进来：跳到文件所在目录并选中它。
     *
     * 目标是目录时直接进去（不选中任何条目）；目标已被删除时退化成只打开父目录。
     */
    fun locate(path: String, pane: PaneId) {
        setActive(pane)
        if (File(path).isDirectory) {
            navigate(pane, path)
            return
        }
        val directory = PathUtils.parentOf(path) ?: return
        val alreadyThere = paneState(pane).path == directory
        pendingLocate = path
        if (alreadyThere) {
            // navigate 对同一路径会早退，这里补一次加载让选中生效
            refresh(pane)
        } else {
            navigate(pane, directory)
        }
    }

    private fun load(
        pane: PaneId,
        path: String,
        history: List<String>,
        historyIndex: Int,
        keepEntries: Boolean = false,
        refreshing: Boolean = false,
    ) {
        loadJobs[pane]?.cancel()
        val pathChanged = path != paneState(pane).path
        updatePane(pane) {
            it.copy(
                path = path,
                history = history,
                historyIndex = historyIndex,
                loading = true,
                refreshing = refreshing,
                error = null,
                entries = if (keepEntries) it.entries else emptyList(),
                // 切目录就离开压缩包；刷新同一目录不算
                archive = if (pathChanged) null else it.archive,
                // 切换目录时退出选择态；刷新同一目录保留选择
                selected = if (pathChanged) emptySet() else it.selected,
            )
        }
        loadJobs[pane] = viewModelScope.launch {
            try {
                val entries = repository.list(path, _state.value.showHidden)
                    .sortedWith(_state.value.sort.comparator())
                val locateTarget = pendingLocate?.takeIf { target -> entries.any { it.path == target } }
                if (locateTarget != null) pendingLocate = null
                updatePane(pane) { current ->
                    // 列表刷新后剔除已不存在的条目，避免"已选 N 项"与列表不一致
                    val present = entries.map { it.path }.toSet()
                    current.copy(
                        entries = entries,
                        loading = false,
                        refreshing = false,
                        error = null,
                        selected = current.selected.intersect(present),
                    )
                }
                if (locateTarget != null) {
                    // 定位来的文件直接选中，并保证选择态只落在这一侧
                    _state.update { s -> s.withOnlySelection(pane, setOf(locateTarget)) }
                }
                runCatching { repository.storageStats(path) }
                    .onSuccess { stats -> _state.update { it.copy(storage = stats) } }
            } catch (cancel: CancellationException) {
                // 被更新的加载取消时清掉 loading，避免界面永久停在骨架屏
                updatePane(pane) { current ->
                    if (current.path == path) {
                        current.copy(loading = false, refreshing = false)
                    } else {
                        current
                    }
                }
                throw cancel
            } catch (error: Exception) {
                updatePane(pane) {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        error = error.toUserMessage(path),
                    )
                }
            }
        }
    }

    private fun paneState(pane: PaneId): PaneState =
        if (pane == PaneId.LEFT) _state.value.left else _state.value.right

    private fun updatePane(pane: PaneId, transform: (PaneState) -> PaneState) {
        _state.update { s ->
            if (pane == PaneId.LEFT) s.copy(left = transform(s.left))
            else s.copy(right = transform(s.right))
        }
    }

    private fun Exception.toUserMessage(target: String): String = when (this) {
        is SecurityException -> "没有权限读取此目录"
        is FileNotFoundException ->
            // Android 11+ 的 FUSE 会把「别人的 Android/data」「/storage/emulated」报成 ENOENT
            restrictedMessage(target) ?: (message ?: "目录不存在")

        else -> message ?: "读取失败"
    }

    private fun restrictedMessage(target: String): String? = when {
        isRestrictedSharedDir(target) -> "系统限制访问其他应用的 Android/data、Android/obb 目录"
        isStorageParent(target) -> "系统限制访问该目录，需要 root 权限"
        else -> null
    }

    /** `/storage/emulated` 本身、第二用户目录、`/storage/self` 这类 FUSE 不开放给应用的路径。 */
    private fun isStorageParent(path: String): Boolean {
        val normalized = path.replace('\\', '/').trimEnd('/')
        if (normalized == "/storage/emulated" || normalized == "/storage/self") return true
        if (normalized.startsWith("/storage/self/")) return true
        if (normalized.startsWith("/storage/emulated/")) {
            val user = normalized.removePrefix("/storage/emulated/").substringBefore('/')
            return user != "0"
        }
        return false
    }

    /** 共享存储里被系统保护的目录（其他应用的 Android/data、Android/obb）。 */
    private fun isRestrictedSharedDir(path: String): Boolean {
        val normalized = path.replace('\\', '/').trimEnd('/')
        return RESTRICTED_DIR_SUFFIXES.any { suffix ->
            normalized.endsWith(suffix) || normalized.contains("$suffix/")
        }
    }

    private companion object {
        val RESTRICTED_DIR_SUFFIXES = listOf("/Android/data", "/Android/obb")

        /** 批量重命名「批内互换」时的临时名前缀：点开头，且带序号，避免撞车。 */
        const val STAGING_PREFIX = ".vvrename_"

        /** 路径候选最多列几条。 */
        const val SUGGESTION_LIMIT = 12
    }
}





