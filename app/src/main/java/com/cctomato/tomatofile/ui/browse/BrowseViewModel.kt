package com.cctomato.tomatofile.ui.browse

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileKinds
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.fs.friendlyMessage
import com.cctomato.tomatofile.tomatoContainer
import com.cctomato.tomatofile.ui.nav.Routes
import com.cctomato.tomatofile.util.StoragePermissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BrowserState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val source: FileSource? = null,
    val path: String = "/",
    val entries: List<FileEntry> = emptyList(),
    val error: String? = null,
    val permissionRequired: Boolean = false,
    val uploading: Boolean = false,
    val uploadTotal: Int = 0,
    val uploadDone: Int = 0,
    val uploadMessage: String? = null
)

class BrowseViewModel(
    application: Application,
    savedStateHandle: SavedStateHandle
) : AndroidViewModel(application) {
    private val container = application.tomatoContainer
    private val sourceId: String = savedStateHandle.get<String>("sourceId").orEmpty()
    private val initialPath: String = Routes.decodePath(savedStateHandle.get<String>("path"))
    private val _state = MutableStateFlow(BrowserState(path = initialPath))
    val state: StateFlow<BrowserState> = _state.asStateFlow()
    private var requestId = 0
    private var scrollRequestVersion = 0
    private var consumedScrollVersion = -1

    private data class DirectorySnapshot(val path: String, val entries: List<FileEntry>)

    // Parent directories already visited. Returning pops a snapshot instead of hitting the
    // network again, so the list and its scroll position survive a back navigation.
    private val history = mutableListOf<DirectorySnapshot>()

    init {
        load(initialPath)
    }

    /** True exactly once per navigation request; lets the screen scroll to top without
     * resetting the position when returning from a preview. */
    fun consumeScrollRequest(): Boolean {
        if (consumedScrollVersion == scrollRequestVersion) return false
        consumedScrollVersion = scrollRequestVersion
        return true
    }

    private fun permissionNeeded(source: FileSource?): Boolean =
        source?.type == com.cctomato.tomatofile.data.model.SourceType.LOCAL &&
            !StoragePermissions.hasAllFilesAccess(getApplication())

    fun load(path: String, refresh: Boolean = false) {
        val normalized = FsPaths.normalize(path)
        if (refresh) container.thumbnails.invalidateDirectory(sourceId, normalized)
        val current = ++requestId
        // Clear the previous directory immediately so a slow listing cannot show stale files.
        _state.update {
            it.copy(
                loading = !refresh,
                refreshing = refresh,
                path = normalized,
                entries = if (refresh) it.entries else emptyList(),
                error = null
            )
        }
        viewModelScope.launch {
            val source = container.sources.get(sourceId)
            if (source == null) {
                _state.value = BrowserState(
                    loading = false,
                    path = normalized,
                    error = "这个存储配置已被删除"
                )
                return@launch
            }
            _state.update {
                it.copy(
                    loading = !refresh,
                    refreshing = refresh,
                    path = normalized,
                    entries = if (refresh) it.entries else emptyList(),
                    source = source,
                    error = null,
                    permissionRequired = permissionNeeded(source)
                )
            }
            runCatching {
                container.repository.list(source, normalized, forceRefresh = refresh)
            }.onSuccess { entries ->
                if (current != requestId) return@onSuccess
                _state.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        entries = entries,
                        error = null,
                        permissionRequired = permissionNeeded(source)
                    )
                }
            }.onFailure { throwable ->
                if (current != requestId) return@onFailure
                _state.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        entries = emptyList(),
                        error = throwable.friendlyMessage("无法读取目录"),
                        permissionRequired = permissionNeeded(source)
                    )
                }
            }
        }
    }

    fun refresh() = load(_state.value.path, refresh = true)

    fun navigateTo(path: String) {
        val normalized = FsPaths.normalize(path)
        val current = _state.value
        if (normalized == current.path) return

        // Breadcrumb / back navigation to an ancestor: restore the cached listing.
        val cachedIndex = history.indexOfLast { it.path == normalized }
        if (cachedIndex >= 0) {
            val snapshot = history[cachedIndex]
            while (history.size > cachedIndex) history.removeAt(history.lastIndex)
            restore(snapshot)
            return
        }

        // Descending into a child: remember the current directory first.
        if (!current.loading && current.error == null) {
            history.add(DirectorySnapshot(current.path, current.entries))
            if (history.size > 32) history.removeAt(0)
        }
        scrollRequestVersion++
        load(normalized)
    }

    fun open(path: String) = navigateTo(path)

    fun goUp() {
        val path = _state.value.path
        if (!FsPaths.isRoot(path)) navigateTo(FsPaths.parent(path))
    }

    private fun restore(snapshot: DirectorySnapshot) {
        requestId++
        val current = _state.value
        // Keep upload fields intact: a directory restore must not look like a cancelled upload
        // and re-enable the upload button while a transfer is still running.
        _state.update {
            it.copy(
                loading = false,
                refreshing = false,
                source = current.source,
                path = snapshot.path,
                entries = snapshot.entries,
                error = null,
                permissionRequired = permissionNeeded(current.source)
            )
        }
    }

    fun retry() = load(_state.value.path)

    fun canGoUp(): Boolean = !FsPaths.isRoot(_state.value.path)

    /** Uploads the picked documents into the current directory one by one, then refreshes. */
    fun upload(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val source = _state.value.source ?: return
        if (source.type != SourceType.WEBDAV) {
            _state.update { it.copy(uploadMessage = "当前存储类型不支持上传") }
            return
        }
        if (_state.value.uploading) return
        val directory = _state.value.path
        _state.update {
            it.copy(
                uploading = true,
                uploadTotal = uris.size,
                uploadDone = 0,
                uploadMessage = null
            )
        }
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            var succeeded = 0
            var lastError: String? = null
            for (uri in uris) {
                val outcome = try {
                    Result.success(
                        withContext(Dispatchers.IO) {
                            val name = displayName(resolver, uri)
                            val size = displaySize(resolver, uri)
                            val mime = resolver.getType(uri) ?: FileKinds.mimeForName(name)
                            val input = resolver.openInputStream(uri)
                                ?: throw IllegalStateException("无法读取所选文件")
                            input.use { stream ->
                                container.repository.upload(
                                    source, directory, name, stream, size, mime
                                )
                            }
                        }
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (outcome.isSuccess) {
                    succeeded++
                } else {
                    lastError = outcome.exceptionOrNull()?.friendlyMessage("上传失败")
                }
                _state.update { it.copy(uploadDone = it.uploadDone + 1) }
            }
            val failed = uris.size - succeeded
            val message = when {
                failed == 0 -> "已上传 $succeeded 个文件"
                succeeded == 0 -> "上传失败：${lastError ?: "未知错误"}"
                else -> "已上传 $succeeded 个，$failed 个失败"
            }
            // Uploads changed the listing, so cached parent snapshots are stale as well.
            history.clear()
            _state.update {
                it.copy(
                    uploading = false,
                    uploadTotal = 0,
                    uploadDone = 0,
                    uploadMessage = message
                )
            }
            if (_state.value.path == directory) load(directory, refresh = true)
        }
    }

    fun consumeUploadMessage() {
        _state.update { it.copy(uploadMessage = null) }
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String {
        var name = ""
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) name = cursor.getString(index).orEmpty()
                    }
                }
        }
        if (name.isBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        }
        return name
    }

    private fun displaySize(resolver: ContentResolver, uri: Uri): Long {
        var size = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (index >= 0 && !cursor.isNull(index)) size = cursor.getLong(index)
                    }
                }
        }
        // SAF providers sometimes report 0 for unknown/stale sizes; treat it as unknown so the
        // upload falls back to chunked transfer instead of sending Content-Length: 0.
        return if (size > 0L) size else -1L
    }
}