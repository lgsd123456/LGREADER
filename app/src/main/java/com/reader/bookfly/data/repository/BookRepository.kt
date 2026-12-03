package com.reader.bookfly.data.repository

import com.reader.bookfly.data.db.BookDao
import com.reader.bookfly.data.model.Book
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BookRepository @Inject constructor(
    private val bookDao: BookDao
) {
    fun getAllBooks(): Flow<List<Book>> = bookDao.getAllBooks()

    fun getRecentBooks(): Flow<List<Book>> = bookDao.getRecentBooks()

    fun getFavoriteBooks(): Flow<List<Book>> = bookDao.getFavoriteBooks()

    fun searchBooks(query: String): Flow<List<Book>> = bookDao.searchBooks(query)

    suspend fun getBookById(id: Long): Book? = bookDao.getBookById(id)

    suspend fun getBookByUri(uri: String): Book? = bookDao.getBookByUri(uri)

    suspend fun insertBook(book: Book): Long = bookDao.insertBook(book)

    suspend fun updateBook(book: Book) = bookDao.updateBook(book)

    suspend fun deleteBook(book: Book) = bookDao.deleteBook(book)

    suspend fun updateReadingProgress(bookId: Long, page: Int, progress: Float) {
        bookDao.updateReadingProgress(bookId, page, progress, System.currentTimeMillis())
    }

    suspend fun updateReadingProgressWithOffset(bookId: Long, page: Int, offset: Float, progress: Float) {
        bookDao.updateReadingProgressWithOffset(bookId, page, offset, progress, System.currentTimeMillis())
    }

    suspend fun toggleFavorite(bookId: Long, isFavorite: Boolean) {
        bookDao.updateFavorite(bookId, isFavorite)
    }
}
