package com.opencadcloud.bench

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/** SAF grants access only to the saved drawing library, never accounts or recent caches. */
class DrawingDocumentsProvider : DocumentsProvider() {
    private val library
        get() = DrawingLibrary(File(requireNotNull(context).filesDir, "drawings"))

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(
                projection
                    ?: arrayOf(
                        Root.COLUMN_ROOT_ID,
                        Root.COLUMN_DOCUMENT_ID,
                        Root.COLUMN_TITLE,
                        Root.COLUMN_FLAGS,
                        Root.COLUMN_MIME_TYPES,
                        Root.COLUMN_ICON,
                    )
            )
            .apply {
                val row = newRow()
                columnNames.forEach { key ->
                    row.add(
                        key,
                        when (key) {
                            Root.COLUMN_ROOT_ID -> "drawings"
                            Root.COLUMN_DOCUMENT_ID -> "root"
                            Root.COLUMN_TITLE ->
                                requireNotNull(context).let {
                                    it.applicationInfo.loadLabel(it.packageManager).toString()
                                }
                            Root.COLUMN_FLAGS ->
                                Root.FLAG_SUPPORTS_CREATE or
                                    Root.FLAG_LOCAL_ONLY or
                                    Root.FLAG_SUPPORTS_IS_CHILD
                            Root.COLUMN_MIME_TYPES ->
                                "image/vnd.dwg\napplication/acad\napplication/octet-stream"
                            Root.COLUMN_ICON -> R.mipmap.ic_launcher
                            else -> null
                        },
                    )
                }
            }

    private fun cursor(projection: Array<out String>?) =
        MatrixCursor(
            projection
                ?: arrayOf(
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE,
                    Document.COLUMN_FLAGS,
                    Document.COLUMN_SIZE,
                    Document.COLUMN_LAST_MODIFIED,
                )
        )

    private fun add(cursor: MatrixCursor, file: File) {
        val id = library.id(file)
        val row = cursor.newRow()
        cursor.columnNames.forEach { key ->
            row.add(
                key,
                when (key) {
                    Document.COLUMN_DOCUMENT_ID -> id
                    Document.COLUMN_DISPLAY_NAME -> if (id == "root") AppLanguage.libraryTitle(requireNotNull(context)) else file.name
                    Document.COLUMN_MIME_TYPE ->
                        if (file.isDirectory) Document.MIME_TYPE_DIR else "image/vnd.dwg"
                    Document.COLUMN_FLAGS ->
                        if (file.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE
                        else Document.FLAG_SUPPORTS_WRITE
                    Document.COLUMN_SIZE -> if (file.isFile) file.length() else null
                    Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                    else -> null
                },
            )
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val file = library.file(documentId)
        if (!file.exists()) throw FileNotFoundException()
        return cursor(projection).apply { add(this, file) }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor =
        cursor(projection).apply { library.entries(parentDocumentId).forEach { add(this, it) } }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        val file = library.file(documentId)
        if (!file.isFile || !file.extension.equals("dwg", true)) throw FileNotFoundException()
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String =
        library.id(
            library.create(parentDocumentId, displayName, mimeType == Document.MIME_TYPE_DIR)
        )

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = library.file(parentDocumentId).toPath()
        val child = library.file(documentId).toPath()
        return child != parent && child.startsWith(parent)
    }
}
