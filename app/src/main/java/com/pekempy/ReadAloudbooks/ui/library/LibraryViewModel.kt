package com.pekempy.ReadAloudbooks.ui.library

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pekempy.ReadAloudbooks.data.Book
import com.pekempy.ReadAloudbooks.data.UserCredentials
import com.pekempy.ReadAloudbooks.data.UserPreferencesRepository
import com.pekempy.ReadAloudbooks.data.api.AppContainer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive

class LibraryViewModel(private val repository: UserPreferencesRepository) : ViewModel() {
    private val bookRepository = com.pekempy.ReadAloudbooks.data.db.BookRepository(AppContainer.context, repository)
    
    private val PREFS_NAME = "download_prefs"
    private val KEY_PENDING_DOWNLOADS = "pending_downloads"

    private fun getPendingDownloads(): Set<String> {
        val prefs = AppContainer.context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_PENDING_DOWNLOADS, emptySet()) ?: emptySet()
    }

    private fun addPendingDownload(bookId: String) {
        val prefs = AppContainer.context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val current = HashSet(getPendingDownloads())
        current.add(bookId)
        prefs.edit().putStringSet(KEY_PENDING_DOWNLOADS, current).commit()
    }

    private fun removePendingDownload(bookId: String) {
        val prefs = AppContainer.context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val current = HashSet(getPendingDownloads())
        current.remove(bookId)
        prefs.edit().putStringSet(KEY_PENDING_DOWNLOADS, current).commit()
    }
    
    private fun checkPendingDownloads() {
        if (allBooks.isEmpty()) return
        
        val pendingIds = getPendingDownloads()
        if (pendingIds.isNotEmpty()) {
            val pendingBooks = allBooks.filter { pendingIds.contains(it.id) }
            pendingBooks.forEach { book ->
                downloadBook(book) 
            }
        }
    }
    private var allBooks = listOf<Book>()
    
    var books by mutableStateOf<List<Book>>(emptyList())
    var isLoading by mutableStateOf(false)
    var isOfflineMode by mutableStateOf(false)
        private set
    @Volatile private var isSyncing = false

    data class DownloadStatus(val progress: Float, val statusText: String)

    var downloadingBooks = mutableStateMapOf<String, DownloadStatus>()
    
    // Pure server-side list for Processing tab, decoupled from local DB
    private var serverProcessingList = mutableStateListOf<Book>()

    enum class ViewMode { Home, Library, Authors, Series, Collections, Downloads, Processing }
    var currentViewMode by mutableStateOf(ViewMode.Home)
    
    private val LIMIT = 100
    var currentPage by mutableStateOf(0)
    
    fun loadNextPage() {
        currentPage++
        applyFiltersAndSort()
    }

    fun resetPagination() {
        currentPage = 0
    }
    
    var continueReadingBooks by mutableStateOf<List<Book>>(emptyList())
    var continueSeriesBooks by mutableStateOf<List<Book>>(emptyList())
    var downloadedBooks by mutableStateOf<List<Book>>(emptyList())
    var userName by mutableStateOf<String?>(null)
        private set
    val totalProcessingCount: Int get() = serverProcessingList.size
    val hasProcessing: Boolean get() = serverProcessingList.isNotEmpty()
    
    var selectedFilter: String? by mutableStateOf(null)
    
    // Batch selection
    var selectionMode by mutableStateOf(false)
        private set
    var selectedBooks by mutableStateOf<Set<String>>(emptySet())
        private set
    
    fun toggleSelectionMode() {
        selectionMode = !selectionMode
        if (!selectionMode) {
            selectedBooks = emptySet()
        }
    }
    
    fun toggleBookSelection(bookId: String) {
        selectedBooks = if (bookId in selectedBooks) {
            selectedBooks - bookId
        } else {
            selectedBooks + bookId
        }
    }
    
    fun selectAllBooks() {
        selectedBooks = books.map { it.id }.toSet()
    }
    
    fun clearSelection() {
        selectedBooks = emptySet()
        selectionMode = false
    }

    fun batchDownload() {
        selectedBooks.forEach { bookId ->
            books.find { it.id == bookId }?.let { downloadBook(it) }
        }
        clearSelection()
    }

    fun batchDelete() {
        val toDelete = selectedBooks.toSet()
        allBooks = allBooks.filter { !toDelete.contains(it.id) }
        books = books.filter { !toDelete.contains(it.id) }
        clearSelection()
    }
    
    enum class SortOption { TitleAsc, TitleDesc, AuthorAsc, AuthorDesc, SeriesAsc, SeriesDesc, AddedAsc, AddedDesc }
    var currentSort by mutableStateOf(SortOption.TitleAsc)

    var searchQuery by mutableStateOf("")

    fun onSearchQueryChange(newQuery: String) {
        searchQuery = newQuery
        applyFiltersAndSort()
    }

    var filterHasAudiobook by mutableStateOf(false)
    var filterHasEbook by mutableStateOf(false)
    var filterHasReadAloud by mutableStateOf(false)
    var filterDownloaded by mutableStateOf(false)
    var filterCanCreateReadAloud by mutableStateOf(false)
    
    private var ignoredSeries = setOf<String>()

    fun toggleAudiobookFilter() { 
        filterHasAudiobook = !filterHasAudiobook 
        applyFiltersAndSort()
    }
    fun toggleEbookFilter() { 
        filterHasEbook = !filterHasEbook 
        applyFiltersAndSort()
    }
    fun toggleReadAloudFilter() { 
        filterHasReadAloud = !filterHasReadAloud 
        applyFiltersAndSort()
    }
    fun toggleDownloadedFilter() { 
        filterDownloaded = !filterDownloaded 
        applyFiltersAndSort()
    }
    fun toggleCanCreateReadAloudFilter() {
        filterCanCreateReadAloud = !filterCanCreateReadAloud
        applyFiltersAndSort()
    }

    init {
        viewModelScope.launch {
            // Load username
            repository.userCredentials.collect { credentials ->
                userName = credentials?.username
            }
        }
        viewModelScope.launch {
            repository.userSettings.collect { settings ->
                if (ignoredSeries != settings.ignoredSeries) {
                    ignoredSeries = settings.ignoredSeries
                    refreshFromLocal()
                }
            }
        }
        startObservingDownloads()
        startPollingProcessingBooks()
        startPeriodicSync()
        startPollingOfflineStatus()
        loadBooks(forceSync = true)
    }

    private fun startPollingOfflineStatus() {
        viewModelScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(30 * 1000)
                if (isOfflineMode) {
                    android.util.Log.d("LibraryVM", "Offline mode detected. Retrying connection...")
                    // We use loadBooks(false) which calls syncWithServer(false)
                    // If sync succeeds, isOfflineMode will become false
                    loadBooks(forceSync = false)
                }
            }
        }
    }

    private fun startPeriodicSync() {
        viewModelScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(60 * 1000) // Check every minute
                if (!isOfflineMode) {
                    loadBooks(forceSync = false) // Smarter non-blocking load
                }
            }
        }
    }

    private fun startPollingProcessingBooks() {
        viewModelScope.launch {
            // Wait for API to be initialised before first poll (sync configures it)
            while (isActive && AppContainer.apiClientManager.baseUrl == null) {
                kotlinx.coroutines.delay(2000)
            }
            while (isActive) {
                if (!isOfflineMode) {
                    try {
                        val serverBooks = bookRepository.getServerProcessingBooks()
                        serverProcessingList.clear()
                        serverProcessingList.addAll(serverBooks)
                        if (currentViewMode == ViewMode.Processing) {
                            applyFiltersAndSort()
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("LibraryVM", "Processing poll failed: ${e.message}")
                        if (e is java.net.UnknownHostException) {
                            isOfflineMode = true
                        }
                    }
                }
                kotlinx.coroutines.delay(if (currentViewMode == ViewMode.Processing) 5000L else 60_000L)
            }
        }
    }

    fun refreshProcessingBooks() {
        viewModelScope.launch {
            try {
                val list = bookRepository.getServerProcessingBooks()
                serverProcessingList.clear()
                serverProcessingList.addAll(list)
                isOfflineMode = false // Successful call means we are online
            } catch (e: Exception) {
                android.util.Log.w("LibraryViewModel", "Polling failed: ${e.message}")
                if (e is java.net.UnknownHostException) {
                    isOfflineMode = true // Stop polling every 5s if host is invalid
                }
            }
        }
    }

    fun retryProcessing(bookId: String) {
        viewModelScope.launch {
            try {
                AppContainer.apiClientManager.getApi().processBook(bookId, restart = true)
                loadBooks()
            } catch (e: Exception) {
                android.util.Log.e("LibraryViewModel", "Failed to retry processing for $bookId: ${e.message}")
            }
        }
    }

    fun resumeProcessing(bookId: String) {
        viewModelScope.launch {
            try {
                AppContainer.apiClientManager.getApi().processBook(bookId)
                loadBooks()
            } catch (e: Exception) {
                android.util.Log.e("LibraryViewModel", "Failed to resume processing for $bookId: ${e.message}")
            }
        }
    }

    fun stopProcessing(bookId: String) {
        viewModelScope.launch {
            try {
                AppContainer.apiClientManager.getApi().processBook(bookId, restart = true)
            } catch (e: Exception) {
                android.util.Log.w("LibraryViewModel", "Restart before stop failed (proceeding to stop): ${e.message}")
            }

            kotlinx.coroutines.delay(250)

            try {
                val response = AppContainer.apiClientManager.getApi().cancelProcessing(bookId)
                if (response.isSuccessful) {
                    loadBooks()
                } else {
                    android.util.Log.e("LibraryViewModel", "Failed to stop processing for $bookId: ${response.code()} ${response.message()}")
                }
            } catch (e: Exception) {
                android.util.Log.e("LibraryViewModel", "Failed to stop processing for $bookId: ${e.message}")
            }
        }
    }

    fun createReadAloud(bookId: String) {
        val previousBooks = allBooks
        allBooks = allBooks.map { 
            if (it.id == bookId) {
                it.copy(
                    isReadAloudQueued = true,
                    processingStatus = "QUEUED",
                    currentProcessingStage = "Queued",
                    processingProgress = 0f
                )
            } else it
        }
        applyFiltersAndSort()

        viewModelScope.launch {
            try {
                AppContainer.apiClientManager.getApi().processBook(bookId)
            } catch (e: Exception) {
                android.util.Log.e("LibraryViewModel", "Failed to create readaloud for $bookId: ${e.message}")
                withContext(kotlinx.coroutines.Dispatchers.Main) {
                    allBooks = previousBooks
                    applyFiltersAndSort()
                }
            }
        }
    }

    private fun startObservingDownloads() {
        viewModelScope.launch {
            snapshotFlow { com.pekempy.ReadAloudbooks.data.DownloadManager.activeDownloads.toList() }.collect { jobs ->
                val currentIds = jobs.map { it.book.id }.toSet()
                
                val toRemove = downloadingBooks.keys.filter { !currentIds.contains(it) }
                toRemove.forEach { downloadingBooks.remove(it) }

                jobs.forEach { job ->
                    if (job.isCompleted) {
                         removePendingDownload(job.book.id)
                         com.pekempy.ReadAloudbooks.data.DownloadManager.removeJob(job)
                         
                         withContext(kotlinx.coroutines.Dispatchers.Main) {
                             allBooks = allBooks.map {
                                 if (it.id == job.book.id) {
                                     it.copy(
                                        isDownloaded = com.pekempy.ReadAloudbooks.util.DownloadUtils.isBookDownloaded(AppContainer.context.filesDir, it),
                                        isAudiobookDownloaded = com.pekempy.ReadAloudbooks.util.DownloadUtils.isAudiobookDownloaded(AppContainer.context.filesDir, it),
                                        isEbookDownloaded = com.pekempy.ReadAloudbooks.util.DownloadUtils.isEbookDownloaded(AppContainer.context.filesDir, it),
                                        isReadAloudDownloaded = com.pekempy.ReadAloudbooks.util.DownloadUtils.isReadAloudDownloaded(AppContainer.context.filesDir, it)
                                     )
                                 } else it
                             }
                             applyFiltersAndSort()
                            launch {
                                val pm = repository.allBookProgress.first()
                                updateHomeData(pm)
                            }
                         }
                    } else if (job.isFailed) {
                        com.pekempy.ReadAloudbooks.data.DownloadManager.removeJob(job)
                    } else {
                        downloadingBooks[job.book.id] = DownloadStatus(job.progress, job.status)
                    }
                }
            }
        }
    }

    fun loadBooks(forceSync: Boolean = false) {
        // Prevent concurrent syncs: if already syncing and this is not forced, skip.
        // If forced (e.g., manual refresh), allow it to override.
        if (isSyncing && !forceSync) return
        viewModelScope.launch {
            if (isSyncing) return@launch   // double-check inside coroutine (forced may race)
            isSyncing = true
            try {
                // Only show spinner if memory is empty AND we are doing a fresh load
                if (allBooks.isEmpty()) {
                    isLoading = true
                }

                // 1. Instant Local Refresh
                val localBooks = bookRepository.getAllBooksFromLocal()
                if (localBooks.isNotEmpty() || allBooks.isNotEmpty()) {
                    refreshUIWithLocalData(localBooks)
                    isLoading = false // Hide spinner as soon as we have ANY data
                }

                // 2. Connection Check & Sync
                try {
                    android.util.Log.d("LibraryVM", "Calling syncWithServer (force=$forceSync)")
                    bookRepository.syncWithServer(forceSync)
                    isOfflineMode = bookRepository.isOfflineMode

                    // 3. Post-Sync Refresh
                    val updatedLocalBooks = bookRepository.getAllBooksFromLocal()
                    refreshUIWithLocalData(updatedLocalBooks)
                } catch (e: Exception) {
                    android.util.Log.w("LibraryViewModel", "Sync/Connect failed: ${e.message}")
                    isOfflineMode = true
                } finally {
                    isLoading = false
                }
            } finally {
                isSyncing = false
            }
        }
    }

    /**
     * Light-weight refresh that only updates data from the local database
     * without triggering a server sync or showing a loading spinner.
     */
    fun refreshFromLocal() {
        viewModelScope.launch {
            val localBooks = bookRepository.getAllBooksFromLocal()
            refreshUIWithLocalData(localBooks)
            isOfflineMode = bookRepository.isOfflineMode
        }
    }

    private suspend fun refreshUIWithLocalData(localBooks: List<Book>) {
        // Get progress from DataStore
        val progressMap = repository.allBookProgress.first()
        val bookProgress = mutableMapOf<String, Float>()

        progressMap.forEach { (bookId, value) ->
            val up = com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(value)
            if (up != null) {
                bookProgress[bookId] = up.getOverallProgress()
            }
        }
        
        // Merge progress into books
        allBooks = localBooks.map { book ->
            book.copy(progress = bookProgress[book.id] ?: book.progress)
        }
        
        applyFiltersAndSort()
        checkPendingDownloads()
        updateHomeData(progressMap)
    }

    private suspend fun updateHomeData(progressMap: Map<String, String>) {
        val bookTimestamps = mutableMapOf<String, Long>()
        val bookProgress = mutableMapOf<String, Float>()

        android.util.Log.d("LibraryViewModel", "Updating home data. totalBooks=${allBooks.size}")

        progressMap.forEach { (bookId, value) ->
            val up = com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(value)
            if (up != null) {
                bookTimestamps[bookId] = up.lastUpdated
                bookProgress[bookId] = up.getOverallProgress()
            }
        }

        val inProgressBooks = allBooks
            .filter { progressMap.containsKey(it.id) && (it.progress ?: 0f) > 0f && (it.progress ?: 0f) < 0.95f }
            .filter { it.series == null || !ignoredSeries.contains(it.series) }
            .sortedByDescending { bookTimestamps[it.id] ?: 0L }
            .take(10)

        continueReadingBooks = inProgressBooks

        val finishedBooks = allBooks
            .filter { progressMap.containsKey(it.id) && (it.progress ?: 0f) >= 0.95f }
            .sortedByDescending { bookTimestamps[it.id] ?: 0L }

        val nextInSeries = mutableListOf<Book>()
        val seriesNames = allBooks.mapNotNull { it.series }.distinct()
        
        seriesNames.forEach { seriesName ->
            if (ignoredSeries.contains(seriesName)) return@forEach
            
            val seriesBooks = allBooks
                .filter { it.series == seriesName }
                .sortedBy { it.seriesIndex?.toDoubleOrNull() ?: 0.0 }
            
            val latestFinished = seriesBooks.findLast { 
                val progress = progressMap[it.id]?.let { p -> com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(p)?.getOverallProgress() } ?: 0f
                progress >= 0.95f
            }
            
            if (latestFinished != null) {
                val currentIndex = latestFinished.seriesIndex?.toDoubleOrNull() ?: 0.0
                val nextBook = seriesBooks.find {
                    val index = it.seriesIndex?.toDoubleOrNull() ?: -1.0
                    index > currentIndex
                }
                
                if (nextBook != null) {
                    val nextProgress = progressMap[nextBook.id]?.let { p -> com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(p)?.getOverallProgress() } ?: 0f
                    if (nextProgress < 0.05f) {
                        nextInSeries.add(nextBook)
                    }
                }
            }
        }
        continueSeriesBooks = nextInSeries

        val downloaded = allBooks
            .filter { it.isDownloaded }
            .sortedBy { it.title }

        android.util.Log.d("LibraryViewModel", "Found ${downloaded.size} downloaded books for Ready to Read")
        downloadedBooks = downloaded
    }

    
    fun cancelDownload(book: Book) {
        val activeJob = com.pekempy.ReadAloudbooks.data.DownloadManager.activeDownloads.find { it.book.id == book.id }
        val fileNameToDelete = activeJob?.fileName

        removePendingDownload(book.id)
        
        com.pekempy.ReadAloudbooks.data.DownloadManager.cancelDownload(book.id)
        
        downloadingBooks.remove(book.id)
        
        if (fileNameToDelete != null) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val filesDir = AppContainer.context.filesDir
                val bookDir = com.pekempy.ReadAloudbooks.util.DownloadUtils.getBookDir(filesDir, book)
                val file = java.io.File(bookDir, fileNameToDelete)
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    fun downloadBook(book: Book, type: com.pekempy.ReadAloudbooks.data.DownloadManager.DownloadType = com.pekempy.ReadAloudbooks.data.DownloadManager.DownloadType.All) {
        addPendingDownload(book.id)
        downloadingBooks[book.id] = DownloadStatus(0f, "Queued")
        
        com.pekempy.ReadAloudbooks.data.DownloadManager.download(book, AppContainer.context.filesDir, type)
    }

    fun ignoreSeries(seriesName: String) {
        viewModelScope.launch {
            repository.ignoreSeries(seriesName)
            loadBooks(forceSync = false) // Refresh list to apply filter
        }
    }

    fun downloadSeries(seriesName: String) {
        val seriesBooks = allBooks.filter { it.series == seriesName }
        seriesBooks.forEach { book ->
            if (!book.isDownloaded) {
                downloadBook(book)
            }
        }
    }

    fun getNotDownloadedBooksForSeries(seriesName: String): List<Book> =
        allBooks.filter { it.series == seriesName && !it.isDownloaded }
            .sortedBy { it.seriesIndex?.toDoubleOrNull() ?: Double.MAX_VALUE }

    fun setViewMode(mode: ViewMode) {
        currentViewMode = mode
        selectedFilter = null
        resetPagination()
        applyFiltersAndSort()
    }

    fun selectFilter(filter: String) {
        selectedFilter = filter
        resetPagination()
        applyFiltersAndSort()
    }
    
    fun setSort(sort: SortOption) {
        currentSort = sort
        resetPagination()
        applyFiltersAndSort()
    }

    private fun applyFiltersAndSort() {
        var result = if (selectedFilter != null) {
            when (currentViewMode) {
                ViewMode.Authors -> allBooks.filter { it.author == selectedFilter }
                ViewMode.Series -> {
                    if (selectedFilter == "No Series") {
                        allBooks.filter { it.series.isNullOrBlank() }
                    } else {
                        allBooks.filter { it.series == selectedFilter }
                    }
                }
                ViewMode.Collections -> allBooks.filter { it.collection == selectedFilter }
                ViewMode.Processing -> serverProcessingList
                ViewMode.Downloads -> allBooks.filter { downloadingBooks.containsKey(it.id) }
                else -> allBooks
            }
        } else {
            when (currentViewMode) {
                ViewMode.Processing -> serverProcessingList
                ViewMode.Downloads -> allBooks.filter { downloadingBooks.containsKey(it.id) }
                else -> allBooks
            }
        }

        result = applyGlobalFilters(result)

        result = if (currentViewMode == ViewMode.Series && selectedFilter != null) {
            result.sortedWith(compareBy { it.seriesIndex?.toDoubleOrNull() ?: Double.MAX_VALUE })
        } else {
            when (currentSort) {
                SortOption.TitleAsc -> result.sortedBy { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it.title) }
                SortOption.TitleDesc -> result.sortedByDescending { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it.title) }
                SortOption.AuthorAsc -> result.sortedBy { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it.author) }
                SortOption.AuthorDesc -> result.sortedByDescending { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it.author) }
                SortOption.SeriesAsc -> result.sortedBy { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it.series) }
                SortOption.SeriesDesc -> result.sortedByDescending { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it.series) }
                SortOption.AddedAsc -> result.sortedBy { it.addedDate }
                SortOption.AddedDesc -> result.sortedByDescending { it.addedDate }
            }
        }
        
        
        books = result.take((currentPage + 1) * LIMIT)
    }

    private fun applyGlobalFilters(baseList: List<Book>): List<Book> {
        var result = baseList
        if (filterHasAudiobook) result = result.filter { it.hasAudiobook }
        if (filterHasEbook) result = result.filter { it.hasEbook }
        if (filterHasReadAloud) result = result.filter { it.hasReadAloud }
        if (filterDownloaded) result = result.filter { it.isDownloaded }
        if (filterCanCreateReadAloud) {
            result = result.filter { !it.hasReadAloud && it.hasEbook && it.hasAudiobook && !it.isReadAloudQueued }
        }

        if (searchQuery.isNotBlank()) {
            val query = searchQuery.trim().lowercase()
            result = result.filter { book ->
                book.title.lowercase().contains(query) ||
                (book.series?.lowercase()?.contains(query) == true) ||
                book.author.lowercase().contains(query) ||
                (book.narrator?.lowercase()?.contains(query) == true)
            }
        }
        return result
    }
    
    private fun getFilteredMasterList(): List<Book> {
        return applyGlobalFilters(allBooks)
    }

    fun getUniqueAuthors(): List<String> {
        val allAuthors = getFilteredMasterList().map { it.author }.distinct().sortedBy { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it) }
        return allAuthors.take((currentPage + 1) * LIMIT)
    }

    fun getUniqueSeries(): List<String> {
        val masterList = getFilteredMasterList()
        val series = masterList.mapNotNull { it.series }.filter { it.isNotBlank() }.distinct().sortedBy { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it) }.toMutableList()
        
        if (masterList.any { it.series.isNullOrBlank() }) {
            series.add(0, "No Series")
        }
        
        return series.take((currentPage + 1) * LIMIT)
    }

    fun getUniqueCollections(): List<String> {
        val allCollections = getFilteredMasterList().mapNotNull { it.collection }.filter { it.isNotBlank() }.distinct().sortedBy { com.pekempy.ReadAloudbooks.util.StringUtils.normalizeTitle(it) }
        return allCollections.take((currentPage + 1) * LIMIT)
    }

    fun getCoversForAuthor(author: String): List<com.pekempy.ReadAloudbooks.ui.components.CategoryCover> {
        return allBooks.filter { it.author == author }
            .sortedByDescending { it.isDownloaded }
            .mapNotNull { book -> book.coverUrl?.let { com.pekempy.ReadAloudbooks.ui.components.CategoryCover(it, book.isDownloaded) } }
            .distinctBy { it.url }
            .take(4)
    }

    fun getCoversForSeries(series: String): List<com.pekempy.ReadAloudbooks.ui.components.CategoryCover> {
        val targetBooks = if (series == "No Series") {
            allBooks.filter { it.series.isNullOrBlank() }
        } else {
            allBooks.filter { it.series == series }
        }
        return targetBooks
            .sortedByDescending { it.isDownloaded }
            .mapNotNull { book -> book.coverUrl?.let { com.pekempy.ReadAloudbooks.ui.components.CategoryCover(it, book.isDownloaded) } }
            .distinctBy { it.url }
            .take(4)
    }

    fun getCoversForCollection(collection: String): List<com.pekempy.ReadAloudbooks.ui.components.CategoryCover> {
        return allBooks.filter { it.collection == collection }
            .sortedByDescending { it.isDownloaded }
            .mapNotNull { book -> book.coverUrl?.let { com.pekempy.ReadAloudbooks.ui.components.CategoryCover(it, book.isDownloaded) } }
            .distinctBy { it.url }
            .take(4)
    }

    fun isAuthorDownloaded(author: String): Boolean {
        return allBooks.filter { it.author == author }.any { it.isDownloaded }
    }

    fun isSeriesDownloaded(series: String): Boolean {
        val targetBooks = if (series == "No Series") {
            allBooks.filter { it.series.isNullOrBlank() }
        } else {
            allBooks.filter { it.series == series }
        }
        return targetBooks.any { it.isDownloaded }
    }

    fun isCollectionDownloaded(collection: String): Boolean {
        return allBooks.filter { it.collection == collection }.any { it.isDownloaded }
    }

    fun markAsFinished(book: Book) {
        viewModelScope.launch {
            // Get current progress if any to preserve metadata, or create new
            val currentProgressStr = repository.getBookProgress(book.id).first()
            val baseProgress = com.pekempy.ReadAloudbooks.data.UnifiedProgress.fromString(currentProgressStr)
                ?: com.pekempy.ReadAloudbooks.data.UnifiedProgress(
                    chapterIndex = 0,
                    elementId = null,
                    audioTimestampMs = 0L,
                    scrollPercent = 0f,
                    lastUpdated = System.currentTimeMillis(),
                    totalChapters = 1
                )
            
            // Set to max progress
            val finishedProgress = baseProgress.copy(
                chapterIndex = baseProgress.totalChapters.coerceAtLeast(1) - 1,
                scrollPercent = 1.0f,
                audioTimestampMs = baseProgress.totalDurationMs,
                lastUpdated = System.currentTimeMillis()
            )
            
            repository.saveBookProgress(book.id, finishedProgress.toString())
            
            // Immediately attempt server sync if online
            try {
                if (!bookRepository.isOfflineMode) {
                    AppContainer.apiClientManager.getApi().updatePosition(book.id, finishedProgress.toPosition())
                }
            } catch (e: Exception) {
                android.util.Log.w("LibraryVM", "Failed to sync markAsFinished to server: ${e.message}")
            }
            
            loadBooks()
        }
    }

    fun markAsUnread(book: Book) {
        viewModelScope.launch {
            // Setting to 0 with a NEW timestamp so it wins over server progress in next sync
            val resetProgress = com.pekempy.ReadAloudbooks.data.UnifiedProgress(
                chapterIndex = 0,
                elementId = null,
                audioTimestampMs = 0L,
                scrollPercent = 0f,
                lastUpdated = System.currentTimeMillis(),
                totalChapters = 1
            )
            
            repository.saveBookProgress(book.id, resetProgress.toString())
            
            // Immediately attempt server sync if online
            try {
                if (!bookRepository.isOfflineMode) {
                    AppContainer.apiClientManager.getApi().updatePosition(book.id, resetProgress.toPosition())
                }
            } catch (e: Exception) {
                android.util.Log.w("LibraryVM", "Failed to sync markAsUnread to server: ${e.message}")
            }
            
            loadBooks()
        }
    }

    fun deleteProgress(bookId: String) {
        viewModelScope.launch {
            repository.deleteBookProgress(bookId)
            loadBooks()
        }
    }
}
