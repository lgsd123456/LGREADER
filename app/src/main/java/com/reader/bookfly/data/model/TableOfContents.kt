package com.reader.bookfly.data.model

data class TocEntry(
    val title: String,
    val pageIndex: Int,
    val level: Int = 0,
    val children: List<TocEntry> = emptyList()
)
