package com.securecrack.tubegrab.ui.page.downloadv2.configure

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.securecrack.tubegrab.database.objects.CommandTemplate
import com.securecrack.tubegrab.download.DownloaderV2
import com.securecrack.tubegrab.download.Task
import com.securecrack.tubegrab.util.CONFIGURE
import com.securecrack.tubegrab.util.DownloadUtil
import com.securecrack.tubegrab.util.PlaylistResult
import com.securecrack.tubegrab.util.PreferenceUtil.getBoolean
import com.securecrack.tubegrab.util.VideoInfo
import com.securecrack.tubegrab.util.findURLsFromString
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "DownloadDialogViewModel"

class DownloadDialogViewModel(private val downloader: DownloaderV2) : ViewModel() {

    sealed interface SelectionState {
        data object Idle : SelectionState

        data class PlaylistSelection(val result: PlaylistResult) : SelectionState

        data class FormatSelection(val info: VideoInfo) : SelectionState
    }

    sealed interface SheetState {
        data object InputUrl : SheetState

        data class Configure(val urlList: List<String>) : SheetState

        data class Loading(val taskKey: String, val job: Job) : SheetState

        data class Error(val action: Action, val throwable: Throwable) : SheetState
    }

    sealed interface SheetValue {
        data object Expanded : SheetValue

        data object Hidden : SheetValue
    }

    sealed interface Action {
        data object HideSheet : Action

        data class ShowSheet(val urlList: List<String>? = null) : Action

        data class ProceedWithURLs(val urlList: List<String>) : Action

        /** Starts fetching video info early so the download can start without waiting. */
        data class PrefetchInfo(val text: String) : Action

        /** Starts downloading as soon as a link is pasted or shared (yt-dlp style). */
        data class DownloadImmediately(val text: String) : Action

        data object Reset : Action

        data class FetchPlaylist(
            val url: String,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data class FetchFormats(
            val url: String,
            val audioOnly: Boolean,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data class DownloadWithPreset(
            val urlList: List<String>,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data class RunCommand(
            val url: String,
            val template: CommandTemplate,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data object Cancel : Action
    }

    private val mSelectionStateFlow: MutableStateFlow<SelectionState> =
        MutableStateFlow(SelectionState.Idle)
    private val mSheetStateFlow: MutableStateFlow<SheetState> =
        MutableStateFlow(SheetState.InputUrl)
    private val mSheetValueFlow: MutableStateFlow<SheetValue> = MutableStateFlow(SheetValue.Hidden)

    val selectionStateFlow = mSelectionStateFlow.asStateFlow()
    val sheetStateFlow = mSheetStateFlow.asStateFlow()
    val sheetValueFlow = mSheetValueFlow.asStateFlow()

    private val sheetState
        get() = sheetStateFlow.value

    private var prefetchUrl: String? = null
    private var prefetchJob: Deferred<Result<VideoInfo>>? = null
    private var prefetchDebounceJob: Job? = null
    private var presetEnqueuePending = false

    private fun prefetchKey(raw: String): String =
        findURLsFromString(raw).firstOrNull() ?: raw.trim()

    private fun prefetchTaskKey(url: String): String =
        "Prefetch_${url.hashCode().toUInt().toString(16)}"

    private fun schedulePrefetch(action: Action.PrefetchInfo) {
        val url = findURLsFromString(action.text).firstOrNull() ?: return
        if (url == prefetchUrl && prefetchJob != null) return
        prefetchDebounceJob?.cancel()
        prefetchDebounceJob =
            viewModelScope.launch {
                // Wait for the link (paste or typing) to settle before starting yt-dlp.
                delay(350)
                startPrefetch(url)
            }
    }

    private fun startPrefetch(rawUrl: String): Deferred<Result<VideoInfo>>? {
        val url = prefetchKey(rawUrl)
        if (url.isEmpty()) return null
        prefetchDebounceJob?.cancel()
        prefetchDebounceJob = null
        val oldUrl = prefetchUrl
        val oldJob = prefetchJob
        if (url == oldUrl && oldJob != null) return oldJob
        oldJob?.cancel()
        oldUrl?.let { YoutubeDL.destroyProcessById(prefetchTaskKey(it)) }

        val preferences =
            DownloadUtil.DownloadPreferences.createFromPreferences().copy(extractAudio = false)
        val job =
            viewModelScope.async(Dispatchers.IO) {
                DownloadUtil.fetchVideoInfoFromUrl(
                    url = url,
                    taskKey = prefetchTaskKey(url),
                    preferences = preferences,
                )
            }
        prefetchUrl = url
        prefetchJob = job
        return job
    }

    private suspend fun awaitPrefetchedInfo(rawUrl: String): VideoInfo? {
        if (prefetchKey(rawUrl) != prefetchUrl) return null
        val job = prefetchJob ?: return null
        return try {
            job.await().getOrNull()
        } catch (ce: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    override fun onCleared() {
        prefetchDebounceJob?.cancel()
        prefetchJob?.cancel()
        prefetchUrl?.let { YoutubeDL.destroyProcessById(prefetchTaskKey(it)) }
        super.onCleared()
    }

    fun postAction(action: Action) {
        with(action) {
            when (this) {
                is Action.PrefetchInfo -> schedulePrefetch(this)
                is Action.DownloadImmediately -> downloadImmediately(this)
                is Action.ProceedWithURLs -> proceedWithUrls(this)
                is Action.FetchFormats -> fetchFormat(this)
                is Action.FetchPlaylist -> fetchPlaylist(this)
                is Action.DownloadWithPreset -> downloadWithPreset(urlList, preferences)
                is Action.RunCommand -> runCommand(url, template, preferences)
                Action.HideSheet -> hideDialog()
                is Action.ShowSheet -> showDialog(this)
                Action.Cancel -> cancel()
                Action.Reset -> resetSelectionState()
            }
        }
    }

    private fun isManualConfigureEnabled(): Boolean = CONFIGURE.getBoolean()

    private fun isLikelyPlaylistUrl(url: String): Boolean =
        url.contains("/playlist", ignoreCase = true) ||
            (url.contains("list=", ignoreCase = true) &&
                !url.contains("v=", ignoreCase = true))

    private fun downloadImmediately(action: Action.DownloadImmediately) {
        // Manual configure mode keeps prefetching only; the user still presses Continue.
        if (isManualConfigureEnabled()) return
        val urls = findURLsFromString(action.text)
        if (urls.isNotEmpty()) startInstantDownload(urls)
    }

    private fun startInstantDownload(rawUrls: List<String>) {
        val urls =
            rawUrls
                .flatMap { findURLsFromString(it).ifEmpty { listOf(it.trim()) } }
                .filter { it.isNotEmpty() }
                .distinct()
        if (urls.isEmpty()) return

        val preferences = DownloadUtil.DownloadPreferences.createFromPreferences()

        if (isLikelyPlaylistUrl(urls.first())) {
            // Playlists need the playlist picker/configure flow.
            mSheetStateFlow.update { SheetState.Configure(urls) }
            mSheetValueFlow.update { SheetValue.Expanded }
            return
        }

        if (urls.size > 1) {
            urls.forEach { downloader.enqueue(Task(url = it, preferences = preferences)) }
            mSheetValueFlow.update { SheetValue.Hidden }
            return
        }

        val url = urls.first()
        val prefetch = startPrefetch(url)
        if (prefetch == null) {
            downloader.enqueue(Task(url = url, preferences = preferences))
            mSheetValueFlow.update { SheetValue.Hidden }
            return
        }

        val waitJob =
            viewModelScope.launch {
                val info =
                    try {
                        prefetch.await().getOrNull()
                    } catch (ce: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                // A newer prefetch superseded this one; drop this download.
                if (prefetchJob !== prefetch) return@launch
                val task = Task(url = url, preferences = preferences)
                if (info != null) {
                    downloader.enqueue(
                        task,
                        Task.State(
                            downloadState = Task.DownloadState.ReadyWithInfo,
                            videoInfo = info,
                            viewState = Task.ViewState.fromVideoInfo(info),
                        ),
                    )
                } else {
                    // Prefetch failed; let DownloaderV2 run the normal fetch + error flow.
                    downloader.enqueue(task)
                }
                mSheetValueFlow.update { SheetValue.Hidden }
            }
        mSheetStateFlow.update { SheetState.Loading(taskKey = prefetchTaskKey(url), job = waitJob) }
        mSheetValueFlow.update { SheetValue.Expanded }
    }

    private fun proceedWithUrls(action: Action.ProceedWithURLs) {
        if (!isManualConfigureEnabled()) {
            startInstantDownload(action.urlList)
            return
        }
        mSheetStateFlow.update { SheetState.Configure(action.urlList) }
        if (action.urlList.size == 1) startPrefetch(action.urlList.first())
    }

    private fun fetchPlaylist(action: Action.FetchPlaylist) {
        val (url, preferences) = action

        val job =
            viewModelScope.launch(Dispatchers.IO) {
                DownloadUtil.getPlaylistOrVideoInfo(
                        playlistURL = url,
                        downloadPreferences = preferences,
                    )
                    .onSuccess { info ->
                        withContext(Dispatchers.Main) {
                            when (info) {
                                is PlaylistResult -> {
                                    mSelectionStateFlow.update {
                                        SelectionState.PlaylistSelection(result = info)
                                    }
                                }

                                is VideoInfo -> {
                                    mSelectionStateFlow.update {
                                        SelectionState.FormatSelection(info = info)
                                    }
                                }
                            }
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        mSheetStateFlow.update { SheetState.Error(action = action, throwable = th) }
                    }
            }
        mSheetStateFlow.update { SheetState.Loading(taskKey = "FetchPlaylist_$url", job = job) }
    }

    private fun fetchFormat(action: Action.FetchFormats) {
        val (url, audioOnly, preferences) = action
        val taskKey = "FetchFormat_$url"

        // LAZY start: publish Loading before the coroutine can finish with prefetched info.
        val job =
            viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val prefetched = awaitPrefetchedInfo(url)
                val result: Result<VideoInfo> =
                    if (prefetched != null) {
                        Result.success(prefetched)
                    } else {
                        DownloadUtil.fetchVideoInfoFromUrl(
                            url = url,
                            preferences = preferences.copy(extractAudio = audioOnly),
                            taskKey = taskKey,
                        )
                    }
                result
                    .onSuccess { info ->
                        withContext(Dispatchers.Main) {
                            mSelectionStateFlow.update {
                                SelectionState.FormatSelection(info = info)
                            }
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        withContext(Dispatchers.Main) {
                            mSheetStateFlow.update { SheetState.Error(action, throwable = th) }
                        }
                    }
            }

        mSheetStateFlow.update { SheetState.Loading(taskKey = taskKey, job = job) }
        job.start()
    }

    private fun downloadWithPreset(
        urlList: List<String>,
        preferences: DownloadUtil.DownloadPreferences,
    ) {
        val url = urlList.singleOrNull()
        val job = prefetchJob
        if (url == null || job == null || prefetchKey(url) != prefetchUrl) {
            urlList.forEach { downloader.enqueue(Task(url = it, preferences = preferences)) }
            hideDialog()
            return
        }
        if (presetEnqueuePending) return
        presetEnqueuePending = true
        viewModelScope.launch {
            try {
                val info =
                    try {
                        job.await().getOrNull()
                    } catch (ce: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                val task = Task(url = url, preferences = preferences)
                if (info != null) {
                    downloader.enqueue(
                        task,
                        Task.State(
                            downloadState = Task.DownloadState.ReadyWithInfo,
                            videoInfo = info,
                            viewState = Task.ViewState.fromVideoInfo(info),
                        ),
                    )
                } else {
                    // Prefetch failed; let DownloaderV2 run the normal fetch + error flow.
                    downloader.enqueue(task)
                }
                hideDialog()
            } finally {
                presetEnqueuePending = false
            }
        }
    }

    private fun runCommand(
        url: String,
        template: CommandTemplate,
        preferences: DownloadUtil.DownloadPreferences,
    ) {
        val task =
            Task(
                url = url,
                type = Task.TypeInfo.CustomCommand(template = template),
                preferences = preferences,
            )
        downloader.enqueue(task)
    }

    private fun hideDialog() {
        mSheetValueFlow.update { SheetValue.Hidden }
        when (sheetState) {
            is SheetState.Loading -> {
                cancel()
            }

            else -> {}
        }
    }

    private fun showDialog(action: Action.ShowSheet) {
        val urlList = action.urlList
        if (!urlList.isNullOrEmpty()) {
            if (!isManualConfigureEnabled()) {
                startInstantDownload(urlList)
                return
            }
            mSheetStateFlow.update { SheetState.Configure(urlList) }
            if (urlList.size == 1) startPrefetch(urlList.first())
        } else {
            mSheetStateFlow.update { SheetState.InputUrl }
        }
        mSheetValueFlow.update { SheetValue.Expanded }
    }

    private fun cancel(): Boolean {
        return when (val state = sheetState) {
            is SheetState.Loading -> {
                val isPrefetch = state.taskKey == prefetchUrl?.let(::prefetchTaskKey)
                val res = YoutubeDL.destroyProcessById(id = state.taskKey)
                if (res || isPrefetch) {
                    state.job.cancel()
                }
                if (isPrefetch) {
                    prefetchJob?.cancel()
                    prefetchUrl = null
                    prefetchJob = null
                }
                res || isPrefetch
            }
            else -> false
        }
    }

    private fun resetSelectionState() {
        mSelectionStateFlow.update { SelectionState.Idle }
    }
}
