package com.pekempy.ReadAloudbooks.util

import com.pekempy.ReadAloudbooks.data.Book
import com.pekempy.ReadAloudbooks.data.api.ApiClientManager
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

object DownloadUtils {
    
    fun sanitize(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    fun getBookDir(filesDir: File, book: Book): File {
        val authorPart = sanitize(book.author)
        val seriesPart = book.series?.let { sanitize(it) }
        
        return if (seriesPart != null) {
            File(File(filesDir, authorPart), seriesPart)
        } else {
            File(filesDir, authorPart)
        }
    }

    fun getBaseFileName(book: Book): String {
        val indexPart = book.seriesIndex?.let { it.padStart(2, '0') }
        return if (indexPart != null) {
            sanitize("$indexPart - ${book.title}")
        } else {
            sanitize(book.title)
        }
    }

    fun isAudiobookDownloaded(filesDir: File, book: Book): Boolean {
        val bookDir = getBookDir(filesDir, book)
        val baseFileName = getBaseFileName(book)
        return File(bookDir, "$baseFileName.m4b").exists()
    }

    fun isEbookDownloaded(filesDir: File, book: Book): Boolean {
        val bookDir = getBookDir(filesDir, book)
        val baseFileName = getBaseFileName(book)
        return File(bookDir, "$baseFileName.epub").exists()
    }

    fun getCoverFile(filesDir: File, book: Book): File {
        // Use book UUID as filename so every book has a unique cover regardless of
        // author/series. The old path (filesDir/{author}/cover.webp) was shared by all
        // books with the same author — last download clobbered every other book's cover.
        val coverDir = File(filesDir, "covers")
        coverDir.mkdirs()
        return File(coverDir, "${book.id}.webp")
    }

    fun isCoverDownloaded(filesDir: File, book: Book): Boolean {
        return getCoverFile(filesDir, book).exists()
    }

    fun isReadAloudDownloaded(filesDir: File, book: Book): Boolean {
        val bookDir = getBookDir(filesDir, book)
        val baseFileName = getBaseFileName(book)
        return File(bookDir, "$baseFileName (readaloud).epub").exists()
    }

    fun isBookDownloaded(filesDir: File, book: Book): Boolean {
        val aExists = isAudiobookDownloaded(filesDir, book)
        val eExists = isEbookDownloaded(filesDir, book)
        val rExists = isReadAloudDownloaded(filesDir, book)
        
        // Logs removed to reduce noise
        // if (aExists || eExists || rExists) {
        //     android.util.Log.d("DownloadUtils", "Found downloaded content for ${book.title}: Audio=$aExists, Ebook=$eExists, ReadAloud=$rExists")
        //     val bookDir = getBookDir(filesDir, book)
        //     android.util.Log.d("DownloadUtils", "Book directory: ${bookDir.absolutePath}")
        // }
        
        return aExists || eExists || rExists
    }

    suspend fun downloadFile(
        downloadClient: okhttp3.OkHttpClient,
        url: String,
        file: File,
        onProgress: (Float) -> Unit
    ) {
        var serverHash: String? = null
        val existingSize = if (file.exists()) file.length() else 0L

        val request = Request.Builder()
            .url(url)
            .apply {
                if (existingSize > 0) {
                    addHeader("Range", "bytes=$existingSize-")
                }
            }
            .build()

        var computedHash: String? = null

        downloadClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                if (response.code == 416) {
                    android.util.Log.w("DownloadUtils", "416 Range Not Satisfiable for ${file.name}. Deleting and retrying.")
                    if (file.exists()) file.delete()
                    throw Exception("Range not satisfiable (416). File potentially changed on server.")
                }
                throw Exception("Unexpected code $response")
            }

            serverHash = response.header("X-Storyteller-Hash")

            val body = response.body ?: throw Exception("Empty body")
            val contentLength = body.contentLength()
            val isResume = response.code == 206
            val totalSize = if (isResume) contentLength + existingSize else contentLength

            // For fresh (non-resumed) downloads, compute hash on-the-fly to avoid re-reading file
            val digest = if (serverHash != null && !isResume)
                java.security.MessageDigest.getInstance("SHA-256") else null

            FileOutputStream(file, isResume).use { output ->
                val input = body.byteStream()
                val buffer = ByteArray(128 * 1024)
                var bytesRead: Int
                var totalBytesRead = existingSize

                while (input.read(buffer).also { bytesRead = it } != -1) {
                    output.write(buffer, 0, bytesRead)
                    digest?.update(buffer, 0, bytesRead)
                    totalBytesRead += bytesRead
                    if (totalSize > 0) {
                        onProgress(totalBytesRead.toFloat() / totalSize)
                    }
                }
            }

            if (digest != null) {
                computedHash = digest.digest().joinToString("") { "%02x".format(it) }
            }
        }

        if (serverHash != null && computedHash != null) {
            // Fresh download: verified on-the-fly
            if (!computedHash!!.equals(serverHash, ignoreCase = true)) {
                android.util.Log.e("DownloadUtils", "Hash FAILED for ${file.name}: expected $serverHash got $computedHash")
                file.delete()
                throw java.io.IOException("Hash verification failed")
            }
            android.util.Log.i("DownloadUtils", "Hash OK for ${file.name}")
        } else if (serverHash != null && file.exists()) {
            // Resumed download: must re-read full file (unavoidable)
            try {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val hash = file.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var n: Int
                    while (input.read(buffer).also { n = it } != -1) digest.update(buffer, 0, n)
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
                if (!hash.equals(serverHash, ignoreCase = true)) {
                    android.util.Log.e("DownloadUtils", "Hash FAILED (resume) for ${file.name}")
                    file.delete()
                    throw java.io.IOException("Hash verification failed (resume)")
                }
                android.util.Log.i("DownloadUtils", "Hash OK (resume) for ${file.name}")
            } catch (e: java.io.IOException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("DownloadUtils", "Hash check skipped: ${e.message}")
            }
        }
    }
}
