package com.pekempy.ReadAloudbooks.ui.player

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.MediaMetadata
import com.pekempy.ReadAloudbooks.data.Book
import com.pekempy.ReadAloudbooks.data.UserPreferencesRepository
import com.pekempy.ReadAloudbooks.data.api.AppContainer
import com.pekempy.ReadAloudbooks.data.Chapter
import com.pekempy.ReadAloudbooks.util.DownloadUtils
import com.pekempy.ReadAloudbooks.util.FormatUtils
import com.pekempy.ReadAloudbooks.util.ColorExtractor
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile
import android.net.Uri
import android.content.ComponentName
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.util.concurrent.TimeUnit
import com.pekempy.ReadAloudbooks.data.UnifiedProgress
import com.pekempy.ReadAloudbooks.data.ReadingStatsRepository
import com.pekempy.ReadAloudbooks.data.ReadingSession

class ReadAloudAudioViewModel(private val repository: UserPreferencesRepository) : ViewModel() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var player: Player? = null
    private lateinit var statsRepository: ReadingStatsRepository
    private var sessionStartTime: Long? = null
    var currentBook by mutableStateOf<Book?>(null)
    var isPlaying by mutableStateOf(false)
    var currentPosition by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var playbackSpeed by mutableFloatStateOf(1.0f)
    var isLoading by mutableStateOf(true)
    var chapters by mutableStateOf<List<Chapter>>(emptyList())
    var currentChapterIndex by mutableIntStateOf(-1)
    var sleepTimerRemaining by mutableLongStateOf(0L)
    var error by mutableStateOf<String?>(null)
    var sleepTimerFinishChapter by mutableStateOf(false)
    var currentElementId by mutableStateOf<String?>(null)
        private set
    
    var audioChapterOffsets by mutableStateOf<Map<String, Double>>(emptyMap())
        private set
    
    data class SyncConfirmation(
        val newPositionMs: Long,
        val progressPercent: Float,
        val localProgressPercent: Float,
        val source: String
    )
    var syncConfirmation by mutableStateOf<SyncConfirmation?>(null)
    
    private var lastSyncCheckTime = 0L
    private var sleepTimerJob: Job? = null
    private var progressJob: Job? = null
    private var lastSaveTime = 0L
    private var autoSyncProgress = true  // kept in sync with UserPreferences via init collector
    private var loadJob: Job? = null
    private var filesDir: File? = null
    private var appContext: android.content.Context? = null
    private var currentZipFile: ZipFile? = null
    private var pendingSeekPosition: Long? = null
    private var loadedSpineHrefs: List<String> = emptyList()
    
    data class ClipSegment(
        val elementId: String, 
        val audioSrc: String,
        val audioFile: File,
        val clipBeginMs: Long,
        var clipEndMs: Long,
        val cumulativeStartMs: Long,
        val chapterIndex: Int,
        val subSegments: MutableList<SubSegment> = mutableListOf()
    )
    
    data class SubSegment(
        val elementId: String,
        val relativeStartMs: Long,
        val durationMs: Long
    )
    
    
    private val clipSegments = mutableListOf<ClipSegment>()
    private val extractedAudioFiles = mutableMapOf<String, File>() 

    init {
        viewModelScope.launch {
            repository.userSettings.collect { autoSyncProgress = it.autoSyncProgress }
        }
    }

    fun initializePlayer(context: android.content.Context) {
        this.appContext = context.applicationContext
        this.filesDir = context.filesDir
        if (!::statsRepository.isInitialized) {
            statsRepository = ReadingStatsRepository(context.applicationContext)
        }
        
        if (player == null) {
            val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
            controllerFuture?.addListener({
                val controller = controllerFuture?.get() ?: return@addListener
                this.player = controller
                
                controller.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        this@ReadAloudAudioViewModel.isPlaying = playing
                        if (playing) {
                            this@ReadAloudAudioViewModel.startSession()
                        } else {
                            this@ReadAloudAudioViewModel.endSession()
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val index = controller.currentMediaItemIndex
                        if (index in clipSegments.indices) {
                            val clip = clipSegments[index]
                            currentElementId = clip.elementId
                            currentChapterIndex = clip.chapterIndex
                            android.util.Log.d("ReadAloudAudioVM", "Transition to element: $currentElementId, Chapter: $currentChapterIndex")
                        }
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) {
                            pendingSeekPosition?.let { seekPos ->
                                val targetPos = seekPos.coerceIn(0, duration)
                                this@ReadAloudAudioViewModel.seekTo(targetPos)
                                pendingSeekPosition = null
                            }
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        android.util.Log.e("ReadAloudAudioVM", "Playback error: ${error.message}")
                        this@ReadAloudAudioViewModel.error = "Playback error: ${error.message}"
                    }
                })
                startProgressUpdate()
            }, MoreExecutors.directExecutor())
        }
    }

    fun loadBook(
        bookId: String, 
        smilData: Map<String, List<com.pekempy.ReadAloudbooks.ui.reader.ReaderViewModel.SyncSegment>>, 
        chapterOffsets: Map<String, Double>,
        spineHrefs: List<String>,
        spineTitles: Map<String, String> = emptyMap(),
        autoPlay: Boolean = true
    ) {
        if (currentBook?.id == bookId && player != null && player?.playbackState != androidx.media3.common.Player.STATE_IDLE && clipSegments.isNotEmpty()) {
            if (syncConfirmation != null || System.currentTimeMillis() - lastSyncCheckTime < 10000) {
                isLoading = false
                return
            }
            android.util.Log.d("ReadAloudAudioVM", "Book $bookId already loaded. Checking for external progress updates...")
            lastSyncCheckTime = System.currentTimeMillis()
            viewModelScope.launch(Dispatchers.IO) {
                val progressStr = repository.getBookProgress(bookId).first()
                val progress = com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(progressStr)
                
                try {
                    val serverPos = AppContainer.apiClientManager.getApi().getPosition(bookId)
                    if (serverPos != null) {
                        val serverProgress = com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromPosition(serverPos)
                        val localLastUpdated = progress?.lastUpdated ?: 0L
                        
                        if (serverProgress.lastUpdated > localLastUpdated) {
                            if (duration > 0) {
                            val serverPercent = (serverProgress.getOverallProgress() * 100).coerceIn(0f, 100f)
                            
                            val localUnified = UnifiedProgress(
                                chapterIndex = currentChapterIndex,
                                elementId = currentElementId,
                                audioTimestampMs = currentPosition,
                                scrollPercent = 0f,
                                lastUpdated = progress?.lastUpdated ?: 0L,
                                totalChapters = loadedSpineHrefs.size.coerceAtLeast(1),
                                totalDurationMs = duration
                            )
                            val localPercent = (localUnified.getOverallProgress() * 100).coerceIn(0f, 100f)
                            
                            if (kotlin.math.abs(serverPercent - localPercent) > 5f) {
                                android.util.Log.d("ReadAloudAudioVM", "Server progress is newer and significantly different. Prompting.")
                                syncConfirmation = SyncConfirmation(
                                    newPositionMs = serverProgress.audioTimestampMs,
                                    progressPercent = serverPercent.coerceIn(0f, 100f),
                                    localProgressPercent = localPercent.coerceIn(0f, 100f),
                                    source = "Storyteller Server"
                                )
                            }
 else {
                                    android.util.Log.d("ReadAloudAudioVM", "Server progress is newer but minor. Auto-syncing.")
                                    seekTo(serverProgress.audioTimestampMs)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ReadAloudAudioVM", "Failed to check server progress (offline?): ${e.message}")
                }
                isLoading = false
            }
            return
        }

        loadJob?.cancel()
        // Switching to a genuinely different book: fully stop the previous book's playback
        // and force a final, atomically-captured progress save BEFORE touching any state for
        // the new book. A bare pause() left the old ExoPlayer media items/position intact and
        // relied on the periodic 5s autosave, which could be stale by up to 5s or race this
        // very reset. saveBookProgress() reads currentBook/currentPosition/etc synchronously,
        // so calling it here - before any of those fields are reset - guarantees book A's last
        // known position is persisted before we ever start loading book B.
        if (currentBook != null && currentBook?.id != bookId) {
            saveBookProgress()
            player?.pause()
            player?.stop()
            player?.clearMediaItems()
        }
        isPlaying = false
        currentBook = null
        currentPosition = 0L
        duration = 0L
        chapters = emptyList()
        currentChapterIndex = -1
        currentElementId = null
        syncConfirmation = null
        error = null
        clipSegments.clear()
        extractedAudioFiles.clear()
        loadedSpineHrefs = emptyList()
        audioChapterOffsets = emptyMap()
        sleepTimerJob?.cancel()
        isWaitingForChapterEnd = false
        sleepTimerRemaining = 0L
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            isLoading = true
            
            try {
                val apiManager = AppContainer.apiClientManager
                val bookRepo = com.pekempy.ReadAloudbooks.data.db.BookRepository(AppContainer.context, repository)
                
                val book = try {
                    val apiBook = apiManager.getApi().getBookDetails(bookId)
                    
                    val apiSeries = apiBook.series?.firstOrNull()
                    val apiCollection = apiBook.collections?.firstOrNull()
                    
                    Book(
                        id = apiBook.uuid,
                        title = apiBook.title,
                        author = apiBook.authors.joinToString(", ") { it.name },
                        narrator = apiBook.narrators?.joinToString(", ") { it.name },
                        coverUrl = apiManager.getCoverUrl(apiBook.uuid),
                        audiobookCoverUrl = apiManager.getAudiobookCoverUrl(apiBook.uuid),
                        ebookCoverUrl = apiManager.getEbookCoverUrl(apiBook.uuid),
                        description = apiBook.description,
                        series = apiSeries?.name ?: apiCollection?.name,
                        seriesIndex = apiBook.series?.firstNotNullOfOrNull { it.seriesIndex }
                            ?: apiBook.collections?.firstNotNullOfOrNull { it.seriesIndex }
                    )
                } catch (e: Exception) {
                    android.util.Log.w("ReadAloudAudioVM", "Failed to get book details from API, trying local: ${e.message}")
                    bookRepo.getBook(bookId) ?: throw Exception("Book details not found locally or on server.")
                }
                
                withContext(Dispatchers.Main) {
                    currentBook = book
                }
                // Extract dominant color from book cover
                viewModelScope.launch {
                    book.coverUrl?.let { coverUrl ->
                        val color = ColorExtractor.extractDominantColor(coverUrl, appContext!!)
                        if (color != null && ColorExtractor.isColorUsable(color)) {
                            repository.updateBookThemeColor(color)
                        }
                    }
                }
                repository.saveLastActiveBook(bookId, "readaloud")
                book.series?.let { repository.unignoreSeries(it) }
                
                val bookDir = DownloadUtils.getBookDir(filesDir!!, book)
                val baseFileName = DownloadUtils.getBaseFileName(book)
                val epubFile = File(bookDir, "$baseFileName (readaloud).epub")
                
                if (!epubFile.exists()) {
                    throw Exception("Read-aloud EPUB not found on disk")
                }
                
                currentZipFile = ZipFile(epubFile)
                
                val localExtractedFiles = mutableMapOf<String, File>()
                extractAudioFiles(smilData, bookId, localExtractedFiles)
                
                val localClipSegments = mutableListOf<ClipSegment>()
                val localChapterOffsets = mutableMapOf<String, Long>()
                createClippedSegments(smilData, spineHrefs, localExtractedFiles, localClipSegments, localChapterOffsets)
                
                val calculatedDuration = localClipSegments.sumOf { it.clipEndMs - it.clipBeginMs }
                android.util.Log.i("ReadAloudAudioVM", "TOTAL BOOK DURATION: ${FormatUtils.formatTime(calculatedDuration)} ($calculatedDuration ms)")
                android.util.Log.i("ReadAloudAudioVM", "TOTAL BOOK DURATION: ${FormatUtils.formatTime(calculatedDuration)} ($calculatedDuration ms)")
                
                val chaptersFromXml = parseChaptersXml(currentZipFile!!, calculatedDuration)
                val localChaptersList = if (chaptersFromXml != null && chaptersFromXml.isNotEmpty()) {
                    android.util.Log.i("ReadAloudAudioVM", "Using ${chaptersFromXml.size} chapters from misc/chapters.xml")
                    
                    // SORCERY: Align XML chapters with the skipped-audio timeline
                    val rawChapters = chaptersFromXml.toMutableList()
                    val firstChapter = rawChapters.firstOrNull()
                    if (firstChapter != null && firstChapter.title.contains("Credits", ignoreCase = true)) {
                        val m4bOffset = firstChapter.startOffset + firstChapter.duration
                        android.util.Log.i("ReadAloudAudioVM", "Aligning: Removing '${firstChapter.title}' and shifting M4B by ${m4bOffset}ms")
                        rawChapters.removeAt(0)
                        rawChapters.map { ch ->
                            ch.copy(startOffset = Math.max(0, ch.startOffset - m4bOffset))
                        }
                    } else {
                        rawChapters
                    }
                } else {
                    android.util.Log.i("ReadAloudAudioVM", "Fallback: Using EPUB spine for chapters")
                    createChaptersList(localChapterOffsets, spineHrefs, spineTitles, calculatedDuration)
                }
                
                val mediaMetadataBuilder = MediaMetadata.Builder()
                    .setTitle(book.title)
                    .setArtist(book.author)
                    .setSubtitle(book.narrator)
                
                val coverFile = filesDir?.let { DownloadUtils.getCoverFile(it, book) }
                val artworkUri = if (coverFile?.exists() == true) {
                    Uri.fromFile(coverFile)
                } else {
                    val coverUrl = book.audiobookCoverUrl ?: book.coverUrl
                    if (!coverUrl.isNullOrEmpty()) {
                        try {
                            Uri.parse(coverUrl)
                        } catch (e: Exception) {
                            android.util.Log.w("ReadAloudAudioVM", "Failed to parse cover URL: $coverUrl")
                            null
                        }
                    } else null
                }
                
                if (artworkUri != null) {
                    mediaMetadataBuilder.setArtworkUri(artworkUri)
                }
                
                val mediaMetadata = mediaMetadataBuilder.build()
                
                android.util.Log.d("ReadAloudAudioVM", "Building media items from ${localClipSegments.size} clips")
                
                val mediaItems = localClipSegments.map { clip ->
                    val chapter = localChaptersList.findLast { it.startOffset <= clip.cumulativeStartMs }
                    val extras = android.os.Bundle().apply {
                        putString("bookId", bookId)
                        putLong("globalDurationMs", calculatedDuration)
                        putLong("cumulativeStartMs", clip.cumulativeStartMs)
                        putBoolean("isAudiobookMode", true)
                    }
                    val itemMetadata = mediaMetadataBuilder
                        .setTitle(book.title)
                        .setSubtitle(chapter?.title ?: book.author)
                        .setExtras(extras)
                        .build()

                    MediaItem.Builder()
                        .setUri(Uri.fromFile(clip.audioFile))
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(clip.clipBeginMs)
                                .setEndPositionMs(clip.clipEndMs)
                                .build()
                        )
                        .setMediaMetadata(itemMetadata)
                        .build()
                }
                
                android.util.Log.d("ReadAloudAudioVM", "Built ${mediaItems.size} media items, setting to player...")
                
                val playerReady = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                    while (player == null) {
                        delay(50)
                    }
                    true
                } ?: false
                
                if (!playerReady || player == null) {
                    throw Exception("Timed out waiting for audio service connection")
                }
                
                
                val perBookSpeed = repository.getBookPlaybackSpeed(bookId).first()
                if (perBookSpeed != null) {
                    withContext(Dispatchers.Main) {
                        setSpeed(perBookSpeed)
                    }
                } else {
                    val settings = repository.userSettings.first()
                    withContext(Dispatchers.Main) {
                        setSpeed(settings.playbackSpeed)
                    }
                }
                
                withContext(Dispatchers.Main) {
                    clipSegments.clear()
                    clipSegments.addAll(localClipSegments)
                    extractedAudioFiles.clear()
                    extractedAudioFiles.putAll(localExtractedFiles)
                    hrefToAudioOffset.clear()
                    hrefToAudioOffset.putAll(localChapterOffsets)
                    audioChapterOffsets = localChapterOffsets.mapValues { it.value / 1000.0 }
                    chapters = localChaptersList
                    duration = calculatedDuration
                    loadedSpineHrefs = spineHrefs
                    
                    val p = player
                    val isAlreadyPlayingUs = if (p != null && p.mediaItemCount > 0) {
                        val currentItem = p.getMediaItemAt(0)
                        val playingBookId = currentItem.mediaMetadata.extras?.getString("bookId")
                        playingBookId == bookId && p.playbackState != Player.STATE_IDLE
                    } else false

                    if (!isAlreadyPlayingUs) {
                        android.util.Log.d("ReadAloudAudioVM", "Player not playing this book ($bookId). Setting media items...")
                        player?.setMediaItems(mediaItems)
                        player?.prepare()
                        
                        loadProgress(bookId)
                    } else {
                        android.util.Log.i("ReadAloudAudioVM", "RE-ADOPTING active session for book $bookId")
                        p?.let { player ->
                            val index = player.currentMediaItemIndex
                            val posInClip = player.currentPosition
                            if (index >= 0 && index < clipSegments.size) {
                                val clip = clipSegments[index]
                                currentPosition = clip.cumulativeStartMs + posInClip
                                currentChapterIndex = clip.chapterIndex
                                currentElementId = clip.elementId
                                android.util.Log.d("ReadAloudAudioVM", "Synced from player: chap=$currentChapterIndex, pos=$currentPosition, el=$currentElementId")
                            }
                        }
                        loadProgress(bookId, skipSeek = true)
                    }

                    if (autoPlay && player?.isPlaying == false) {
                        player?.play()
                        android.util.Log.d("ReadAloudAudioVM", "Auto-starting playback")
                    }
                }
                
                
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    e.printStackTrace()
                    error = "Error: ${e.message ?: e.javaClass.simpleName}"
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isLoading = false
                }
            }
        }
    }

    fun restoreBook(bookId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val apiManager = AppContainer.apiClientManager
                val bookRepo = com.pekempy.ReadAloudbooks.data.db.BookRepository(AppContainer.context, repository)
                val book = try {
                    val apiBook = apiManager.getApi().getBookDetails(bookId)
                    
                    val apiSeries = apiBook.series?.firstOrNull()
                    val apiCollection = apiBook.collections?.firstOrNull()
                    
                    Book(
                        id = apiBook.uuid,
                        title = apiBook.title,
                        author = apiBook.authors.joinToString(", ") { it.name },
                        narrator = apiBook.narrators?.joinToString(", ") { it.name },
                        coverUrl = apiManager.getCoverUrl(apiBook.uuid),
                        audiobookCoverUrl = apiManager.getAudiobookCoverUrl(apiBook.uuid),
                        ebookCoverUrl = apiManager.getEbookCoverUrl(apiBook.uuid),
                        description = apiBook.description,
                        series = apiSeries?.name ?: apiCollection?.name,
                        seriesIndex = apiBook.series?.firstNotNullOfOrNull { it.seriesIndex }
                            ?: apiBook.collections?.firstNotNullOfOrNull { it.seriesIndex }
                    )
                } catch (e: Exception) {
                    android.util.Log.w("ReadAloudAudioVM", "Failed to restore book details from API, trying local: ${e.message}")
                    bookRepo.getBook(bookId) ?: throw Exception("Book details not found locally or on server.")
                }
                
                val progressStr = repository.getBookProgress(bookId).first()
                val progress = com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(progressStr)
                
                withContext(Dispatchers.Main) {
                     currentBook = book
                     if (progress != null) {
                         currentPosition = progress.audioTimestampMs
                         duration = progress.totalDurationMs
                         currentChapterIndex = progress.chapterIndex
                         currentElementId = progress.elementId
                     }
                     isLoading = false
                }
                // Extract dominant color from book cover
                book.coverUrl?.let { coverUrl ->
                    val color = ColorExtractor.extractDominantColor(coverUrl, appContext!!)
                    if (color != null && ColorExtractor.isColorUsable(color)) {
                        repository.updateBookThemeColor(color)
                    }
                }
            } catch (e: Exception) {}
        }
    }

    private suspend fun extractAudioFiles(
        smilData: Map<String, List<com.pekempy.ReadAloudbooks.ui.reader.ReaderViewModel.SyncSegment>>,
        bookId: String,
        outputMap: MutableMap<String, File>
    ) {
        val zip = currentZipFile ?: return
        
        val tempDir = File(appContext!!.cacheDir, "readaloud_audio/$bookId")
        if (!tempDir.exists()) {
            tempDir.mkdirs()
        }
        
        val uniqueAudioSources = mutableSetOf<String>()
        smilData.values.forEach { segments ->
            segments.forEach { segment ->
                uniqueAudioSources.add(segment.audioSrc)
            }
        }
        
        android.util.Log.d("ReadAloudAudioVM", "Found ${uniqueAudioSources.size} unique audio files to extract")
        
        // Each audio clip lives in its own zip entry with no cross-entry dependency, so extract
        // them concurrently instead of one-at-a-time: on a typical readaloud book (15-20 clips at
        // ~100-150ms each to locate+copy) this turns ~2+ seconds of sequential IO into the time
        // of the single slowest extraction.
        coroutineScope {
            uniqueAudioSources.map { audioSrc ->
                async(Dispatchers.IO) {
                    val filename = audioSrc.substringAfterLast("/")

                    android.util.Log.d("ReadAloudAudioVM", "Searching for audio: $audioSrc (filename: $filename)")

                    val possiblePaths = listOf(
                        audioSrc.removePrefix("../"),
                        "OEBPS/${audioSrc.removePrefix("../")}",
                        "Audio/$filename",
                        "OEBPS/Audio/$filename",
                        audioSrc
                    )

                    var entry: java.util.zip.ZipEntry? = null
                    var foundPath: String? = null

                    for (path in possiblePaths) {
                        entry = zip.getEntry(path)
                        if (entry != null) {
                            foundPath = path
                            break
                        }
                    }

                    if (entry == null) {
                        val allEntries = zip.entries()
                        while (allEntries.hasMoreElements()) {
                            val next = allEntries.nextElement()
                            if (next.name.endsWith("/$filename") || next.name == filename) {
                                entry = next
                                foundPath = next.name
                                break
                            }
                        }
                    }

                    if (entry == null) {
                        android.util.Log.e("ReadAloudAudioVM", "Audio file NOT FOUND: $audioSrc")
                        return@async
                    }

                    android.util.Log.d("ReadAloudAudioVM", "Found audio at: $foundPath")

                    val safeName = audioSrc.replace("/", "_").replace("\\", "_").removePrefix(".._")
                    val tempFile = File(tempDir, safeName)

                    if (tempFile.exists() && tempFile.length() > 0) {
                        android.util.Log.d("ReadAloudAudioVM", "Using existing file: $audioSrc")
                        synchronized(outputMap) { outputMap[audioSrc] = tempFile }
                        return@async
                    }

                    zip.getInputStream(entry).use { input ->
                        tempFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }

                    synchronized(outputMap) { outputMap[audioSrc] = tempFile }
                    android.util.Log.d("ReadAloudAudioVM", "Extracted: $audioSrc → ${tempFile.name} (${tempFile.length()} bytes)")
                }
            }.awaitAll()
        }
        
        android.util.Log.d("ReadAloudAudioVM", "Extracted ${outputMap.size} audio files")
    }
    
    private fun getAudioFileDuration(file: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val time = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            time?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            android.util.Log.e("ReadAloudAudioVM", "Error getting audio file duration", e)
            0L
        } finally {
            retriever.release()
        }
    }

    private fun createClippedSegments(
        smilData: Map<String, List<com.pekempy.ReadAloudbooks.ui.reader.ReaderViewModel.SyncSegment>>,
        spineHrefs: List<String>,
        localExtractedFiles: Map<String, File>,
        outputSegments: MutableList<ClipSegment>,
        outputOffsets: MutableMap<String, Long>
    ) {
        var cumulativeOffset = 0L
        
        spineHrefs.forEach { href ->
            outputOffsets[href!!] = cumulativeOffset
            
            val segments = smilData[href] ?: return@forEach
            
            // SORCERY: Skip credits segments from audio timeline
            val isCredits = href.contains("credits", ignoreCase = true)
            if (isCredits) {
                android.util.Log.i("ReadAloudAudioVM", "Skipping credits segment: $href")
                return@forEach
            }
            
            var currentClip: ClipSegment? = null

            segments.forEach { segment ->
                val audioFile = localExtractedFiles[segment.audioSrc] ?: return@forEach
                if (!audioFile.exists()) return@forEach

                val clipBeginMs = (segment.clipBegin * 1000).toLong()
                val clipEndMs   = (segment.clipEnd   * 1000).toLong()
                val durationMs  = clipEndMs - clipBeginMs
                if (durationMs <= 0) return@forEach

                if (currentClip != null && currentClip!!.audioSrc == segment.audioSrc) {
                    // Same audio file — add text-sync sub-segment relative to the clip's
                    // own start (clipBeginMs is absolute within the file; subtract the
                    // clip's start so relativeStartMs is 0-based, matching ExoPlayer's
                    // currentPosition which also starts at 0 within each clipped item).
                    currentClip!!.subSegments.add(
                        SubSegment(segment.id, clipBeginMs - currentClip!!.clipBeginMs, durationMs)
                    )
                } else {
                    // New audio file for this spine item. Use the actual SMIL-defined
                    // range (min clipBegin .. max clipEnd across all segments for this src)
                    // instead of always spanning 0 .. fileDuration. Adjacent spine items
                    // that share one audio file (Storyteller packs multi-chapter batches)
                    // each play only their own slice, eliminating chapter repeats.
                    val segmentsForSrc = segments.filter { it.audioSrc == segment.audioSrc }
                    val minClipBeginMs = segmentsForSrc.minOfOrNull { (it.clipBegin * 1000).toLong() } ?: clipBeginMs
                    val maxClipEndMs   = segmentsForSrc.maxOfOrNull { (it.clipEnd   * 1000).toLong() } ?: clipEndMs
                    val clipSpan = maxClipEndMs - minClipBeginMs
                    if (clipSpan <= 0) return@forEach

                    currentClip = ClipSegment(
                        elementId         = segment.id,
                        audioSrc          = segment.audioSrc,
                        audioFile         = audioFile,
                        clipBeginMs       = minClipBeginMs,
                        clipEndMs         = maxClipEndMs,
                        cumulativeStartMs = cumulativeOffset,
                        chapterIndex      = spineHrefs.indexOf(href)
                    ).apply {
                        subSegments.add(SubSegment(segment.id, clipBeginMs - minClipBeginMs, durationMs))
                    }
                    outputSegments.add(currentClip!!)
                    cumulativeOffset += clipSpan  // actual slice duration, not full-file duration
                }
            }
        }
    }
    
    private val hrefToAudioOffset = mutableMapOf<String, Long>()
    
    private fun createChaptersList(
        chapterOffsets: Map<String, Long>, 
        spineHrefs: List<String>, 
        spineTitles: Map<String, String>,
        totalDuration: Long
    ): List<Chapter> {
        val chapterList = mutableListOf<Chapter>()
        
        val sortedChapters = chapterOffsets.entries.sortedBy { it.value }
        sortedChapters.forEachIndexed { index, entry ->
            val startMs = entry.value
            val nextStartMs = if (index + 1 < sortedChapters.size) {
                sortedChapters[index + 1].value
            } else {
                totalDuration
            }
            val durationMs = nextStartMs - startMs
            
            val chapterTitle = spineTitles[entry.key]?.takeIf { it.isNotBlank() }
                ?: com.pekempy.ReadAloudbooks.util.StringUtils.formatChapterTitle(entry.key.substringAfterLast("/").substringBeforeLast("."), chapterList.size)
            
            chapterList.add(Chapter(chapterTitle, startMs, durationMs))
        }
        return chapterList
    }
        
    private fun parseChaptersXml(zipFile: ZipFile, totalDurationMs: Long): List<Chapter>? {
        return try {
            var entry = zipFile.getEntry("misc/chapters.xml") 
                ?: zipFile.getEntry("OEBPS/misc/chapters.xml")
                
            if (entry == null) {
                val entries = zipFile.entries()
                while (entries.hasMoreElements()) {
                    val next = entries.nextElement()
                    if (!next.isDirectory && next.name.endsWith("chapters.xml", ignoreCase = true)) {
                        entry = next
                        break
                    }
                }
            }
            
            if (entry == null) {
                android.util.Log.w("ReadAloudAudioVM", "parseChaptersXml: entry is null! chapters.xml not found in EPUB.")
                return null
            }
                
            val inputStream = java.io.BufferedInputStream(zipFile.getInputStream(entry))
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(inputStream, null)

            val chaptersList = mutableListOf<Chapter>()
            var eventType = parser.eventType
            android.util.Log.d("ReadAloudAudioVM", "parseChaptersXml: Starting parse. Initial eventType=$eventType")
            
            while (eventType != XmlPullParser.END_DOCUMENT) {
                val tagName = try { parser.name } catch (e: Exception) { null }
                
                if (eventType == XmlPullParser.START_TAG) {
                    android.util.Log.d("ReadAloudAudioVM", "parseChaptersXml: Found tag <$tagName>")
                    if (tagName.equals("chapter", ignoreCase = true)) {
                        var title: String? = null
                        var startMs: Long? = null
                        var endMs: Long? = null
                        
                        // Try direct access first
                        title = parser.getAttributeValue(null, "title")
                        startMs = parser.getAttributeValue(null, "start_ms")?.toLongOrNull()
                        endMs = parser.getAttributeValue(null, "end_ms")?.toLongOrNull()
                        
                        // If direct access failed, iterate attributes (fallback for weird namespace issues)
                        if (title == null || startMs == null || endMs == null) {
                            for (i in 0 until parser.attributeCount) {
                                when (parser.getAttributeName(i).lowercase()) {
                                    "title" -> title = title ?: parser.getAttributeValue(i)
                                    "start_ms" -> startMs = startMs ?: parser.getAttributeValue(i).toLongOrNull()
                                    "end_ms" -> endMs = endMs ?: parser.getAttributeValue(i).toLongOrNull()
                                }
                            }
                        }
                        
                        val finalTitle = title ?: "Chapter"
                        val finalStartMs = startMs ?: 0L
                        val finalEndMs = endMs ?: 0L
                        val duration = finalEndMs - finalStartMs
                        
                        if (duration > 0 || finalStartMs == 0L) {
                            chaptersList.add(Chapter(finalTitle, finalStartMs, Math.max(0, duration)))
                        }
                    }
                }
                eventType = parser.next()
            }
            android.util.Log.d("ReadAloudAudioVM", "parseChaptersXml: Finished. Found ${chaptersList.size} chapters.")
            inputStream.close()
            if (chaptersList.isEmpty()) {
                android.util.Log.w("ReadAloudAudioVM", "parseChaptersXml: chaptersList is empty!")
                return null
            }
            
            chaptersList.sortBy { it.startOffset }
            
            // SORCERY: If the first chapter is "Opening Credits", we'll want to shift later.
            // For now, just return the list as is.
            
            for (i in 0 until chaptersList.size) {
                if (chaptersList[i].duration <= 0) {
                    val nextStart = if (i + 1 < chaptersList.size) chaptersList[i+1].startOffset else totalDurationMs
                    val fixedChapter = chaptersList[i].copy(duration = Math.max(0, nextStart - chaptersList[i].startOffset))
                    chaptersList[i] = fixedChapter
                }
            }
            
            chaptersList
        } catch (e: Exception) {
            android.util.Log.e("ReadAloudAudioVM", "Failed to parse chapters.xml", e)
            null
        }
    }
    
    private suspend fun loadProgress(bookId: String, skipSeek: Boolean = false) {
        val progressStr = repository.getBookProgress(bookId).first()
        val localProgress = UnifiedProgress.fromString(progressStr)
        var finalProgressToUse = localProgress
        
            try {
                val serverPos = AppContainer.apiClientManager.getApi().getPosition(bookId)
                lastSyncCheckTime = System.currentTimeMillis()
                if (serverPos != null) {
                    val serverProgress = UnifiedProgress.fromPosition(serverPos, chapters.size)
                    val localLastUpdated = localProgress?.lastUpdated ?: 0L
                    
                    if (serverProgress.lastUpdated > localLastUpdated) {
                        if (duration > 0) {
                            val serverPercent = (serverProgress.getOverallProgress() * 100).coerceIn(0f, 100f)
                            
                            val localUnified = UnifiedProgress(
                                chapterIndex = localProgress?.chapterIndex ?: 0,
                                elementId = localProgress?.elementId,
                                audioTimestampMs = localProgress?.audioTimestampMs ?: 0L,
                                scrollPercent = localProgress?.scrollPercent ?: 0f,
                                lastUpdated = localProgress?.lastUpdated ?: 0L,
                                totalChapters = chapters.size.coerceAtLeast(1),
                                totalDurationMs = duration
                            )
                            val localPercent = (localUnified.getOverallProgress() * 100).coerceIn(0f, 100f)
                            
                            if (kotlin.math.abs(serverPercent - localPercent) > 5f) {
                                withContext(Dispatchers.Main) {
                                    syncConfirmation = SyncConfirmation(
                                        newPositionMs = serverProgress.audioTimestampMs,
                                        progressPercent = serverPercent.coerceIn(0f, 100f),
                                        localProgressPercent = localPercent.coerceIn(0f, 100f),
                                        source = "Storyteller Server"
                                    )
                                }
                            }
 else {
                                finalProgressToUse = serverProgress
                            }
                        } else {
                            finalProgressToUse = serverProgress
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("ReadAloudAudioVM", "Failed to fetch server progress early (offline?): ${e.message}")
            }
        
        finalProgressToUse?.let {
            if (skipSeek) return@let
            val audioMs = it.audioTimestampMs
            
            if (audioMs > 0) {
                val validMs = audioMs.coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE)
                android.util.Log.d("ReadAloudAudioVM", "Will seek to progress: $validMs ms")
                withContext(Dispatchers.Main) {
                    currentPosition = validMs
                    if (player?.playbackState == androidx.media3.common.Player.STATE_READY) {
                        // Player became READY before loadProgress finished (network round-trip
                        // race): the STATE_READY callback already fired with pendingSeekPosition==null
                        // so seek directly now. Without this the audio plays from the start
                        // while the UI progress bar correctly shows the saved position.
                        seekTo(validMs)
                    } else {
                        pendingSeekPosition = validMs
                    }
                }
            } else {
                val chapterIndex = it.chapterIndex
                val scrollPercent = it.scrollPercent
                if (chapterIndex in chapters.indices) {
                    val chapter = chapters[chapterIndex]
                    val offset = (chapter.duration * scrollPercent).toLong()
                    val resMs = (chapter.startOffset + offset).coerceIn(0L, duration)
                    withContext(Dispatchers.Main) {
                        currentPosition = resMs
                        if (player?.playbackState == androidx.media3.common.Player.STATE_READY) {
                            seekTo(resMs)
                        } else {
                            pendingSeekPosition = resMs
                        }
                    }
                }
            }
        }
    }

    fun setSpeed(speed: Float) {
        playbackSpeed = speed
        player?.setPlaybackSpeed(speed)
        viewModelScope.launch {
            val bookId = currentBook?.id ?: return@launch
            repository.saveBookPlaybackSpeed(bookId, speed)
        }
    }

    fun skipToChapter(index: Int) {
        if (index in chapters.indices) {
            seekTo(chapters[index].startOffset)
        }
    }

    fun togglePlayPause() {
        if (isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun play() {
        player?.play()
    }

    fun pause() {
        player?.pause()
        saveBookProgress()
        endSession()
    }
    
    fun seekToElement(elementId: String) {
        var foundPosition: Long? = null
        var foundClipIndex: Int? = null
        var foundRelativeMs: Long? = null
        
        for ((index, clip) in clipSegments.withIndex()) {
            val sub = clip.subSegments.find { it.elementId == elementId }
            if (sub != null) {
                foundPosition = clip.cumulativeStartMs + sub.relativeStartMs
                foundClipIndex = index
                foundRelativeMs = sub.relativeStartMs
                break
            }
            
            if (clip.elementId == elementId) {
                foundPosition = clip.cumulativeStartMs
                foundClipIndex = index
                foundRelativeMs = 0L
                break
            }
        }
        
        if (foundPosition != null && foundClipIndex != null && foundRelativeMs != null) {
            android.util.Log.d("ReadAloudAudioVM", "Seeking to element $elementId at clip[$foundClipIndex] + ${foundRelativeMs}ms = $foundPosition ms total")
            
            player?.let { p ->
                if (foundClipIndex < p.mediaItemCount) {
                    p.seekTo(foundClipIndex, foundRelativeMs)
                    
                    currentPosition = foundPosition
                    currentElementId = elementId
                } else {
                    android.util.Log.w("ReadAloudAudioVM", "Clip index $foundClipIndex out of bounds (mediaItemCount=${p.mediaItemCount})")
                }
            }
        } else {
            android.util.Log.w("ReadAloudAudioVM", "Element $elementId not found in timeline")
        }
    }

    fun seekTo(positionMs: Long) {
        val player = player ?: return
        
        val validPosition = positionMs.coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE)
        
        if (validPosition != positionMs) {
            android.util.Log.w("ReadAloudAudioVM", "Clamped seek position from $positionMs to $validPosition (duration: $duration)")
        }
        
        val clipIndex = clipSegments.indexOfFirst { clip ->
            val clipDur = clip.clipEndMs - clip.clipBeginMs
            validPosition >= clip.cumulativeStartMs && 
            validPosition < clip.cumulativeStartMs + clipDur
        }
        
        if (clipIndex >= 0) {
            val clip = clipSegments[clipIndex]
            val offsetInClip = validPosition - clip.cumulativeStartMs
            
            android.util.Log.d("ReadAloudAudioVM", "Seeking to book position $validPosition ms -> Clip #$clipIndex at $offsetInClip ms")
            
            player.seekTo(clipIndex, offsetInClip)
            currentPosition = validPosition
            currentChapterIndex = clip.chapterIndex
            val subMatch = clip.subSegments
                .filter { offsetInClip >= it.relativeStartMs }
                .maxByOrNull { it.relativeStartMs }
            currentElementId = subMatch?.elementId ?: clip.elementId
        } else if (validPosition <= 0) {
            player.seekTo(0, 0)
            currentPosition = 0
        } else if (validPosition >= duration) {
            if (clipSegments.isNotEmpty()) {
                val lastIdx = clipSegments.size - 1
                val lastClip = clipSegments[lastIdx]
                player.seekTo(lastIdx, lastClip.clipEndMs - lastClip.clipBeginMs - 1)
            }
        }
    }

    fun rewind10s() {
        val newPos = (currentPosition - 10000).coerceAtLeast(0)
        seekTo(newPos)
    }

    fun forward30s() {
        val newPos = (currentPosition + 30000).coerceAtMost(duration)
        seekTo(newPos)
    }

    private fun startProgressUpdate() {
        progressJob?.cancel()
        progressJob = viewModelScope.launch {
            while (isActive) {
                try {
                    player?.let { p ->
                        val index = p.currentMediaItemIndex
                        val posInClip = p.currentPosition
                        
                        val currentSegments = clipSegments.toList()
                        if (index >= 0 && index < currentSegments.size) {
                            val clip = currentSegments[index]
                            currentPosition = clip.cumulativeStartMs + posInClip
                            currentChapterIndex = clip.chapterIndex
                            
                            val subMatch = clip.subSegments
                                .filter { posInClip >= it.relativeStartMs }
                                .maxByOrNull { it.relativeStartMs }  
                            
                            if (currentElementId != (subMatch?.elementId ?: clip.elementId)) {
                                currentElementId = subMatch?.elementId ?: clip.elementId
                                android.util.Log.d("ReadAloudAudioVM", "Element changed: $currentElementId at $currentPosition ms")
                            }
                        }
                    }
                    

                    
                    if (isPlaying) {
                        val now = System.currentTimeMillis()
                        if (now - lastSaveTime > 5000) { 
                            saveBookProgress()
                            lastSaveTime = now
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    android.util.Log.e("ReadAloudAudioVM", "Error in progress update loop", e)
                }
                delay(100)
            }
        }
    }

    fun applyDefaultSleepTimer() {
        viewModelScope.launch {
            val settings = repository.userSettings.first()
            sleepTimerFinishChapter = settings.sleepTimerFinishChapter
            if (settings.sleepTimerMinutes > 0) {
                setSleepTimer(settings.sleepTimerMinutes)
            }
        }
    }
    
    fun toggleSleepTimerFinishChapter() {
        sleepTimerFinishChapter = !sleepTimerFinishChapter
        viewModelScope.launch {
            repository.updateSleepTimerFinishChapter(sleepTimerFinishChapter)
        }
    }

    var isWaitingForChapterEnd by mutableStateOf(false)
    
    fun setSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        isWaitingForChapterEnd = false
        if (minutes <= 0) {
            sleepTimerRemaining = 0L
            return
        }
        sleepTimerRemaining = minutes * 60 * 1000L
        
        sleepTimerJob = viewModelScope.launch {
            while (sleepTimerRemaining > 0) {
                delay(1000)
                if (isPlaying) {
                    sleepTimerRemaining -= 1000
                    if (sleepTimerRemaining <= 0) {
                        if (sleepTimerFinishChapter) {
                            android.util.Log.d("ReadAloudAudioVM", "Sleep timer expired, waiting for end of chapter...")
                            isWaitingForChapterEnd = true
                            val startingChapter = currentChapterIndex
                            while (isPlaying && currentChapterIndex == startingChapter && currentPosition < duration - 2000) {
                                delay(1000)
                            }
                        }
                        player?.pause()
                        sleepTimerRemaining = 0
                        isWaitingForChapterEnd = false
                    }
                }
            }
        }
    }

    fun confirmSync() {
        syncConfirmation?.let {
            seekTo(it.newPositionMs)
            syncConfirmation = null
        }
    }

    fun dismissSync() {
        syncConfirmation = null
        saveBookProgress()
    }

    internal fun saveBookProgress() {
        // Capture every field this record depends on synchronously, in the caller's stack
        // frame, BEFORE launching. If we instead read currentChapterIndex/chapters/
        // currentElementId/loadedSpineHrefs from inside the launched coroutine, a book switch
        // (loadBook() resetting/repopulating that same state for a *different* book) can land
        // in the gap before this coroutine actually runs, producing a torn snapshot: book A's
        // bookId/position saved together with book B's chapter/href. That corrupted the other
        // book's saved progress. Reading everything up front makes this call atomic with
        // respect to any later loadBook() reset.
        val bookId = currentBook?.id ?: ""
        val pos = currentPosition
        val dur = duration
        if (bookId.isEmpty() || dur <= 0) return
        val chIdx = currentChapterIndex
        val chList = chapters
        val elemId = currentElementId
        val spineHrefsSnapshot = loadedSpineHrefs

        val currentCh = chList.getOrNull(chIdx)
        val chapterProgress = if (currentCh != null && currentCh.duration > 0) {
            (pos - currentCh.startOffset).toFloat() / currentCh.duration
        } else 0f

        val chIdxToUse = chIdx.coerceAtLeast(0)
        val href = spineHrefsSnapshot.getOrNull(chIdxToUse) ?: "chapter_$chIdxToUse"

        viewModelScope.launch {

            val progress = com.pekempy.ReadAloudbooks.data.UnifiedProgress(
                chapterIndex = chIdxToUse,
                elementId = elemId,
                audioTimestampMs = pos,
                scrollPercent = chapterProgress,
                lastUpdated = System.currentTimeMillis(),
                totalChapters = chList.size.coerceAtLeast(1),
                totalDurationMs = dur,
                href = href,
                mediaType = "application/xhtml+xml"
            )
            repository.saveBookProgress(bookId, progress.toString())
            
            try {
                val bookRepo = com.pekempy.ReadAloudbooks.data.db.BookRepository(AppContainer.context, repository)
                if (autoSyncProgress && !bookRepo.isOfflineMode) {
                    val position = progress.toPosition()
                    android.util.Log.d("ReadAloudAudioVM", "Uploading ReadAloud progress: $position")
                    AppContainer.apiClientManager.getApi().updatePosition(bookId, position)
                    android.util.Log.d("ReadAloudAudioVM", "Successfully synced ReadAloud progress to server")
                }
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 409) {
                    android.util.Log.i("ReadAloudAudioVM", "Server has newer or same ReadAloud position (409). Skipping sync.")
                } else {
                    android.util.Log.w("ReadAloudAudioVM", "Failed to sync ReadAloud progress (HTTP ${e.code()}): ${e.message}")
                }
            } catch (e: Exception) {
                android.util.Log.w("ReadAloudAudioVM", "Failed to sync ReadAloud progress: ${e.message}")
            }
        }
    }

    fun stopPlayback() {
        val bookId = currentBook?.id ?: ""
        val pos = currentPosition
        val dur = duration
        val chIdx = currentChapterIndex
        val chList = chapters
        val elemId = currentElementId
        
        if (bookId.isNotEmpty() && dur > 0) {
            saveBookProgress()
            viewModelScope.launch {
                repository.saveLastActiveBook("", "")
            }
        }

        player?.let {
            it.pause()
            it.stop()
            it.clearMediaItems()
        }
        
        currentBook = null
        currentPosition = 0
        duration = 0
        chapters = emptyList()
        currentChapterIndex = -1
        currentElementId = null
        progressJob?.cancel()
        sleepTimerJob?.cancel()
        sleepTimerRemaining = 0
        clipSegments.clear()
        
        try {
            currentZipFile?.close()
            currentZipFile = null
        } catch (e: Exception) {}
    }

    private fun startSession() {
        // Only start a new session if there's a current book, and we don't already have an active session
        if (currentBook != null && sessionStartTime == null) {
            sessionStartTime = System.currentTimeMillis()
        }
    }
    
    private fun endSession() {
        sessionStartTime?.let { startTime ->
            val endTime = System.currentTimeMillis()
            val duration = endTime - startTime
            
            // Only log sessions > 10 seconds to avoid logging short pauses
            if (duration > 10000 && currentBook != null && ::statsRepository.isInitialized) {
                viewModelScope.launch {
                    try {
                        statsRepository.insertSession(
                            ReadingSession(
                                bookId = currentBook!!.id,
                                startTime = startTime,
                                endTime = endTime,
                                durationMs = duration,
                                bookType = "readaloud"
                            )
                        )
                    } catch (e: Exception) {
                        android.util.Log.e("ReadAloudAudioVM", "Error inserting reading session", e)
                    }
                }
            }
        }
        sessionStartTime = null
    }

    override fun onCleared() {
        // Capture state before super.onCleared() cancels viewModelScope.
        // Use applicationScope so the DataStore write survives ViewModel teardown.
        val bookId = currentBook?.id ?: ""
        val pos    = currentPosition
        val dur    = duration
        if (bookId.isNotEmpty() && dur > 0) {
            val chIdx     = currentChapterIndex.coerceAtLeast(0)
            val elemId    = currentElementId
            val chList    = chapters
            val spineSnap = loadedSpineHrefs
            val href      = spineSnap.getOrNull(chIdx) ?: "chapter_$chIdx"
            val currentCh = chList.getOrNull(chIdx)
            val chProgress = if (currentCh != null && currentCh.duration > 0)
                (pos - currentCh.startOffset).toFloat() / currentCh.duration else 0f
            val progress = com.pekempy.ReadAloudbooks.data.UnifiedProgress(
                chapterIndex    = chIdx,
                elementId       = elemId,
                audioTimestampMs = pos,
                scrollPercent   = chProgress,
                lastUpdated     = System.currentTimeMillis(),
                totalChapters   = chList.size.coerceAtLeast(1),
                totalDurationMs = dur,
                href            = href,
                mediaType       = "application/xhtml+xml"
            )
            AppContainer.applicationScope.launch {
                repository.saveBookProgress(bookId, progress.toString())
                if (autoSyncProgress) {
                    try {
                        AppContainer.apiClientManager.getApi().updatePosition(bookId, progress.toPosition())
                    } catch (e: Exception) {
                        android.util.Log.w("ReadAloudAudioVM", "onCleared sync failed: ${e.message}")
                    }
                }
            }
        }
        super.onCleared()
        endSession()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        player = null
        progressJob?.cancel()
        sleepTimerJob?.cancel()
        try { currentZipFile?.close() } catch (e: Exception) { e.printStackTrace() }
    }
}

