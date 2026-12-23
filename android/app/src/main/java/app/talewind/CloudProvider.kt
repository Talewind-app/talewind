package app.talewind

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import okhttp3.Request
import uniffi.talewind_core.CloudClient
import uniffi.talewind_core.CloudException
import uniffi.talewind_core.CloudKind
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import kotlin.concurrent.thread

/** A file or folder in one of the [CloudAccounts]. Its id says all of this, so most questions need no network. */
data class CloudDoc(val kind: CloudKind, val isFolder: Boolean, val path: String) {
    val id get() = "${kind.name}:${if (isFolder) "d" else "f"}:$path"
    val name get() = path.substringAfterLast('/').ifEmpty { kind.label }
    val uri: Uri get() = DocumentsContract.buildDocumentUri(CloudProvider.AUTHORITY, id)

    fun holds(other: CloudDoc) = isFolder && kind == other.kind && other.path.startsWith("$path/")

    companion object {
        fun top(kind: CloudKind) = CloudDoc(kind, true, "")

        fun of(id: String): CloudDoc? {
            val (kind, type, path) = id.split(':', limit = 3).takeIf { it.size == 3 } ?: return null
            return CloudDoc(CloudKind.entries.firstOrNull { it.name == kind } ?: return null, type == "d", path)
        }

        /** Null for other apps' files. */
        fun of(uri: Uri): CloudDoc? =
            if (uri.authority == CloudProvider.AUTHORITY) of(DocumentsContract.getDocumentId(uri)) else null
    }
}

/** Shows the signed-in Dropbox and pCloud accounts as drives in Android's folder picker, to read from. */
class CloudProvider : DocumentsProvider() {
    private val app: TalewindApp get() = (context as Context).talewind

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        app.clouds.accounts.value.forEach { (kind, account) ->
            cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, kind.name)
                .add(Root.COLUMN_DOCUMENT_ID, CloudDoc.top(kind).id)
                .add(Root.COLUMN_TITLE, kind.label)
                .add(Root.COLUMN_SUMMARY, account.ifEmpty { "Talewind" })
                .add(Root.COLUMN_ICON, R.drawable.ic_cloud)
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
        }
        cursor.setNotificationUri(app.contentResolver, DocumentsContract.buildRootsUri(AUTHORITY))
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val doc = doc(documentId)
        val size = if (doc.isFolder) 0 else asking { client(doc).file(doc.path).size }
        return MatrixCursor(projection ?: DOC_COLUMNS).also { add(it, doc, size) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val parent = doc(parentDocumentId)
        val cursor = MatrixCursor(projection ?: DOC_COLUMNS)
        try {
            client(parent).list(parent.path).forEach { add(cursor, CloudDoc(parent.kind, it.isFolder, it.path), it.size) }
        } catch (e: CloudException) {
            cursor.extras = problem(e.message)
        } catch (e: FileNotFoundException) {
            cursor.extras = problem(e.message)
        }
        return cursor
    }

    private fun problem(why: String?) = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, why) }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = CloudDoc.of(parentDocumentId) ?: return false
        return CloudDoc.of(documentId)?.let(parent::holds) == true
    }

    /** Lets the picker open inside a drive instead of where it was last. */
    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path {
        val child = doc(childDocumentId)
        val from = parentDocumentId?.let(::doc) ?: CloudDoc.top(child.kind)
        if (from != child && !from.holds(child)) throw FileNotFoundException(childDocumentId)
        val ids = ArrayList<String>()
        var at = child
        while (at != from) {
            ids.add(0, at.id)
            at = CloudDoc(at.kind, true, at.path.substringBeforeLast('/'))
        }
        ids.add(0, from.id)
        return DocumentsContract.Path(if (parentDocumentId == null) child.kind.name else null, ids)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        val doc = doc(documentId)
        val url = asking { client(doc).downloadUrl(doc.path) }
        val call = app.http.newCall(Request.Builder().url(url).build())
        signal?.setOnCancelListener { call.cancel() }
        val (from, to) = ParcelFileDescriptor.createReliablePipe()
        thread(name = "cloud file") {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("No answer")
                    // Not closed here: the pipe has to say whether this was all of the file.
                    body.byteStream().copyTo(FileOutputStream(to.fileDescriptor))
                }
                to.close()
            } catch (e: IOException) {
                runCatching { to.closeWithError(e.message ?: "Cut off") }
            }
        }
        return from
    }

    private fun doc(id: String) = CloudDoc.of(id) ?: throw FileNotFoundException(id)

    private fun client(doc: CloudDoc): CloudClient =
        app.clouds.client(doc.kind) ?: throw FileNotFoundException("Sign in to ${doc.kind.label} in Talewind's settings.")

    /** Android only passes this kind of exception on to other apps. */
    private inline fun <T> asking(action: () -> T): T = try {
        action()
    } catch (e: CloudException) {
        throw FileNotFoundException(e.message)
    }

    private fun add(cursor: MatrixCursor, doc: CloudDoc, size: Long) {
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, doc.id)
            .add(Document.COLUMN_DISPLAY_NAME, doc.name)
            .add(Document.COLUMN_MIME_TYPE, if (doc.isFolder) Document.MIME_TYPE_DIR else mimeType(doc.name))
            .add(Document.COLUMN_SIZE, if (doc.isFolder) null else size)
            .add(Document.COLUMN_LAST_MODIFIED, null)
            .add(Document.COLUMN_FLAGS, 0)
    }

    private fun mimeType(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    companion object {
        const val AUTHORITY = "app.talewind.cloud"
        private val ROOT_COLUMNS =
            arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS)
        private val DOC_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}
