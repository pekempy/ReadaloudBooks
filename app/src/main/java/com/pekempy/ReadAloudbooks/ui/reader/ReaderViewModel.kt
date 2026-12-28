package com.pekempy.ReadAloudbooks.ui.reader

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pekempy.ReadAloudbooks.data.UserPreferencesRepository
import com.pekempy.ReadAloudbooks.data.api.AppContainer
import com.pekempy.ReadAloudbooks.data.UnifiedProgress
import nl.siegmann.epublib.epub.EpubReader
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.File
import java.io.FileInputStream
import com.pekempy.ReadAloudbooks.data.Book
import com.pekempy.ReadAloudbooks.data.api.Position
import com.pekempy.ReadAloudbooks.data.api.Locator
import com.pekempy.ReadAloudbooks.data.api.Locations
import com.pekempy.ReadAloudbooks.util.DownloadUtils
import com.pekempy.ReadAloudbooks.util.StringUtils

class ReaderViewModel(
    private val repository: UserPreferencesRepository
) : ViewModel() {
    private var lastSyncedProgress: com.pekempy.ReadAloudbooks.data.UnifiedProgress? = null
    private var readerInitialized = false
    private val progressDebouncer = com.pekempy.ReadAloudbooks.util.Debouncer(2000L)
    
    fun markReady() {
        readerInitialized = true
    }

    data class LazyBook(
        val title: String,
        val spineHrefs: List<String>,
        val resources: Map<String, String>,
        val mediaTypes: Map<String, String>,
        val spineTitles: Map<String, String> = emptyMap()
    )

    private var currentZipFile: java.util.zip.ZipFile? = null
    internal var lazyBook: LazyBook? = null
    
    var epubTitle by mutableStateOf("")
    var currentChapterIndex by mutableIntStateOf(0)
    var totalChapters by mutableIntStateOf(0)
    var lastScrollPercent by mutableFloatStateOf(0f)
    var isLoading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)

    var settings by mutableStateOf<com.pekempy.ReadAloudbooks.data.UserSettings?>(null)
    private var currentBookId: String? = null

    init {
        // `settings` is otherwise a one-shot snapshot taken when a chapter loads; the book's
        // extracted cover accent can change after that (or while a different book is being
        // viewed elsewhere), so keep just that field live so "Book Theme" highlight colouring
        // reflects it without needing to reopen the reader.
        viewModelScope.launch {
            repository.userSettings
                .map { it.bookThemeColor }
                .distinctUntilChanged()
                .collect { color ->
                    settings = settings?.copy(bookThemeColor = color)
                }
        }
    }
    
    var showControls by mutableStateOf(false)
    var isReadAloudMode by mutableStateOf(false)

    data class SyncSegment(
        val id: String,
        val audioSrc: String,
        val clipBegin: Double,
        val clipEnd: Double
    )
    
    private fun calculateChapterDuration(segments: List<SyncSegment>?): Double {
        if (segments == null || segments.isEmpty()) return 0.0
        var totalDur = 0.0
        var currentAudioSrc = ""
        var currentEnd = 0.0
        for (seg in segments) {
            if (seg.audioSrc != currentAudioSrc) {
                if (currentAudioSrc.isNotEmpty()) {
                    totalDur += currentEnd
                }
                currentAudioSrc = seg.audioSrc
                currentEnd = seg.clipEnd
            } else {
                if (seg.clipEnd > currentEnd) {
                    currentEnd = seg.clipEnd
                }
            }
        }
        if (currentAudioSrc.isNotEmpty()) {
            totalDur += currentEnd
        }
        return totalDur
    }
    var syncData by mutableStateOf<Map<String, List<SyncSegment>>>(emptyMap())
    var chapterOffsets by mutableStateOf<Map<String, Double>>(emptyMap())
    var currentHighlightId by mutableStateOf<String?>(null)
    var syncTrigger by mutableIntStateOf(0)
    var currentAudioPos by mutableLongStateOf(0L)
    var totalDurationMs by mutableLongStateOf(0L)
    var jumpToElementRequest = mutableStateOf<String?>(null)
    
    data class SyncConfirmation(
        val newChapterIndex: Int,
        val newScrollPercent: Float,
        val newAudioMs: Long?,
        val newElementId: String?,
        val progressPercent: Float,
        val localProgressPercent: Float,
        val source: String
    )
    var syncConfirmation by mutableStateOf<SyncConfirmation?>(null)
    
    var pendingAnchorId = mutableStateOf<String?>(null)
    
    fun loadEpub(bookId: String, isReadAloud: Boolean) {
        if (currentBookId == bookId && isReadAloudMode == isReadAloud && lazyBook != null) {
            if (!isReadAloud) {
                viewModelScope.launch(Dispatchers.IO) {
                    val progressStr = repository.getBookProgress(bookId).first()
                    val progress = UnifiedProgress.fromString(progressStr)
                    if (progress != null) {
                            try {
                                val serverPos = AppContainer.apiClientManager.getApi().getPosition(bookId)
                                if (serverPos != null) {
                                    val serverProgress = UnifiedProgress.fromPosition(serverPos, totalChapters)
                                    val localLastUpdated = progress.lastUpdated
                                    val serverTimestampMs = serverPos.timestamp.let { if (it < 1000000000000L) it * 1000 else it }
                                    if (serverTimestampMs > localLastUpdated + 10000) {
                                        val serverPercent = (serverProgress.getOverallProgress() * 100).coerceIn(0f, 100f)
                                        val localUnified = UnifiedProgress(
                                            chapterIndex = currentChapterIndex,
                                            elementId = currentHighlightId,
                                            audioTimestampMs = currentAudioPos,
                                            scrollPercent = lastScrollPercent,
                                            lastUpdated = progress.lastUpdated,
                                            totalChapters = totalChapters.coerceAtLeast(1),
                                            totalDurationMs = (chapterOffsets.values.maxOrNull() ?: 0.0).let { (it * 1000).toLong() }
                                        )
                                        val localPercent = (localUnified.getOverallProgress() * 100).coerceIn(0f, 100f)
                                        
                                        if (kotlin.math.abs(serverPercent - localPercent) > 5f) {
                                            withContext(Dispatchers.Main) {
                                                syncConfirmation = SyncConfirmation(
                                                    newChapterIndex = serverProgress.chapterIndex,
                                                    newScrollPercent = serverProgress.scrollPercent,
                                                    newAudioMs = serverProgress.audioTimestampMs,
                                                    newElementId = serverProgress.elementId,
                                                    progressPercent = serverPercent,
                                                    localProgressPercent = localPercent,
                                                    source = "Storyteller Server"
                                                )
                                            }
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                android.util.Log.w("ReaderViewModel", "Failed to fetch server progress (offline?): ${e.message}")
                            }
                    }
                }
            }
            return
        }
        currentBookId = bookId
        isReadAloudMode = isReadAloud
        currentChapterIndex = 0
        lastScrollPercent = 0f
        currentAudioPos = 0L
        currentHighlightId = null
        isLoading = true
        readerInitialized = false
        syncData = emptyMap()
        chapterOffsets = emptyMap()
        paragraphCache.clear()
        
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val globalSettings = repository.userSettings.first()
                val bookSettings = repository.getBookReaderSettings(bookId).first()
                
                settings = globalSettings.copy(
                    readerFontSize = bookSettings.first ?: globalSettings.readerFontSize,
                    readerTheme = bookSettings.second ?: globalSettings.readerTheme,
                    readerFontFamily = bookSettings.third ?: globalSettings.readerFontFamily
                )
                
                val apiManager = AppContainer.apiClientManager
                val bookRepo = com.pekempy.ReadAloudbooks.data.db.BookRepository(AppContainer.context, repository)
                val book = try {
                    val apiBook = apiManager.getApi().getBookDetails(bookId)
                    val apiSeries = apiBook.series?.firstOrNull()
                    val apiCollection = apiBook.collections?.firstOrNull()
                    val seriesName = apiSeries?.name ?: apiCollection?.name
                    val seriesIdx = apiSeries?.seriesIndex ?: apiCollection?.seriesIndex

                    Book(
                        id = apiBook.uuid,
                        title = StringUtils.decodeHtml(apiBook.title),
                        author = apiBook.authors.joinToString(", ") { StringUtils.decodeHtml(it.name) },
                        series = StringUtils.decodeHtml(seriesName),
                        seriesIndex = seriesIdx,
                        coverUrl = apiManager.getCoverUrl(apiBook.uuid),
                        audiobookCoverUrl = apiManager.getAudiobookCoverUrl(apiBook.uuid),
                        ebookCoverUrl = apiManager.getEbookCoverUrl(apiBook.uuid)
                    )
                } catch (e: Exception) {
                    android.util.Log.w("ReaderViewModel", "Failed to get book details from API, trying local: ${e.message}")
                    bookRepo.getBook(bookId) ?: throw Exception("Book details not found locally or on server.")
                }
                
                book.series?.let { repository.unignoreSeries(it) }
                viewModelScope.launch {
                    val coverUrl = book.ebookCoverUrl ?: book.coverUrl
                    val color = com.pekempy.ReadAloudbooks.util.ColorExtractor.extractDominantColor(coverUrl, AppContainer.context)
                    if (color != null && com.pekempy.ReadAloudbooks.util.ColorExtractor.isColorUsable(color)) {
                        repository.updateBookThemeColor(color)
                    }
                }
                
                val bookDir = DownloadUtils.getBookDir(AppContainer.context.filesDir, book)
                val baseFileName = DownloadUtils.getBaseFileName(book)
                val fileName = if (isReadAloud) "$baseFileName (readaloud).epub" else "$baseFileName.epub"
                val file = File(bookDir, fileName)
                
                if (!file.exists()) {
                    throw Exception("Ebook file not found on disk. Please download it first.")
                }

                android.util.Log.d("ReaderViewModel", "Lazily opening: ${file.absolutePath}")
                
                currentZipFile?.close()
                val zip = java.util.zip.ZipFile(file)
                currentZipFile = zip
                
                val containerEntry = zip.getEntry("META-INF/container.xml") 
                    ?: throw Exception("Invalid EPUB: Missing container.xml")
                val containerHtml = zip.getInputStream(containerEntry).bufferedReader().readText()
                val opfPath = containerHtml.substringAfter("full-path=\"").substringBefore("\"")
                
                val opfEntry = zip.getEntry(opfPath) ?: throw Exception("Invalid EPUB: Missing $opfPath")
                val opfContent = zip.getInputStream(opfEntry).bufferedReader().readText()
                
                val opfDir = if (opfPath.contains("/")) opfPath.substringBeforeLast("/") + "/" else ""
                
                epubTitle = StringUtils.decodeHtml(opfContent.substringAfter("<dc:title>").substringBefore("</dc:title>"))
                
                val manifestMap = mutableMapOf<String, String>()
                val mediaTypeMap = mutableMapOf<String, String>()
                val resourcesMap = mutableMapOf<String, String>()
                val mediaOverlayMap = mutableMapOf<String, String>()
                
                val manifestLines = opfContent.substringAfter("<manifest>").substringBefore("</manifest>")
                manifestLines.split("<item ").drop(1).forEach { line ->
                    val id = line.substringAfter("id=\"").substringBefore("\"")
                    val href = line.substringAfter("href=\"").substringBefore("\"")
                    val type = line.substringAfter("media-type=\"").substringBefore("\"")
                    val overlay = if (line.contains("media-overlay=\"")) line.substringAfter("media-overlay=\"").substringBefore("\"") else null
                    val durationStr = if (line.contains("duration=\"")) line.substringAfter("duration=\"").substringBefore("\"") else null
                    
                    manifestMap[id] = href
                    val fullPath = (opfDir + href).replace("./", "").replace("//", "/")
                    mediaTypeMap[fullPath] = type
                    resourcesMap[fullPath] = fullPath
                    
                    if (overlay != null) {
                        mediaOverlayMap[fullPath] = overlay
                    }
                }

                val resolvedOverlayMap = mutableMapOf<String, String>()
                mediaOverlayMap.forEach { (itemHref, overlayId) ->
                    manifestMap[overlayId]?.let { overlayHref ->
                        val fullPath = (opfDir + overlayHref).replace("./", "").replace("//", "/")
                        resolvedOverlayMap[itemHref] = fullPath
                    }
                }
                
                val spineHrefs = mutableListOf<String>()
                val spineLines = opfContent.substringAfter("<spine").substringAfter(">").substringBefore("</spine>")
                spineLines.split("<itemref ").drop(1).forEach { line ->
                    val idref = line.substringAfter("idref=\"").substringBefore("\"")
                    manifestMap[idref]?.let { href ->
                        val fullPath = (opfDir + href).replace("./", "").replace("//", "/")
                        spineHrefs.add(fullPath)
                    }
                }

                val spineTitles = mutableMapOf<String, String>()
                try {
                    val ncxId = opfContent.substringAfter("toc=\"", "").substringBefore("\"").ifEmpty {
                        manifestLines.split("<item ").find { it.contains("application/x-dtbncx+xml") }
                            ?.substringAfter("id=\"")?.substringBefore("\"")
                    }
                    
                    if (!ncxId.isNullOrEmpty()) {
                        val ncxHref = manifestMap[ncxId]
                        if (ncxHref != null) {
                            val fullNcxPath = (opfDir + ncxHref).replace("./", "").replace("//", "/")
                            val ncxEntry = zip.getEntry(fullNcxPath)
                            if (ncxEntry != null) {
                                val ncxContent = zip.getInputStream(ncxEntry).bufferedReader().readText()
                                val navPoints = ncxContent.split("<navPoint")
                                navPoints.drop(1).forEach { point ->
                                    val label = point.substringAfter("<text>").substringBefore("</text>")
                                    var src = point.substringAfter("src=\"").substringBefore("\"")
                                    val ncxDir = if (fullNcxPath.contains("/")) fullNcxPath.substringBeforeLast("/") + "/" else ""
                                    src = src.substringBefore("#") 
                                    val absPath = (ncxDir + src).replace("./", "").replace("//", "/")
                                    
                                    if (label.isNotBlank()) {
                                        spineTitles[absPath] = StringUtils.decodeHtml(label)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ReaderViewModel", "Failed to parse NCX titles: ${e.message}")
                }

                // Readaloud/plain EPUBs frequently have no usable NCX chapter titles (or only a
                // single "Start" entry). Derive real titles from each chapter's own heading text
                // ("Chapter One — The Boy Who Lived") so the reader, mini player and full player
                // never fall back to showing raw spine filenames.
                val derivedTitles = java.util.concurrent.ConcurrentHashMap<String, String>()
                coroutineScope {
                    spineHrefs.map { href ->
                        async {
                            if (!spineTitles[href].isNullOrBlank()) return@async
                            val entryName = resourcesMap[href] ?: return@async
                            val chapterEntry = zip.getEntry(entryName) ?: return@async
                            try {
                                // Only the first ~8 paragraphs are ever inspected for a title
                                // (see extractChapterTitle), so reading/parsing the full chapter
                                // body with Jsoup here is wasted work multiplied across every
                                // chapter in the book. A generous head-of-stream slice covers
                                // real-world chapter openings while cutting this from an
                                // O(book length) cost to a near-constant one per chapter.
                                val headHtml = zip.getInputStream(chapterEntry).bufferedReader().use { reader ->
                                    val buf = CharArray(8000)
                                    val read = reader.read(buf)
                                    if (read > 0) String(buf, 0, read) else ""
                                }
                                val paragraphs = EpubContentParser.parse(headHtml)
                                EpubContentParser.extractChapterTitle(paragraphs)?.let { title ->
                                    derivedTitles[href] = title
                                }
                            } catch (e: Exception) {
                                android.util.Log.w("ReaderViewModel", "Failed to derive chapter title for $href: ${e.message}")
                            }
                        }
                    }.awaitAll()
                }
                spineTitles.putAll(derivedTitles)

                lazyBook = LazyBook(epubTitle, spineHrefs, resourcesMap, mediaTypeMap, spineTitles)
                totalChapters = spineHrefs.size

                val progressStr = repository.getBookProgress(bookId).first()
                android.util.Log.d("ReaderViewModel", "Loading progress for $bookId: $progressStr")
                val progress = UnifiedProgress.fromString(progressStr)
                var savedAudioMs: Long? = null
                if (progress != null) {
                    android.util.Log.d("ReaderViewModel", "Parsed progress: chapter=${progress.chapterIndex}, scroll=${progress.scrollPercent}, audio=${progress.audioTimestampMs}")
                    currentChapterIndex = progress.chapterIndex.coerceIn(0, totalChapters - 1)
                    lastScrollPercent = progress.scrollPercent
                    currentHighlightId = progress.elementId
                    savedAudioMs = if (progress.audioTimestampMs > 0) progress.audioTimestampMs else null
                    android.util.Log.d("ReaderViewModel", "Applied progress: currentChapterIndex=$currentChapterIndex, lastScrollPercent=$lastScrollPercent")
                } else {
                    android.util.Log.w("ReaderViewModel", "No progress found for $bookId, starting from beginning")
                }

                if (resolvedOverlayMap.isNotEmpty()) {
                    val segmentsMap = java.util.concurrent.ConcurrentHashMap<String, List<SyncSegment>>()
                    
                    coroutineScope {
                        val jobs = spineHrefs.map { chapterHref ->
                            val smilHref = resolvedOverlayMap[chapterHref] ?: return@map null
                            async {
                                try {
                                    val smilEntry = zip.getEntry(smilHref)
                                    if (smilEntry != null) {
                                        val smilContent = zip.getInputStream(smilEntry).bufferedReader().readText()
                                        segmentsMap[chapterHref] = parseSmil(smilContent, chapterHref)
                                    }
                                } catch (e: Exception) { e.printStackTrace() }
                            }
                        }.filterNotNull()
                        jobs.awaitAll()
                    }

                    val sortedOffsets = mutableMapOf<String, Double>()
                    var currentOffset = 0.0
                    spineHrefs.forEach { chapterHref ->
                        sortedOffsets[chapterHref] = currentOffset
                        val segments = segmentsMap[chapterHref]
                        val dur = calculateChapterDuration(segments)
                        currentOffset += dur
                    }
                    
                    withContext(Dispatchers.Main) {
                        syncData = segmentsMap.toMap()
                        chapterOffsets = sortedOffsets
                        
                         if (savedAudioMs != null && savedAudioMs > 0) {
                            getElementIdAtTime(savedAudioMs)?.let { result ->
                                currentChapterIndex = result.first
                                currentHighlightId = result.second
                                currentAudioPos = savedAudioMs
                                android.util.Log.d("ReaderSync", "Progress restored via priority Audio MS: ${result.first} / ${result.second} (${savedAudioMs}ms)")
                            }
                        } else if (currentHighlightId != null) {
                            android.util.Log.d("ReaderSync", "Progress restored via Element ID: $currentHighlightId")
                        } else {
                            android.util.Log.d("ReaderSync", "Progress remaining on Chapter Index: $currentChapterIndex")
                        }
                    }
                    
                    if (!isReadAloud) {
                        try {
                            val serverPos = AppContainer.apiClientManager.getApi().getPosition(bookId)
                            if (serverPos != null) {
                                val serverHref = serverPos.locator.href
                                val chapterIdxFromHref = lazyBook?.spineHrefs?.indexOfFirst { it == serverHref || it.endsWith("/$serverHref") || serverHref.endsWith("/$it") }
                                
                                val serverProgress = UnifiedProgress.fromPosition(serverPos, totalChapters).let {
                                    val resolvedIdx = serverPos.locator.locations.chapterIndex ?: chapterIdxFromHref
                                    if (resolvedIdx != null && resolvedIdx >= 0) {
                                        it.copy(chapterIndex = resolvedIdx)
                                    } else it
                                }
                        
                                val localLastUpdated = progress?.lastUpdated ?: 0L
                                val serverTimestampMs = serverPos.timestamp.let { if (it < 1000000000000L) it * 1000 else it }
                                
                                val serverPercent = (serverProgress.getOverallProgress() * 100).coerceIn(0f, 100f)
                                
                                val localUnified = UnifiedProgress(
                                    chapterIndex = currentChapterIndex,
                                    elementId = currentHighlightId,
                                    audioTimestampMs = currentAudioPos,
                                    scrollPercent = lastScrollPercent,
                                    lastUpdated = progress?.lastUpdated ?: 0L,
                                    totalChapters = totalChapters.coerceAtLeast(1),
                                    totalDurationMs = ((sortedOffsets.values.maxOrNull() ?: 0.0) + calculateChapterDuration(segmentsMap[spineHrefs.lastOrNull()])).let { (it * 1000).toLong() }
                                )
                                val localPercent = (localUnified.getOverallProgress() * 100).coerceIn(0f, 100f)
                                
                                val isServerZeroButLocalStarted = serverPercent < 0.1f && localPercent > 1.0f
                                val isSignificantlyNewer = serverTimestampMs > localLastUpdated + 300000
                                val isRecentEnough = serverTimestampMs > localLastUpdated + 10000
                                
                                if (isRecentEnough && (!isServerZeroButLocalStarted || isSignificantlyNewer)) {
                                    if (kotlin.math.abs(serverPercent - localPercent) > 5f) {
                                        android.util.Log.d("ReaderSync", "Significant progress diff ($serverPercent% vs $localPercent%). Prompting.")
                                        
                                        val savedChapter = serverProgress.chapterIndex
                                        val savedAudioMs = serverProgress.audioTimestampMs
                                        val resolvedElementId = if (savedAudioMs > 0) getElementIdAtTime(savedAudioMs)?.second else null
                                        
                                        withContext(Dispatchers.Main) {
                                            syncConfirmation = SyncConfirmation(
                                                newChapterIndex = savedChapter,
                                                newScrollPercent = serverProgress.scrollPercent,
                                                newAudioMs = savedAudioMs,
                                                newElementId = resolvedElementId,
                                                progressPercent = serverPercent,
                                                localProgressPercent = localPercent,
                                                source = "Storyteller Server"
                                            )
                                        }
                                    } else {
                                        android.util.Log.d("ReaderSync", "Progress diff is minor ($serverPercent% vs $localPercent%). Auto-syncing to Storyteller.")
                                        withContext(Dispatchers.Main) {
                                            currentChapterIndex = serverProgress.chapterIndex
                                            lastScrollPercent = serverProgress.scrollPercent
                                            if (serverProgress.audioTimestampMs > 0) {
                                                currentAudioPos = serverProgress.audioTimestampMs
                                            }
                                            currentHighlightId = serverProgress.elementId ?: if (serverProgress.audioTimestampMs > 0) getElementIdAtTime(serverProgress.audioTimestampMs)?.second else null
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            android.util.Log.w("ReaderSync", "Failed to fetch server progress: ${e.message}")
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    isLoading = false
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    error = e.message
                    isLoading = false
                }
            }
        }
    }

    fun saveProgress() {
        saveProgress(currentChapterIndex, lastScrollPercent, if (isReadAloudMode) currentAudioPos else 0L, currentHighlightId)
    }

    fun saveProgress(chapterIndex: Int, scrollPercent: Float, audioPosMs: Long? = null, elementId: String? = null) {
        if (isLoading || !readerInitialized) {
            android.util.Log.d("ReaderViewModel", "Ignoring saveProgress: loading=$isLoading, initialized=$readerInitialized")
            return
        }
        
        lastScrollPercent = scrollPercent
        if (elementId != null && !isReadAloudMode) {
            currentHighlightId = elementId
        }
        if (audioPosMs != null) {
            currentAudioPos = audioPosMs
        }
        
        progressDebouncer.debounce(viewModelScope) {
            val bookId = currentBookId ?: return@debounce
            
            val href = lazyBook?.spineHrefs?.getOrNull(chapterIndex) ?: ""
            
            val actualAudioPos = if (isReadAloudMode) {
                currentAudioPos
            } else {
                val elementMs = elementId?.let { (getTimeAtElement(chapterIndex, it) ?: 0.0) * 1000 }?.toLong()
                
                if (elementMs != null && elementMs > 0) {
                    elementMs
                } else {
                    val offset = chapterOffsets[href] ?: 0.0
                    val chapterDur = calculateChapterDuration(syncData[href])
                    ((offset + (chapterDur * scrollPercent)) * 1000).toLong()
                }
            }

            val finalElementId = if (isReadAloudMode) {
                currentHighlightId ?: elementId
            } else {
                elementId ?: currentHighlightId ?: if (actualAudioPos > 0) {
                    getElementIdAtTime(actualAudioPos)?.second
                } else null
            }
            
            val mediaType = lazyBook?.mediaTypes?.get(href) ?: "application/xhtml+xml"

            val totalAudioDurMs = if (totalDurationMs > 0) totalDurationMs else {
                val lastChapterHref = chapterOffsets.entries.maxByOrNull { it.value }?.key
                val lastChapterDur = calculateChapterDuration(syncData[lastChapterHref])
                ((chapterOffsets.values.maxOrNull() ?: 0.0) + lastChapterDur).let { (it * 1000).toLong() }
            }

            val progress = UnifiedProgress(
                chapterIndex = chapterIndex,
                elementId = finalElementId,
                audioTimestampMs = actualAudioPos,
                scrollPercent = scrollPercent,
                lastUpdated = System.currentTimeMillis(),
                totalChapters = totalChapters,
                totalDurationMs = totalAudioDurMs,
                href = href,
                mediaType = mediaType
            )

            if (actualAudioPos == 0L && finalElementId == null && lastSyncedProgress != null) {
                val old = lastSyncedProgress!!
                if (old.chapterIndex == chapterIndex && old.audioTimestampMs > 5000) {
                    android.util.Log.d("ReaderSync", "Blocking reset to 0 for chapter $chapterIndex")
                    return@debounce
                }
            }
            
            if (lastSyncedProgress != null) {
                val old = lastSyncedProgress!!
                val timeDiff = kotlin.math.abs(progress.audioTimestampMs - old.audioTimestampMs)
                if (progress.chapterIndex == old.chapterIndex && 
                    progress.elementId == old.elementId && 
                    timeDiff < 1000 &&
                    kotlin.math.abs(progress.scrollPercent - old.scrollPercent) < 0.01) {
                    return@debounce
                }
            }
            lastSyncedProgress = progress

            repository.saveBookProgress(bookId, progress.toString()) 
            android.util.Log.d("ReaderSync", "Saved local progress for $bookId")
            
            try {
                val bookRepo = com.pekempy.ReadAloudbooks.data.db.BookRepository(AppContainer.context, repository)
                if (!bookRepo.isOfflineMode) {
                    val pos = progress.toPosition()
                    android.util.Log.d("ReaderSync", "Uploading reader progress: $pos")
                    AppContainer.apiClientManager.getApi().updatePosition(bookId, pos)
                    android.util.Log.d("ReaderSync", "Successfully synced position to server: href=$href")
                }
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 409) {
                    android.util.Log.i("ReaderSync", "Server has newer or same position (409). skipping.")
                } else {
                    android.util.Log.w("ReaderSync", "Failed to sync to server (HTTP ${e.code()}): ${e.message}")
                }
            } catch (e: Exception) {
                android.util.Log.w("ReaderSync", "Failed to sync to server: ${e.message}")
            }
        }
    }

    fun navigateToHref(href: String) {
        val parts = href.split("#")
        val path = parts[0]
        val anchor = if (parts.size > 1) parts[1] else null
        
        var targetIndex = -1
        
        targetIndex = lazyBook?.spineHrefs?.indexOfFirst { it == path || it.endsWith("/$path") || path.endsWith("/$it") } ?: -1
        
        if (targetIndex != -1) {
            changeChapter(targetIndex)
            if (anchor != null) {
                pendingAnchorId.value = anchor
            }
        }
    }

    fun changeChapter(index: Int, audioPosMs: Long? = null, scrollToEnd: Boolean = false) {
        currentChapterIndex = index
        currentHighlightId = null
        val scrollPercent = if (scrollToEnd) 1.0f else 0f
        saveProgress(index, scrollPercent, audioPosMs)
    }

    fun updateFontSize(newSize: Float) {
        viewModelScope.launch {
            val bookId = currentBookId ?: return@launch
            repository.saveBookReaderSettings(bookId, fontSize = newSize, theme = null, fontFamily = null)
            settings = settings?.copy(readerFontSize = newSize)
        }
    }

    fun updateTheme(theme: Int) {
        viewModelScope.launch {
            val bookId = currentBookId ?: return@launch
            repository.saveBookReaderSettings(bookId, fontSize = null, theme = theme, fontFamily = null)
            settings = settings?.copy(readerTheme = theme)
        }
    }

    fun updateFontFamily(family: String) {
        viewModelScope.launch {
            val bookId = currentBookId ?: return@launch
            repository.saveBookReaderSettings(bookId, fontSize = null, theme = null, fontFamily = family)
            settings = settings?.copy(readerFontFamily = family)
        }
    }

    fun updateUseCustomFont(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateReaderUseCustomFont(enabled)
            settings = settings?.copy(readerUseCustomFont = enabled)
        }
    }

    fun updateHighlightStyle(style: Int) {
        viewModelScope.launch {
            repository.updateReaderHighlightStyle(style)
            settings = settings?.copy(readerHighlightStyle = style)
        }
    }

    fun updateHighlightColor(colorArgb: Int) {
        viewModelScope.launch {
            repository.updateReaderHighlightColor(colorArgb)
            settings = settings?.copy(readerHighlightColor = colorArgb)
        }
    }

    fun updateHighlightRounded(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateReaderHighlightRounded(enabled)
            settings = settings?.copy(readerHighlightRounded = enabled)
        }
    }

    private val paragraphCache = mutableMapOf<Int, List<ReaderParagraph>>()

    fun getCurrentChapterParagraphs(): List<ReaderParagraph> {
        val idx = currentChapterIndex
        paragraphCache[idx]?.let { return it }
        val html = getCurrentChapterHtml() ?: return emptyList()
        val parsed = EpubContentParser.parse(html)
        paragraphCache[idx] = parsed
        return parsed
    }

    fun getChapterTitle(index: Int): String {
        val href = lazyBook?.spineHrefs?.getOrNull(index) ?: return "Chapter ${index + 1}"
        return lazyBook?.spineTitles?.get(href)?.takeIf { it.isNotBlank() } ?: "Chapter ${index + 1}"
    }

    fun getCurrentChapterHtml(): String? {
        val zip = currentZipFile ?: return null
        val book = lazyBook ?: return null
        if (currentChapterIndex !in book.spineHrefs.indices) return null
        
        val href = book.spineHrefs[currentChapterIndex]
        val entryName = book.resources[href] ?: return null
        val entry = zip.getEntry(entryName) ?: return null
        val raw = zip.getInputStream(entry).bufferedReader().readText()
        
        return raw.replace(Regex("<\\?xml[^>]*\\?>", RegexOption.IGNORE_CASE), "").trim()
    }

    fun getCurrentChapterPath(): String {
        return lazyBook?.spineHrefs?.getOrNull(currentChapterIndex) ?: ""
    }

    private fun parseSmil(content: String, targetHref: String): List<SyncSegment> {
        val segments = mutableListOf<SyncSegment>()
        val targetFilename = targetHref.substringAfterLast("/")
        
        PAR_REGEX.findAll(content).forEach { match ->
            val inner = match.groupValues[1]
            val textMatch = TEXT_REGEX.find(inner)
            val audioMatch = AUDIO_REGEX.find(inner)

            if (textMatch != null && audioMatch != null) {
                val fullTextSrc = textMatch.groupValues[1]
                val textFilename = fullTextSrc.substringBefore("#").substringAfterLast("/")
                
                if (textFilename.equals(targetFilename, ignoreCase = true) || targetFilename.isBlank()) {
                    val elementId = fullTextSrc.substringAfter("#")
                    val audioSrc = audioMatch.groupValues[1]
                    val begin = parseClock(audioMatch.groupValues[2])
                    val end = parseClock(audioMatch.groupValues[3])
                    segments.add(SyncSegment(elementId, audioSrc, begin, end))
                }
            }
        }
        return segments
    }

    companion object {
        private val PAR_REGEX = Regex("<par[^>]*>(.*?)</par>", RegexOption.DOT_MATCHES_ALL)
        private val TEXT_REGEX = Regex("<text[^>]*src=\"([^\"]+)\"")
        private val AUDIO_REGEX = Regex("<audio[^>]*src=\"([^\"]+)\"[^>]*clipBegin=\"([^\"]+)\"[^>]*clipEnd=\"([^\"]+)\"")
    }

    private fun parseClock(time: String): Double {
        return try {
            if (time.endsWith("s")) {
                time.dropLast(1).toDouble()
            } else if (time.contains(":")) {
                val parts = time.split(":")
                if (parts.size == 3) {
                    parts[0].toDouble() * 3600 + parts[1].toDouble() * 60 + parts[2].toDouble()
                } else if (parts.size == 2) {
                    parts[0].toDouble() * 60 + parts[1].toDouble()
                } else {
                    time.toDouble()
                }
            } else {
                time.toDouble()
            }
        } catch (e: Exception) {
            0.0
        }
    }

    fun getElementIdAtTime(timeMs: Long): Pair<Int, String>? {
        val timeSec = timeMs / 1000.0
        
        val sortedChapters = chapterOffsets.entries.sortedBy { it.value }
        val chapterEntry = sortedChapters.findLast { timeSec >= it.value } ?: sortedChapters.firstOrNull() ?: return null
        
        val href = chapterEntry.key
        val chapterOffset = chapterEntry.value
        val relativeSec = timeSec - chapterOffset
        
        val chapterIndex = lazyBook?.spineHrefs?.indexOf(href) ?: -1
        if (chapterIndex == -1) return null
        
        val segments = syncData[href] ?: return chapterIndex to ""
        if (segments.isEmpty()) return chapterIndex to ""
        
        if (relativeSec <= segments.first().clipBegin) {
            return chapterIndex to segments.first().id
        }
        
        val match = segments.findLast { relativeSec >= it.clipBegin }
        return chapterIndex to (match?.id ?: segments.first().id)
    }

    fun getTimeAtElement(chapterIndex: Int, elementId: String): Double? {
        val href = lazyBook?.spineHrefs?.getOrNull(chapterIndex) ?: return null
        val segments = syncData[href] ?: return null
        val offset = chapterOffsets[href] ?: 0.0
        
        var cumulative = 0.0
        var currentAudioSrc = ""
        var currentEnd = 0.0
        
        for (seg in segments) {
            if (currentAudioSrc != seg.audioSrc) {
                if (currentAudioSrc.isNotEmpty()) {
                    cumulative += currentEnd
                }
                currentAudioSrc = seg.audioSrc
                currentEnd = seg.clipEnd
            }
            
            if (seg.id == elementId) {
                return offset + cumulative + seg.clipBegin
            }
            
            if (seg.clipEnd > currentEnd) {
                currentEnd = seg.clipEnd
            }
        }
        return null
    }

    fun overwriteChapterOffsets(startTimesMs: List<Long>) {
        val spine = lazyBook?.spineHrefs ?: return
        val currentMap = chapterOffsets.toMutableMap()
        
        startTimesMs.forEachIndexed { index, timeMs ->
            if (index < spine.size) {
                currentMap[spine[index]] = timeMs / 1000.0
            }
        }
        chapterOffsets = currentMap
        android.util.Log.d("ReaderSync", "Overwrote ${startTimesMs.size} chapter offsets from audiobook metadata")
    }

    fun forceScrollUpdate() {
        syncTrigger++
    }

    data class SearchResult(
        val chapterIndex: Int,
        val title: String,
        val textSnippet: String,
        val matchIndex: Int
    )
    
    var searchResults by mutableStateOf<List<SearchResult>>(emptyList())
    var isSearching by mutableStateOf(false)
    var searchJob: Job? = null
    var activeSearchHighlight by mutableStateOf<String?>(null)
    var activeSearchMatchIndex by mutableIntStateOf(0)
    
    fun search(query: String) {
        searchJob?.cancel()
        if (query.length < 2) {
            searchResults = emptyList()
            return
        }
        
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            isSearching = true
            val results = mutableListOf<SearchResult>()
            val book = lazyBook ?: return@launch
            val zip = currentZipFile ?: return@launch
            
            val htmlTagRegex = Regex("<[^>]*>")
            val spaceRegex = Regex("\\s+")
            
            book.spineHrefs.forEachIndexed { index, href ->
                if (!isActive) return@forEachIndexed
                try {
                    val entryName = book.resources[href] ?: return@forEachIndexed
                    val entry = zip.getEntry(entryName) ?: return@forEachIndexed
                    
                    val rawHtml = zip.getInputStream(entry).bufferedReader().readText()
                    
                    val bodyContent = Regex("<body[^>]*>([\\s\\S]*?)</body>", RegexOption.IGNORE_CASE)
                        .find(rawHtml)?.groupValues?.get(1) ?: rawHtml

                    val noScriptStyle = bodyContent.replace(Regex("<(script|style)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE), " ")
                    
                    val breaksToSpaces = noScriptStyle.replace(Regex("</?(br|p|div|li|h\\d|tr|td)[^>]*>", RegexOption.IGNORE_CASE), " ")

                    val simpleText = breaksToSpaces.replace(htmlTagRegex, "")
                    
                    val plainText = simpleText.replace(spaceRegex, " ")
                    
                    var searchIndex = 0
                    var matchCount = 0
                    while (true) {
                        val foundIndex = plainText.indexOf(query, searchIndex, ignoreCase = true)
                        if (foundIndex == -1 || matchCount > 5) break 
                        
                        val start = (foundIndex - 30).coerceAtLeast(0)
                        val end = (foundIndex + query.length + 30).coerceAtMost(plainText.length)
                        val snippet = "..." + plainText.substring(start, end) + "..."
                        
                        val title = book.spineTitles[href] ?: "Section ${index + 1}"
                        
                        results.add(SearchResult(index, title, snippet, matchCount))
                        
                        searchIndex = foundIndex + 1
                        matchCount++
                        if (results.size > 50) break 
                    }
                    if (results.size > 50) return@forEachIndexed
                } catch (e: Exception) {}
            }
            
            withContext(Dispatchers.Main) {
                searchResults = results
                isSearching = false
            }
        }
    }
    
    fun clearSearch() {
        searchJob?.cancel()
        searchResults = emptyList()
        isSearching = false
        activeSearchHighlight = null
        activeSearchMatchIndex = 0
    }

    fun navigateToSearchResult(result: SearchResult, query: String) {
        changeChapter(result.chapterIndex)
        activeSearchHighlight = query
        activeSearchMatchIndex = result.matchIndex
    }

    fun confirmSync() {
        syncConfirmation?.let {
            currentChapterIndex = it.newChapterIndex
            lastScrollPercent = it.newScrollPercent
            currentAudioPos = it.newAudioMs ?: 0L
            currentHighlightId = it.newElementId
            if (it.newElementId == null && (it.newAudioMs ?: 0L) > 0) {
                val res = getElementIdAtTime(it.newAudioMs!!)
                if (res != null) currentHighlightId = res.second
            }
            forceScrollUpdate()
            syncConfirmation = null
        }
    }

    fun dismissSync() {
        syncConfirmation = null
        saveProgress() 
    }

    override fun onCleared() {
        super.onCleared()
        progressDebouncer.cancel()
        try {
            currentZipFile?.close()
        } catch (e: Exception) {}
        currentZipFile = null
        lazyBook = null
        paragraphCache.clear()
    }

    fun redownloadBook(context: android.content.Context) {
        val bookId = currentBookId ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
             try {
                 
                 val apiManager = AppContainer.apiClientManager
                 val apiBook = apiManager.getApi().getBookDetails(bookId)
                 val apiSeries = apiBook.series?.firstOrNull()
                 val apiCollection = apiBook.collections?.firstOrNull()
                 
                 val book = Book(
                     id = apiBook.uuid,
                     title = apiBook.title,
                     author = apiBook.authors.joinToString(", ") { it.name },
                     series = apiSeries?.name ?: apiCollection?.name,
                     seriesIndex = apiSeries?.seriesIndex ?: apiCollection?.seriesIndex,
                     hasReadAloud = apiBook.readaloud != null,
                     hasEbook = apiBook.ebook != null,
                     hasAudiobook = apiBook.audiobook != null,
                     syncedUrl = apiManager.getSyncDownloadUrl(apiBook.uuid),
                     audiobookUrl = apiManager.getAudiobookDownloadUrl(apiBook.uuid),
                     ebookUrl = apiManager.getEbookDownloadUrl(apiBook.uuid),
                     coverUrl = apiManager.getCoverUrl(apiBook.uuid),
                     audiobookCoverUrl = apiManager.getAudiobookCoverUrl(apiBook.uuid),
                     ebookCoverUrl = apiManager.getEbookCoverUrl(apiBook.uuid)
                 )
                 
                 val filesDir = context.filesDir
                 val bookDir = DownloadUtils.getBookDir(filesDir, book)
                 val baseFileName = DownloadUtils.getBaseFileName(book)
                 val fileName = if (isReadAloudMode) "$baseFileName (readaloud).epub" else "$baseFileName.epub"
                 val file = File(bookDir, fileName)
                 if (file.exists()) file.delete()
                 
                 withContext(kotlinx.coroutines.Dispatchers.Main) {
                     error = null
                     isLoading = true
                 }
                 
                 val type = if (isReadAloudMode) 
                    com.pekempy.ReadAloudbooks.data.DownloadManager.DownloadType.ReadAloud 
                 else 
                    com.pekempy.ReadAloudbooks.data.DownloadManager.DownloadType.Ebook
                    
                 com.pekempy.ReadAloudbooks.data.DownloadManager.download(book, filesDir, type)
                 
             } catch (e: Exception) {
                 e.printStackTrace()
             }
        }
    }
}
