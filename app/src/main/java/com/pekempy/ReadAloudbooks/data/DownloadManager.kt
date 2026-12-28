package com.pekempy.ReadAloudbooks.data

import androidx.compose.runtime.*
import com.pekempy.ReadAloudbooks.data.api.AppContainer
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

data class DownloadJob(
    val book: Book,
    val fileName: String,
    val totalFiles: Int,
    val currentFileIndex: Int,
    var progress: Float = 0f,
    var status: String = "",
    var isFailed: Boolean = false,
    var isCompleted: Boolean = false
)

object DownloadManager {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val downloadSemaphore = Semaphore(3)
    
    var activeDownloads = mutableStateListOf<DownloadJob>()
        private set
    
    private val activeJobs = mutableMapOf<String, Job>()

    enum class DownloadType { Audio, Ebook, ReadAloud, All }

    fun cancelDownload(bookId: String) {
        activeJobs[bookId]?.cancel()
        activeJobs.remove(bookId)
        scope.launch(Dispatchers.Main) {
            activeDownloads.removeAll { it.book.id == bookId }
        }
    }

    fun cancelProcessing(bookId: String) {
        scope.launch {
            try {
                AppContainer.apiClientManager.getApi().cancelProcessing(bookId)
                android.util.Log.d("DownloadManager", "Cancelled server processing for book: $bookId")
            } catch (e: Exception) {
                android.util.Log.w("DownloadManager", "Failed to cancel server processing: ${e.message}")
            }
            
            cancelDownload(bookId)
        }
    }

    fun downloadAll(book: Book, filesDir: File) {
        download(book, filesDir, DownloadType.All)
    }

    fun download(book: Book, filesDir: File, type: DownloadType) {
        scope.launch(Dispatchers.Main) {
            if (activeDownloads.any { it.book.id == book.id && !it.isCompleted && !it.isFailed }) return@launch

            val baseFileName = com.pekempy.ReadAloudbooks.util.DownloadUtils.getBaseFileName(book)
            val bookDir = com.pekempy.ReadAloudbooks.util.DownloadUtils.getBookDir(filesDir, book)
            bookDir.mkdirs()

            val downloads = mutableListOf<Pair<String, File>>()
            val hasReadAloud = book.hasReadAloud && !book.syncedUrl.isNullOrBlank()
            
            var shouldDownloadAudio = false
            var shouldDownloadEbook = false
            var shouldDownloadReadAloud = false
            
            // Respect user's format selection
            when (type) {
                DownloadType.All -> {
                    shouldDownloadAudio = book.hasAudiobook
                    shouldDownloadEbook = book.hasEbook
                    shouldDownloadReadAloud = hasReadAloud
                }
                DownloadType.Audio -> {
                    shouldDownloadAudio = book.hasAudiobook
                }
                DownloadType.Ebook -> {
                    shouldDownloadEbook = book.hasEbook
                }
                DownloadType.ReadAloud -> {
                    shouldDownloadReadAloud = hasReadAloud
                }
            }

            if (shouldDownloadAudio) book.audiobookUrl?.takeIf { it.isNotBlank() }?.let { downloads.add(it to File(bookDir, "$baseFileName.m4b")) }
            if (shouldDownloadEbook) book.ebookUrl?.takeIf { it.isNotBlank() }?.let { downloads.add(it to File(bookDir, "$baseFileName.epub")) }
            if (shouldDownloadReadAloud) book.syncedUrl?.takeIf { it.isNotBlank() }?.let { downloads.add(it to File(bookDir, "$baseFileName (readaloud).epub")) }
            
            val coverFile = com.pekempy.ReadAloudbooks.util.DownloadUtils.getCoverFile(filesDir, book)
            if (!coverFile.exists()) {
                (book.audiobookCoverUrl ?: book.coverUrl)?.takeIf { it.isNotBlank() }?.let { 
                    coverFile.parentFile?.mkdirs()
                    downloads.add(it to coverFile)
                }
            }

            if (downloads.isEmpty()) return@launch

            val jobData = DownloadJob(
                book = book,
                fileName = downloads.first().second.name,
                totalFiles = downloads.size,
                currentFileIndex = 0,
                status = "Queued"
            )
            activeDownloads.removeAll { it.book.id == book.id }
            activeDownloads.add(jobData)

            val downloadJob = launch(Dispatchers.IO) {
                val apiManager = AppContainer.apiClientManager
                val client = apiManager.downloadClient ?: return@launch

                downloadSemaphore.withPermit {
                    var successCount = 0
                    downloads.forEachIndexed { index, (url, destFile) ->
                        withContext(Dispatchers.Main) {
                            val jobIndex = activeDownloads.indexOfFirst { it.book.id == book.id }
                            if (jobIndex != -1) {
                                activeDownloads[jobIndex] = activeDownloads[jobIndex].copy(
                                    fileName = destFile.name,
                                    currentFileIndex = index,
                                    status = "Downloading ${index + 1}/${downloads.size}: ${destFile.name}",
                                    progress = 0f
                                )
                            }
                        }

                        if (!isActive) return@forEachIndexed

                        try {
                            com.pekempy.ReadAloudbooks.util.DownloadUtils.downloadFile(client, url, destFile) { progress ->
                                launch(Dispatchers.Main) {
                                    val currentIndex = activeDownloads.indexOfFirst { it.book.id == book.id }
                                    if (currentIndex != -1) {
                                        activeDownloads[currentIndex] = activeDownloads[currentIndex].copy(progress = progress)
                                    }
                                }
                            }
                            successCount++
                        } catch (e: Exception) {
                            android.util.Log.e("DownloadManager", "Download failed for ${book.title} (file ${destFile.name}): ${e.message}", e)
                            withContext(Dispatchers.Main) {
                                val currentIndex = activeDownloads.indexOfFirst { it.book.id == book.id }
                                if (currentIndex != -1) {
                                    activeDownloads[currentIndex] = activeDownloads[currentIndex].copy(isFailed = true, status = "Failed: ${e.message}")
                                }
                            }
                            if (e is CancellationException) throw e
                            return@forEachIndexed 
                        }
                    }

                    withContext(Dispatchers.Main) {
                        val finalIndex = activeDownloads.indexOfFirst { it.book.id == book.id }
                        if (finalIndex != -1) {
                            activeDownloads[finalIndex] = activeDownloads[finalIndex].copy(
                                isCompleted = true,
                                status = "Completed",
                                progress = 1f
                            )
                        }
                    }
                }
            }
            
            activeJobs[book.id] = downloadJob
            
            downloadJob.invokeOnCompletion { 
                 scope.launch(Dispatchers.Main) {
                     activeJobs.remove(book.id)
                 }
            }
        }
    }

    fun removeJob(job: DownloadJob) {
        scope.launch(Dispatchers.Main) {
            activeDownloads.remove(job)
        }
    }
}
