package com.reader.bookfly

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import com.reader.bookfly.data.model.Book
import com.reader.bookfly.data.model.BookFormat
import com.reader.bookfly.data.repository.BookRepository
import com.reader.bookfly.ui.navigation.AppNavigation
import com.reader.bookfly.ui.navigation.NavRoutes
import com.reader.bookfly.ui.theme.BookFlyTheme
import com.reader.bookfly.util.FileUtils
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var bookRepository: BookRepository

    private val pendingBookId = MutableStateFlow<Long?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            BookFlyTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val navController = rememberNavController()
                    val pendingBookIdState by pendingBookId.collectAsState()

                    // Navigate to reader if opened from external file
                    LaunchedEffect(pendingBookIdState) {
                        pendingBookIdState?.let { bookId ->
                            navController.navigate(NavRoutes.Reader.createRoute(bookId)) {
                                popUpTo(NavRoutes.Library.route)
                            }
                            pendingBookId.value = null
                        }
                    }

                    AppNavigation(navController = navController)
                }
            }
        }

        processIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processIncomingIntent(intent)
    }

    private fun processIncomingIntent(intent: Intent?) {
        lifecycleScope.launch {
            handleIncomingIntent(intent)?.let { bookId ->
                pendingBookId.value = bookId
            }
        }
    }

    /**
     * Handle an incoming VIEW intent. Imports the book if needed and returns its ID.
     */
    private suspend fun handleIncomingIntent(intent: Intent?): Long? = withContext(Dispatchers.IO) {
        if (intent == null) return@withContext null
        if (intent.action != Intent.ACTION_VIEW) return@withContext null

        val uri = intent.data ?: return@withContext null

        // Take persistent permission if possible
        try {
            val takeFlags = intent.flags and (
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
            if (takeFlags != 0) {
                contentResolver.takePersistableUriPermission(uri, takeFlags)
            }
        } catch (_: Exception) { }

        try {
            val fileInfo = FileUtils.getFileInfo(this@MainActivity, uri)

            // Check if it's a supported format
            if (fileInfo.format == BookFormat.UNKNOWN) return@withContext null

            val localUri = FileUtils.copyBookToLocalStorage(this@MainActivity, uri, fileInfo)
            val existing = bookRepository.getBookByUri(localUri)
            if (existing != null) {
                existing.id
            } else {
                val book = Book(
                    title = fileInfo.name.substringBeforeLast("."),
                    uri = localUri,
                    format = fileInfo.format,
                    fileSize = fileInfo.size
                )
                bookRepository.insertBook(book)
            }
        } catch (_: Exception) {
            null
        }
    }
}
