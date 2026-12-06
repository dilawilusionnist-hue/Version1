package com.example.model

data class GalleryPhoto(
  val id: String,
  val filePath: String,
  val timestampMillis: Long,
  val isPerformancePhoto: Boolean,
  val originalFilePath: String? = null,
)
