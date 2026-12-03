package com.reader.bookfly.ui.screens.library

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.reader.bookfly.data.model.Book
import com.reader.bookfly.data.model.BookFormat
import com.reader.bookfly.data.repository.BookRepository
import com.reader.bookfly.util.FileUtils
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class LibraryTab { ALL, RECENT, FAVORITES }
enum class SortOrder { RECENT, TITLE, AUTHOR, DATE_ADDED }

@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val bookRepository: BookRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _currentTab = MutableStateFlow(LibraryTab.ALL)
    val currentTab: StateFlow<LibraryTab> = _currentTab.asStateFlow()

    private val _sortOrder = MutableStateFlow(SortOrder.RECENT)
    val sortOrder: StateFlow<SortOrder> = _sortOrder.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isSearchActive = MutableStateFlow(false)
    val isSearchActive: StateFlow<Boolean> = _isSearchActive.asStateFlow()

    private val _isGridView = MutableStateFlow(true)
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    val books: StateFlow<List<Book>> = combine(
        _currentTab,
        _sortOrder,
        _searchQuery
    ) { tab, sort, query ->
        Triple(tab, sort, query)
    }.flatMapLatest { (tab, sort, query) ->
        val baseFlow = when {
            query.isNotBlank() -> bookRepository.searchBooks(query)
            tab == LibraryTab.RECENT -> bookRepository.getRecentBooks()
            tab == LibraryTab.FAVORITES -> bookRepository.getFavoriteBooks()
            else -> bookRepository.getAllBooks()
        }
        baseFlow.map { books ->
            when (sort) {
                SortOrder.RECENT -> books.sortedByDescending { it.lastReadTimestamp }
                SortOrder.TITLE -> books.sortedBy { it.title.lowercase() }
                SortOrder.AUTHOR -> books.sortedBy { it.author.lowercase() }
                SortOrder.DATE_ADDED -> books.sortedByDescending { it.addedTimestamp }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setTab(tab: LibraryTab) {
        _currentTab.value = tab
    }

    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun toggleSearch() {
        _isSearchActive.value = !_isSearchActive.value
        if (!_isSearchActive.value) {
            _searchQuery.value = ""
        }
    }

    fun toggleViewMode() {
        _isGridView.value = !_isGridView.value
    }

    fun importBook(uri: Uri, grantFlags: Int = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    // Some URIs don't support persistent permissions.
                    val takeFlags = grantFlags and (
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                    if (takeFlags != 0) {
                        context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                    }
                } catch (_: Exception) {
                }

                val fileInfo = FileUtils.getFileInfo(context, uri)
                if (fileInfo.format == BookFormat.UNKNOWN) return@withContext

                val localUri = FileUtils.copyBookToLocalStorage(context, uri, fileInfo)
                val existing = bookRepository.getBookByUri(localUri)
                if (existing != null) return@withContext

                val book = Book(
                    title = fileInfo.name.substringBeforeLast("."),
                    uri = localUri,
                    format = fileInfo.format,
                    fileSize = fileInfo.size
                )
                bookRepository.insertBook(book)
            }
        }
    }

    fun deleteBook(book: Book) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                bookRepository.deleteBook(book)
            }
        }
    }

    fun toggleFavorite(book: Book) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                bookRepository.toggleFavorite(book.id, !book.isFavorite)
            }
        }
    }
}
