package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceStorageArea

class WorkspaceDetailVM(
    private val id: String,
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
) : ViewModel() {
    private val _state = MutableStateFlow(WorkspaceDetailState())
    val state = _state.asStateFlow()

    private val _terminalState = MutableStateFlow(WorkspaceTerminalState())
    val terminalState = _terminalState.asStateFlow()

    private val _installProgress = MutableStateFlow<RootfsInstallProgress?>(null)
    val installProgress = _installProgress.asStateFlow()

    private val _installError = MutableStateFlow<String?>(null)
    val installError = _installError.asStateFlow()
    private var searchJob: Job? = null

    init {
        loadWorkspace()
        refresh()
    }

    fun selectArea(area: WorkspaceStorageArea) {
        searchJob?.cancel()
        _state.update {
            it.copy(
                area = area,
                path = "",
                entries = emptyList(),
                searchQuery = "",
                searchResults = emptyList(),
                searching = false,
                searchTruncated = false,
                error = null,
            )
        }
        refresh()
    }

    fun open(entry: WorkspaceFileEntry) {
        if (!entry.isDirectory) return
        searchJob?.cancel()
        _state.update {
            it.copy(
                path = entry.path,
                entries = emptyList(),
                searchQuery = "",
                searchResults = emptyList(),
                searching = false,
                searchTruncated = false,
                error = null,
            )
        }
        refresh()
    }

    fun goUp() {
        val path = state.value.path
        if (path.isBlank()) return
        searchJob?.cancel()
        _state.update {
            it.copy(
                path = path.substringBeforeLast('/', missingDelimiterValue = ""),
                entries = emptyList(),
                searchQuery = "",
                searchResults = emptyList(),
                searching = false,
                searchTruncated = false,
                error = null,
            )
        }
        refresh()
    }

    fun updateSearchQuery(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            _state.update {
                it.copy(
                    searchQuery = query,
                    searchResults = emptyList(),
                    searching = false,
                    searchTruncated = false,
                )
            }
            return
        }
        val areaSnapshot = state.value.area
        val pathSnapshot = state.value.path
        _state.update { it.copy(searchQuery = query, searching = true, error = null) }
        searchJob = viewModelScope.launch {
            delay(220)
            runCatching {
                searchWorkspaceFiles(
                    startPath = pathSnapshot,
                    query = trimmed,
                    listDir = { dir ->
                        repository.listFiles(id = id, area = areaSnapshot, path = dir)
                    },
                )
            }.onSuccess { result ->
                _state.update { current ->
                    if (current.area == areaSnapshot && current.path == pathSnapshot && current.searchQuery == query) {
                        current.copy(
                            searchResults = result.entries,
                            searching = false,
                            searchTruncated = result.truncated,
                        )
                    } else current
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _state.update {
                    it.copy(
                        searching = false,
                        error = error.message ?: "搜索工作区文件失败",
                    )
                }
            }
        }
    }

    fun clearSearch() {
        updateSearchQuery("")
    }

    fun dismissImportStatus() {
        _state.update { it.copy(importStatus = null) }
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            runCatching {
                repository.listFiles(
                    id = id,
                    area = state.value.area,
                    path = state.value.path,
                )
            }.onSuccess { entries ->
                _state.update { it.copy(entries = entries, loading = false) }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        entries = emptyList(),
                        loading = false,
                        error = error.message ?: "加载工作区文件失败",
                    )
                }
            }
        }
    }

    fun delete(entry: WorkspaceFileEntry) {
        viewModelScope.launch {
            runCatching {
                repository.deleteFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    recursive = entry.isDirectory,
                )
            }.onSuccess {
                refresh()
                val activeQuery = state.value.searchQuery
                if (activeQuery.isNotBlank()) {
                    updateSearchQuery(activeQuery)
                }
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "删除失败") }
            }
        }
    }

    fun importFile(inputStream: InputStream, fileName: String) {
        importFiles(listOf(WorkspaceImportRequest(fileName = fileName, openStream = { inputStream })))
    }

    fun importFiles(items: List<WorkspaceImportRequest>) {
        if (items.isEmpty()) return
        val areaSnapshot = state.value.area
        val destinationSnapshot = state.value.path
        viewModelScope.launch {
            _state.update {
                it.copy(
                    importing = true,
                    error = null,
                    importStatus = "准备导入 ${items.size} 个文件…",
                )
            }
            var succeeded = 0
            val failedNames = mutableListOf<String>()
            items.forEachIndexed { index, item ->
                val safeName = sanitizeImportFileName(item.fileName, index + 1)
                _state.update {
                    it.copy(importStatus = "正在导入 ${index + 1}/${items.size}：$safeName…")
                }
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val stream = item.openStream()
                            ?: throw java.io.IOException("无法读取文件流")
                        repository.importFile(
                            id = id,
                            area = areaSnapshot,
                            destinationPath = destinationSnapshot,
                            fileName = safeName,
                            inputStream = stream,
                        )
                    }
                }
                if (result.isSuccess) {
                    succeeded++
                } else {
                    val err = result.exceptionOrNull()
                    if (err is CancellationException) throw err
                    failedNames.add(safeName)
                }
            }
            val summary = when {
                failedNames.isEmpty() -> "已成功导入 $succeeded 个文件"
                succeeded == 0 -> "导入失败（${failedNames.size} 个文件未能读取）"
                else -> "已导入 $succeeded/${items.size} 个文件（失败：${failedNames.take(2).joinToString("、")}${if (failedNames.size > 2) " 等" else ""}）"
            }
            _state.update {
                it.copy(
                    importing = false,
                    importStatus = summary,
                    error = if (succeeded == 0 && failedNames.isNotEmpty()) summary else it.error,
                )
            }
            refresh()
            val activeQuery = state.value.searchQuery
            if (activeQuery.isNotBlank()) {
                updateSearchQuery(activeQuery)
            }
        }
    }

    fun exportFile(entry: WorkspaceFileEntry, outputStream: OutputStream) {
        viewModelScope.launch {
            runCatching {
                repository.exportFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    outputStream = outputStream,
                )
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "导出文件失败") }
            }
        }
    }

    suspend fun resolveImageFile(
        entry: WorkspaceFileEntry,
        area: WorkspaceStorageArea,
    ): File = repository.resolveFile(id, area, entry.path)

    /**
     * 把当前区域下的文件导出到 cacheDir 的临时文件, 完成后回调 [onReady].
     * 供分享 / 图片预览 / 交给系统应用打开等复用 (它们都需要一个 FileProvider 可访问的真实 File).
     */
    fun exportToCacheFile(entry: WorkspaceFileEntry, cacheDir: File, onReady: (File) -> Unit) {
        viewModelScope.launch {
            runCatching {
                val dir = File(cacheDir, "workspace_share").apply { mkdirs() }
                val file = File(dir, entry.name)
                file.outputStream().use { output ->
                    repository.exportFile(
                        id = id,
                        area = state.value.area,
                        path = entry.path,
                        outputStream = output,
                    )
                }
                file
            }.onSuccess(onReady).onFailure { error ->
                _state.update { it.copy(error = error.message ?: "导出文件失败") }
            }
        }
    }

    fun setToolApproval(toolName: String, needsApproval: Boolean) {
        viewModelScope.launch {
            val workspace = state.value.workspace ?: return@launch
            repository.setToolApproval(workspace.id, toolName, needsApproval)
            loadWorkspace()
        }
    }

    fun installRootfs(url: String) {
        viewModelScope.launch {
            _installError.value = null
            val workspace = state.value.workspace ?: return@launch
            _installProgress.value = RootfsInstallProgress(stage = RootfsInstallStage.DOWNLOADING)
            try {
                terminalSessionManager.closeWorkspace(workspace.root)
                repository.installRootfs(workspace.id, url) { progress ->
                    _installProgress.value = progress
                }
                loadWorkspace()
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                _installError.value = error.message ?: "Rootfs 安装失败"
            } finally {
                _installProgress.value = null
            }
        }
    }

    fun dismissInstallError() {
        _installError.value = null
    }

    fun executeTerminalCommand(command: String) {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return
        // 原子地完成「检查 running」与「置 running=true」, 避免两次快速提交并发启动两条命令
        val previous = _terminalState.getAndUpdate { state ->
            if (state.running) {
                state
            } else {
                state.copy(
                    running = true,
                    input = "",
                    history = state.history + WorkspaceTerminalEntry.Command(trimmed),
                )
            }
        }
        if (previous.running) return
        viewModelScope.launch {
            runCatching {
                repository.executeCommand(id, trimmed)
            }.onSuccess { result ->
                _terminalState.update {
                    it.copy(
                        running = false,
                        history = it.history + WorkspaceTerminalEntry.Result(result),
                    )
                }
            }.onFailure { error ->
                _terminalState.update {
                    it.copy(
                        running = false,
                        history = it.history + WorkspaceTerminalEntry.Error(error.message ?: "命令执行失败"),
                    )
                }
            }
        }
    }

    fun updateTerminalInput(input: String) {
        _terminalState.update { it.copy(input = input) }
    }

    fun clearTerminal() {
        _terminalState.update { it.copy(history = emptyList()) }
    }

    private fun loadWorkspace() {
        viewModelScope.launch {
            val workspace = repository.getById(id)
            _state.update { it.copy(workspace = workspace) }
        }
    }
}

data class WorkspaceImportRequest(
    val fileName: String,
    val openStream: () -> InputStream?,
)

data class WorkspaceDetailState(
    val workspace: WorkspaceEntity? = null,
    val area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val path: String = "",
    val entries: List<WorkspaceFileEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val searchQuery: String = "",
    val searchResults: List<WorkspaceFileEntry> = emptyList(),
    val searching: Boolean = false,
    val searchTruncated: Boolean = false,
    val importing: Boolean = false,
    val importStatus: String? = null,
)

data class WorkspaceTerminalState(
    val input: String = "",
    val running: Boolean = false,
    val history: List<WorkspaceTerminalEntry> = emptyList(),
)

sealed interface WorkspaceTerminalEntry {
    data class Command(val command: String) : WorkspaceTerminalEntry
    data class Result(val result: WorkspaceCommandResult) : WorkspaceTerminalEntry
    data class Error(val message: String) : WorkspaceTerminalEntry
}
