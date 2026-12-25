package io.github.yuroyami.kitetorrent.sample

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.DocumentDiskIo
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import java.io.FileNotFoundException
import java.io.IOException

/** A folder that the user has picked with ACTION_OPEN_DOCUMENT_TREE. */
class Folder(private val resolver: ContentResolver, private val tree: Uri) {
    private val top = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    fun diskFor(torrent: TorrentInfo): DiskIo {
        val known = HashMap<Int, Uri>()
        return DocumentDiskIo(torrent.storage) { file, forWriting ->
            fun document() = synchronized(known) {
                known[file] ?: find(torrent.files[file].path.split('/'), forWriting)?.also { known[file] = it }
            }
            fun open() = document()?.let { resolver.openFileDescriptor(it, "rw") }
            fun openAnew(): ParcelFileDescriptor? {
                synchronized(known) { known.remove(file) }
                return open()
            }
            // The user may have deleted it since. What is thrown then depends on the provider.
            try {
                open()
            } catch (_: FileNotFoundException) {
                openAnew()
            } catch (_: IllegalArgumentException) {
                openAnew()
            } catch (_: SecurityException) {
                openAnew()
            }
        }
    }

    /** The document at [path] below the folder. With [create] it and the folders to it are made. */
    private fun find(path: List<String>, create: Boolean): Uri? {
        var at = top
        for ((i, name) in path.withIndex()) {
            val type = if (i < path.lastIndex) Document.MIME_TYPE_DIR else "application/octet-stream"
            at = child(at, name) ?: if (!create) return null else {
                val made = DocumentsContract.createDocument(resolver, at, type, name) ?: throw IOException("cannot make $name")
                if (child(at, name) == null) { // the provider gave it another name, and would do so each time
                    DocumentsContract.deleteDocument(resolver, made)
                    throw IOException("a file here cannot be called $name")
                }
                made
            }
        }
        return at
    }

    private fun child(folder: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(folder))
        resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            while (it.moveToNext()) {
                if (it.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))
            }
        }
        return null
    }
}
