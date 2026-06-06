package com.example.viewmodel

import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.api.*
import com.example.data.AppDatabase
import com.example.data.DownloadHistory
import com.example.utils.DownloaderHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.regex.Pattern

sealed interface DownloadUiState {
    object Idle : DownloadUiState
    data class Analyzing(val message: String) : DownloadUiState
    data class Downloading(val progress: Int, val title: String) : DownloadUiState
    data class Success(val historyItem: DownloadHistory) : DownloadUiState
    data class Error(val message: String) : DownloadUiState
}

data class ChatMessage(
    val text: String,
    val isUser: Boolean,
    val timestamp: Long = System.currentTimeMillis()
)

class MediaViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getDatabase(application)
    private val downloadDao = db.downloadDao()

    val downloadHistoryList: StateFlow<List<DownloadHistory>> = downloadDao.getAllDownloads()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _uiState = MutableStateFlow<DownloadUiState>(DownloadUiState.Idle)
    val uiState: StateFlow<DownloadUiState> = _uiState.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(
        listOf(
            ChatMessage(
                text = "Halo! Saya adalah AI Downloader Assistant. Jika Anda kesulitan mendownload dari TikTok, IG, atau YouTube, paste linknya di sini atau tanyakan sesuatu!",
                isUser = false
            )
        )
    )
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages.asStateFlow()

    private val _isChatLoading = MutableStateFlow(false)
    val isChatLoading: StateFlow<Boolean> = _isChatLoading.asStateFlow()

    // Configuration
    private val _selectedEndpoint = MutableStateFlow("https://api.cobalt.tools/")
    val selectedEndpoint: StateFlow<String> = _selectedEndpoint.asStateFlow()

    val availableEndpoints = listOf(
        "https://api.cobalt.tools/",
        "https://cobalt-api.macedon.moe/",
        "https://cobalt.api.ryb.my/"
    )

    private val cobaltService: CobaltApiService by lazy {
        retrofit2.Retrofit.Builder()
            .baseUrl("https://localhost/") // Dummy, URL is dynamic
            .addConverterFactory(retrofit2.converter.moshi.MoshiConverterFactory.create())
            .build()
            .create(CobaltApiService::class.java)
    }

    fun setEndpoint(url: String) {
        _selectedEndpoint.value = url
    }

    // Attempt to extract file from Clipboard automatically
    fun getClipboardUrl(context: Context): String {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        if (clipboard.hasPrimaryClip()) {
            val description = clipboard.primaryClipDescription
            val hasText = description?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) == true ||
                          description?.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) == true
            if (hasText) {
                val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                if (text.startsWith("http://") || text.startsWith("https://")) {
                    return text.trim()
                }
            }
        }
        return ""
    }

    fun deleteHistoryItem(item: DownloadHistory) {
        viewModelScope.launch(Dispatchers.IO) {
            // Delete actual local file if exists
            item.localUri?.let { path ->
                val file = File(path)
                if (file.exists()) {
                    file.delete()
                }
            }
            downloadDao.deleteDownload(item)
        }
    }

    // Main downloader workflow
    fun startExtractionAndDownload(inputUrl: String, customTitle: String = "") {
        val trimmedUrl = inputUrl.trim()
        if (trimmedUrl.isEmpty()) {
            _uiState.value = DownloadUiState.Error("Masukkan URL yang valid dahulu!")
            return
        }

        _uiState.value = DownloadUiState.Analyzing("Sedang menganalisa link...")

        viewModelScope.launch {
            try {
                // 1. Check if Google Drive Link
                val driveId = extractGoogleDriveId(trimmedUrl)
                if (driveId != null) {
                    processGoogleDriveDownload(driveId, customTitle)
                    return@launch
                }

                // 2. Check if a direct media path is entered
                if (isDirectMediaUrl(trimmedUrl)) {
                    processDirectMediaDownload(trimmedUrl, customTitle)
                    return@launch
                }

                // 3. Use Cobalt API for social video links
                val endpoint = _selectedEndpoint.value
                val platformName = detectPlatform(trimmedUrl)

                val request = CobaltRequest(url = trimmedUrl)
                
                _uiState.value = DownloadUiState.Analyzing("Menghubungi server ekstraksi ($platformName)...")

                val response = withContext(Dispatchers.IO) {
                    try {
                        cobaltService.extractMedia(endpoint, request)
                    } catch (e: Exception) {
                        null
                    }
                }

                if (response == null) {
                    // Try to use Gemini model as a backup to extract source from page HTML!
                    _uiState.value = DownloadUiState.Analyzing("Server ekstraksi sibuk. Mengaktifkan AI Ekstraktor...")
                    val aiExtractedUrl = attemptAiPageExtraction(trimmedUrl)
                    if (aiExtractedUrl != null) {
                        processDirectMediaDownload(aiExtractedUrl, if (customTitle.isNotEmpty()) customTitle else "AI_Download_${System.currentTimeMillis()}")
                    } else {
                        _uiState.value = DownloadUiState.Error("Gagal menghubungi server ekstraksi. Silakan coba ganti server ekstraksi di Pengaturan atau gunakan AI chat.")
                    }
                    return@launch
                }

                if (response.status == "error") {
                    _uiState.value = DownloadUiState.Error("Error Server: ${response.text ?: "Gagal mengekstrak video"}")
                    return@launch
                }

                // Check stream/redirect url
                val downloadUrl = response.url ?: response.picker?.firstOrNull()?.url
                if (downloadUrl.isNullOrEmpty()) {
                    _uiState.value = DownloadUiState.Error("Tidak ada link download yang ditemukan pada respon.")
                    return@launch
                }

                val title = if (customTitle.isNotEmpty()) customTitle else "Media_${System.currentTimeMillis()}"
                
                // Let's trigger download
                triggerFileDownload(
                    downloadUrl = downloadUrl,
                    origUrl = trimmedUrl,
                    title = title,
                    platform = platformName,
                    mediaType = "video"
                )

            } catch (e: Exception) {
                _uiState.value = DownloadUiState.Error("Terjadi kesalahan: ${e.localizedMessage}")
            }
        }
    }

    private fun isDirectMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.endsWith(".mp4") || lower.endsWith(".mp3") || lower.endsWith(".m4a") ||
               lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
               lower.endsWith(".gif") || lower.endsWith(".webm")
    }

    private fun detectPlatform(url: String): String {
        val lower = url.lowercase()
        return when {
            lower.contains("tiktok.com") -> "TikTok"
            lower.contains("instagram.com") || lower.contains("instagr.am") -> "Instagram"
            lower.contains("youtube.com") || lower.contains("youtu.be") -> "YouTube"
            lower.contains("drive.google.com") -> "Google Drive"
            else -> "Website"
        }
    }

    private fun extractGoogleDriveId(url: String): String? {
        val pattern = "(?:https?:\\/\\/)?(?:drive|docs)\\.google\\.com\\/(?:file\\/d\\/|open\\?id=|uc\\?id=)([a-zA-Z0-9_-]{25,35})"
        val compiled = Pattern.compile(pattern)
        val matcher = compiled.matcher(url)
        if (matcher.find()) {
            return matcher.group(1)
        }
        return null
    }

    // Google Drive direct download link build
    private fun processGoogleDriveDownload(driveId: String, customTitle: String) {
        val directDownloadUrl = "https://docs.google.com/uc?id=$driveId&export=download"
        val title = if (customTitle.isNotEmpty()) customTitle else "Drive_File_$driveId"
        
        viewModelScope.launch {
            triggerFileDownload(
                downloadUrl = directDownloadUrl,
                origUrl = "https://drive.google.com/file/d/$driveId/view",
                title = title,
                platform = "Google Drive",
                mediaType = "other"
            )
        }
    }

    private suspend fun processDirectMediaDownload(url: String, customTitle: String) {
        val title = if (customTitle.isNotEmpty()) customTitle else "Media_${System.currentTimeMillis()}"
        val plat = detectPlatform(url)
        val type = if (url.contains(".mp3") || url.contains(".m4a")) "audio" else "video"
        triggerFileDownload(
            downloadUrl = url,
            origUrl = url,
            title = title,
            platform = plat,
            mediaType = type
        )
    }

    private suspend fun triggerFileDownload(
        downloadUrl: String,
        origUrl: String,
        title: String,
        platform: String,
        mediaType: String
    ) {
        _uiState.value = DownloadUiState.Downloading(0, title)

        val file = DownloaderHelper.downloadFile(
            context = getApplication(),
            url = downloadUrl,
            suggestedFileName = title,
            onProgress = { progress ->
                _uiState.value = DownloadUiState.Downloading(progress, title)
            }
        )

        if (file != null && file.exists()) {
            val item = DownloadHistory(
                origUrl = origUrl,
                title = title,
                mediaType = mediaType,
                downloadUrl = downloadUrl,
                source = platform,
                localUri = file.absolutePath
            )
            val insertedId = withContext(Dispatchers.IO) {
                downloadDao.insertDownload(item)
            }
            val finalItem = item.copy(id = insertedId.toInt())
            _uiState.value = DownloadUiState.Success(finalItem)
        } else {
            _uiState.value = DownloadUiState.Error("Gagal mendownload content media dari link tersebut. Pastikan jaringan stabil.")
        }
    }

    // Let's implement an intelligent fallback scrapers via Gemini!
    private suspend fun attemptAiPageExtraction(url: String): String? = withContext(Dispatchers.IO) {
        try {
            // First we fetch the web page body headers/source snippet using okhttp client
            val client = OkHttpClient.Builder()
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url(url).build()
            val response = client.newCall(request).execute()
            if (!response.isSuccessful) return@withContext null

            val rawHtml = response.body?.string() ?: return@withContext null
            // We just grab the first 8000 characters to prevent overloading token limit
            val chunk = if (rawHtml.length > 10000) rawHtml.substring(0, 10000) else rawHtml

            val prompt = """
                Analisa cuplikan HTML berikut untuk video url: $url.
                Temukan tautan langsung ke media file mp4, webm, m3u8 atau cdn stream yang bisa diunduh.
                HTML Source:
                $chunk
                
                Kembalikan respon hanya dalam format JSON murni:
                {
                  "download_url": "TAUTAN_YANG_DITEMUKAN"
                }
                Jika tidak ada tautan video langsung, kembalikan json kosong {"download_url": ""}.
            """.trimIndent()

            val aiResponse = GeminiClient.getGeminiResponse(prompt)
            if (aiResponse.contains("download_url")) {
                // Parse simple json returning url
                val regex = "\"download_url\"\\s*:\\s*\"([^\"]+)\"".toRegex()
                val match = regex.find(aiResponse)
                val direct = match?.groupValues?.get(1)
                if (!direct.isNullOrEmpty() && direct.startsWith("http")) {
                    return@withContext direct
                }
            }
            null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    // AI Assist Chat Interface
    fun sendChatMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        val userMsg = ChatMessage(text = trimmed, isUser = true)
        _chatMessages.value = _chatMessages.value + userMsg
        _isChatLoading.value = true

        viewModelScope.launch {
            val systemIns = """
                Anda adalah AI Downloader Assistant di aplikasi Media Downloader.
                Tugas Anda adalah membantu pengguna mendownload video/lagu/file dari TikTok (tanpa watermark), Instagram, YouTube, Google Drive, dll.
                Berikan penjelasan ramah dalam bahasa Indonesia.
                Bantu mereka mencari solusi jika link mereka gagal diunduh atau ajari cara menyalin link yang benar di berbagai aplikasi sosmed.
                Gunakan bahasa yang sopan, santai dan berikan format petunjuk terperinci modern yang mudah dimengerti.
            """.trimIndent()

            val reply = GeminiClient.getGeminiResponse(trimmed, systemInstruction = systemIns)
            _chatMessages.value = _chatMessages.value + ChatMessage(text = reply, isUser = false)
            _isChatLoading.value = false
        }
    }

    fun clearUiState() {
        _uiState.value = DownloadUiState.Idle
    }
}
