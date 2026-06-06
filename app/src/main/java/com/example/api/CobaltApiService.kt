package com.example.api

import retrofit2.http.Body
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Url

data class CobaltRequest(
    val url: String,
    val videoQuality: String = "720",
    val audioFormat: String = "mp3",
    val isNoTTWatermark: Boolean = true,
    val downloadMode: String = "video"
)

data class CobaltResponse(
    val status: String? = null, // e.g. "stream", "redirect", "error", "success"
    val url: String? = null,
    val text: String? = null, // error description if status == "error"
    val picker: List<CobaltPickerItem>? = null
)

data class CobaltPickerItem(
    val url: String? = null,
    val type: String? = null,
    val text: String? = null
)

interface CobaltApiService {
    @POST
    @Headers("Accept: application/json", "Content-Type: application/json")
    suspend fun extractMedia(
        @Url apiEndpoint: String,
        @Body request: CobaltRequest
    ): CobaltResponse
}
