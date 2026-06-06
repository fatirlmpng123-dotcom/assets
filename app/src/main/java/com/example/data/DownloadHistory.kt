package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.io.Serializable

@Entity(tableName = "downloads")
data class DownloadHistory(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val origUrl: String,
    val title: String,
    val mediaType: String, // e.g. "video", "audio", "photo"
    val downloadUrl: String,
    val timestamp: Long = System.currentTimeMillis(),
    val source: String, // e.g. "TikTok", "Instagram", "YouTube", "Drive", "Other"
    val author: String = "",
    val duration: String = "",
    val localUri: String? = null
) : java.io.Serializable
