package com.reader.bookfly.ui.screens.bookdetail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.reader.bookfly.data.model.Book
import com.reader.bookfly.data.repository.BookRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class BookDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val bookRepository: BookRepository
) : ViewModel() {

    private val bookId: Long = savedStateHandle["bookId"] ?: 0L

    private val _book = MutableStateFlow<Book?>(null)
    val book: StateFlow<Book?> = _book.asStateFlow()

    init {
        viewModelScope.launch {
            _book.value = bookRepository.getBookById(bookId)
        }
    }

    fun toggleFavorite() {
        viewModelScope.launch {
            _book.value?.let { book ->
                bookRepository.toggleFavorite(book.id, !book.isFavorite)
                _book.value = book.copy(isFavorite = !book.isFavorite)
            }
        }
    }

    fun deleteBook(onDeleted: () -> Unit) {
        viewModelScope.launch {
            _book.value?.let { book ->
                bookRepository.deleteBook(book)
                onDeleted()
            }
        }
    }
}
