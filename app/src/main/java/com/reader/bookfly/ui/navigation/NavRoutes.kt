package com.reader.bookfly.ui.navigation

sealed class NavRoutes(val route: String) {
    data object Library : NavRoutes("library")
    data object Reader : NavRoutes("reader/{bookId}") {
        fun createRoute(bookId: Long) = "reader/$bookId"
    }
    data object BookDetail : NavRoutes("book_detail/{bookId}") {
        fun createRoute(bookId: Long) = "book_detail/$bookId"
    }
}
