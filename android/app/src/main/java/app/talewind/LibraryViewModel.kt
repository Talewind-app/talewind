package app.talewind

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.talewind_core.Book
import uniffi.talewind_core.BookFilter
import uniffi.talewind_core.Folder
import uniffi.talewind_core.Shelf
import uniffi.talewind_core.SortBy

data class LibraryUi(
    /** The folder on screen; null at the top level. */
    val folder: Folder? = null,
    val shelf: Shelf = Shelf(emptyList(), emptyList()),
    /** Opened from their own menu, instead of being in the way of the books being listened to. */
    val clouds: List<CloudShelf> = emptyList(),
    /** Null while not searching. */
    val query: String? = null,
    val filter: BookFilter = BookFilter.ALL,
    val sort: SortBy = SortBy.RECENT,
    val books: Set<Long> = emptySet(),
    val folders: Set<Long> = emptySet(),
    /** Files read so far while importing. */
    val importing: Int? = null,
) {
    /** Selected books, in the order shown. */
    val selectedBooks: List<Book> get() = shelf.books.filter { it.id in books }
    val selectedFolders: List<Folder> get() = shelf.folders.filter { it.id in folders }
    val selecting get() = books.isNotEmpty() || folders.isNotEmpty()
}

/** The library screen: folders, sorting, searching, importing and what can be done with a selection. */
class LibraryViewModel(private val app: Application) : AndroidViewModel(app) {
    private val lib = app.library
    private val settings = app.talewind.settings
    private val _ui = MutableStateFlow(LibraryUi())
    val ui: StateFlow<LibraryUi> = _ui
    val message = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch { app.talewind.libraryChanges.collect { load() } }
        // How far a download is doesn't matter here, only that there is one.
        viewModelScope.launch { app.talewind.downloads.states.map { it.keys }.distinctUntilChanged().drop(1).collect { load() } }
    }

    private fun load() {
        val s = _ui.value
        val folder = s.folder?.let { lib.folder(it.id) }
        val sort = settings.now.sortIn(folder?.id)
        val clouds = app.talewind.linked.cloudShelves()
        val shelf = if (folder != null) {
            lib.shelf(folder.id, sort, s.filter, s.query.orEmpty())
        } else {
            val downloads = app.talewind.downloads.states.value.keys.toList()
            lib.mainShelf(clouds.filter { it.apart }.map { it.folder.id }, downloads, sort, s.filter, s.query.orEmpty())
        }
        val books = shelf.books.mapTo(HashSet()) { it.id }
        val folders = shelf.folders.mapTo(HashSet()) { it.id }
        _ui.value = s.copy(folder = folder, sort = sort, shelf = shelf, clouds = clouds, books = s.books intersect books, folders = s.folders intersect folders)
    }

    private fun changed() = app.talewind.libraryChanged()

    fun openFolder(folder: Folder?) {
        _ui.update { it.copy(folder = folder, query = null, books = emptySet(), folders = emptySet()) }
        load()
    }

    /** From the menu, which is there with a filter on too. */
    fun openCloud(shelf: CloudShelf) {
        _ui.update { it.copy(filter = BookFilter.ALL) }
        openFolder(shelf.folder)
    }

    /** Leaves the selection, then the search, then the folder. */
    fun back() {
        val s = _ui.value
        when {
            s.selecting -> clearSelection()
            s.query != null -> search(null)
            else -> openFolder(s.folder?.parentId?.let(lib::folder))
        }
    }

    fun search(query: String?) { _ui.update { it.copy(query = query) }; load() }
    fun filter(filter: BookFilter) { _ui.update { it.copy(filter = filter) }; load() }

    fun sort(by: SortBy) {
        settings.update { if (_ui.value.folder == null) it.copy(rootSort = by) else it.copy(folderSort = by) }
        load()
    }

    fun toggle(book: Book) = _ui.update { it.copy(books = if (book.id in it.books) it.books - book.id else it.books + book.id) }
    fun toggle(folder: Folder) = _ui.update { it.copy(folders = if (folder.id in it.folders) it.folders - folder.id else it.folders + folder.id) }
    fun selectAll() = _ui.update { s -> s.copy(books = s.shelf.books.mapTo(HashSet()) { it.id }, folders = s.shelf.folders.mapTo(HashSet()) { it.id }) }
    fun clearSelection() = _ui.update { it.copy(books = emptySet(), folders = emptySet()) }

    fun importFiles(uris: List<Uri>) = import { folder, progress -> Importer.importFiles(app, uris, folder, progress) }

    /** Adds a folder to the one on screen, and keeps checking it for new books. */
    fun linkFolder(tree: Uri) = app.talewind.linked.add(tree, _ui.value.folder?.id)

    private fun import(work: (Long?, (Int) -> Unit) -> Int) {
        if (_ui.value.importing != null) return
        val folder = _ui.value.folder?.id
        _ui.update { it.copy(importing = 0) }
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching { work(folder) { n -> _ui.update { it.copy(importing = n) } } }.getOrNull()
            }
            _ui.update { it.copy(importing = null) }
            if (count == null) message.value = "Couldn't read all of the files."
            if (count == 0) message.value = "No audio files found."
            changed()
        }
    }

    fun createFolder(name: String, withSelection: Boolean) {
        val s = _ui.value
        val id = lib.createFolder(name, s.folder?.id)
        if (withSelection) moveSelection(id) else changed()
    }

    fun folderPaths(): List<Folder> = lib.folderPaths()

    fun moveSelection(to: Long?) {
        val s = _ui.value
        lib.moveItems(s.books.toList(), s.folders.toList(), to)
        clearSelection()
        changed()
    }

    fun download() {
        _ui.value.selectedBooks.filter { it.downloadable }.forEach { app.talewind.downloads.request(it.id) }
        clearSelection()
    }

    fun removeDownloads() {
        _ui.value.books.forEach(app.talewind.downloads::remove)
        clearSelection()
    }

    fun setFinished(finished: Boolean) = onBooks { lib.setFinished(it, finished, System.currentTimeMillis() / 1000) }
    fun jumpToStart() = onBooks { lib.jumpToStart(it, System.currentTimeMillis() / 1000) }

    private fun onBooks(action: (List<Long>) -> Unit) {
        val ids = _ui.value.books.toList()
        // The player would save its own place over the change.
        ids.forEach { app.talewind.unloadBook?.invoke(it) }
        action(ids)
        clearSelection()
        changed()
        sendProgress(ids)
    }

    /** Tells the server right away about changes to its books. */
    private fun sendProgress(ids: List<Long>) {
        app.talewind.backgroundScope.launch {
            ids.forEach { id -> runCatching { lib.book(id)?.let(app.talewind.servers::clientFor)?.pushProgress(lib, id) } }
            changed()
        }
    }

    fun rename(book: Book, title: String, author: String) {
        lib.renameBook(book.id, title, author.trim().ifEmpty { null })
        clearSelection()
        changed()
    }

    fun rename(folder: Folder, name: String) {
        lib.renameFolder(folder.id, name)
        clearSelection()
        changed()
    }

    fun combine(title: String) {
        val ids = _ui.value.selectedBooks.map { it.id }
        ids.forEach { app.talewind.unloadBook?.invoke(it) }
        val book = lib.combine(ids, title)
        if (book == null) {
            message.value = "These books can't be combined."
            return
        }
        ids.firstOrNull { Covers.has(app, it) }?.let { Covers.copy(app, it, book.id) }
        ids.filter { it != book.id }.forEach { Covers.delete(app, it) }
        clearSelection()
        changed()
    }

    fun splitVolume(book: Book) {
        app.talewind.unloadBook?.invoke(book.id)
        lib.splitVolume(book.id)
        Covers.delete(app, book.id)
        clearSelection()
        changed()
    }

    /** Removes the selection. `withContents` says whether books inside the selected folders go too. */
    fun deleteSelection(withContents: Boolean) {
        val s = _ui.value
        s.books.forEach { app.talewind.unloadBook?.invoke(it); lib.deleteBook(it); Covers.delete(app, it); app.talewind.downloads.forget(it) }
        s.folders.forEach { f ->
            lib.deleteFolder(f, withContents).forEach { app.talewind.unloadBook?.invoke(it); Covers.delete(app, it); app.talewind.downloads.forget(it) }
        }
        clearSelection()
        changed()
    }
}

/** It plays from the phone only after a download. */
val Book.downloadable get() = server != null || cloud

val Book.isVolume get() = uri.startsWith("volume:")
