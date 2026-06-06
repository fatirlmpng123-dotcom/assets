package com.example.utils

import android.content.Context
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

object DownloaderHelper {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun downloadFile(
        context: Context,
        url: String,
        suggestedFileName: String,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url).build()
            val response = client.newCall(request).execute()

            if (!response.isSuccessful) return@withContext null

            val body = response.body ?: return@withContext null
            val contentLength = body.contentLength()
            val inputStream: InputStream = body.byteStream()

            // Determine appropriate file extension
            val contentType = response.header("Content-Type") ?: ""
            var extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(contentType) ?: ""
            if (extension.isEmpty()) {
                if (url.contains(".mp4") || contentType.contains("video/mp4")) {
                    extension = "mp4"
                } else if (url.contains(".mp3") || contentType.contains("audio/mpeg") || contentType.contains("audio/mp3")) {
                    extension = "mp3"
                } else {
                    extension = "mp4" // Default to mp4 for media
                }
            }

            // Sanitise file name
            var cleanedName = suggestedFileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            if (cleanedName.isEmpty()) {
                cleanedName = "download_${System.currentTimeMillis()}"
            }
            val finalFileName = if (cleanedName.endsWith(".$extension", ignoreCase = true)) {
                cleanedName
            } else {
                "$cleanedName.$extension"
            }

            // Create download directory
            val downloadDir = File(context.filesDir, "media_downloads")
            if (!downloadDir.exists()) {
                downloadDir.mkdirs()
            }

            val outputFile = File(downloadDir, finalFileName)
            val outputStream = FileOutputStream(outputFile)

            val buffer = ByteArray(8192)
            var bytesRead: Int
            var totalBytesRead: Long = 0

            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                outputStream.write(buffer, 0, bytesRead)
                totalBytesRead += bytesRead
                if (contentLength > 0) {
                    val progress = ((totalBytesRead * 100) / contentLength).toInt()
                    withContext(Dispatchers.Main) {
                        onProgress(progress)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        onProgress(-1) // Indeterminate progress
                    }
                }
            }

            outputStream.flush()
            outputStream.close()
            inputStream.close()

            outputFile
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
