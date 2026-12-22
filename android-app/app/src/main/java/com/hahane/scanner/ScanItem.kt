package com.hahane.scanner

data class ScanItem(
    val isbn: String,
    val title: String = "",
    val author: String = "",
    val publisher: String = "",
    val pages: Int = 0,
    val coverUrl: String = "",
    val time: Long = 0L
)
