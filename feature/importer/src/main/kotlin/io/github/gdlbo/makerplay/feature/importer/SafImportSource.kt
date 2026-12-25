package io.github.gdlbo.makerplay.feature.importer

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.runBlocking

/**
 * SAF tree scan over [DocumentsContract] cursors: one query for the root and
 * one per directory, with every column the walk needs in the projection.
 * Rows are snapshotted before recursing or invoking the discovery callback,
 * so no cursor stays open across a suspension point.
 */
class SafImportSource(
    private val context: Context,
    private val treeUri: Uri,
) : ImportSource {
    private var selectedRootName: String? = null

    override val rootName: String?
        get() = selectedRootName

    override fun entries(): List<ImportEntry> = runBlocking { scanEntries {} }

    override suspend fun scanEntries(
        onEntryDiscovered: suspend (ImportEntry) -> Unit,
    ): List<ImportEntry> {
        val rootDocumentId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (error: Exception) {
            throw ImportFailure("The selected folder is no longer available.", error)
        }
        val root = queryDocuments(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId),
            "The selected folder is no longer available.",
        ).firstOrNull()
            ?: throw ImportFailure("The selected folder is no longer available.")
        if (root.mimeType != DocumentsContract.Document.MIME_TYPE_DIR) {
            throw ImportFailure("The selected item is not a folder.")
        }
        selectedRootName = root.name
        val entries = ArrayList<ImportEntry>()
        val visitedDirectories = HashSet<String>()
        walk(rootDocumentId, prefix = "", depth = 0, visitedDirectories, entries, onEntryDiscovered)
        return entries
    }

    private suspend fun walk(
        directoryDocumentId: String,
        prefix: String,
        depth: Int,
        visitedDirectories: MutableSet<String>,
        entries: MutableList<ImportEntry>,
        onEntryDiscovered: suspend (ImportEntry) -> Unit,
    ) {
        if (depth > MAX_DEPTH) throw ImportFailure("The selected folder is nested too deeply.")
        if (!visitedDirectories.add(directoryDocumentId)) {
            throw ImportFailure("The selected folder contains a directory cycle.")
        }
        val children = queryDocuments(
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, directoryDocumentId),
            "A directory in the selected folder could not be read.",
        )
        children.forEach { child ->
            val name =
                child.name ?: throw ImportFailure("The selected folder contains an unnamed file.")
            validateProviderName(name)
            val relativePath = if (prefix.isEmpty()) name else "$prefix/$name"
            when {
                child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR -> walk(
                    child.documentId ?: throw unsupportedDocument(),
                    relativePath,
                    depth + 1,
                    visitedDirectories,
                    entries,
                    onEntryDiscovered,
                )

                !child.mimeType.isNullOrEmpty() -> {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri,
                        child.documentId ?: throw unsupportedDocument(),
                    )
                    val entry = ImportEntry(
                        relativePath = relativePath,
                        size = child.size,
                        open = {
                            try {
                                context.contentResolver.openInputStream(uri)
                            } catch (error: Exception) {
                                throw ImportFailure("A game file could not be opened.", error)
                            } ?: throw ImportFailure("A game file could not be opened.")
                        },
                    )
                    entries += entry
                    onEntryDiscovered(entry)
                }

                else -> throw unsupportedDocument()
            }
        }
    }

    private fun queryDocuments(uri: Uri, failureMessage: String): List<SafDocument> {
        val cursor = try {
            context.contentResolver.query(uri, PROJECTION, null, null, null)
        } catch (error: Exception) {
            throw ImportFailure(failureMessage, error)
        } ?: throw ImportFailure(failureMessage)
        return try {
            cursor.use {
                val documentIdIndex =
                    it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeTypeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                // Size is the one column a provider may omit; it reads as 0.
                val sizeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (documentIdIndex < 0 || nameIndex < 0 || mimeTypeIndex < 0) {
                    throw ImportFailure(failureMessage)
                }
                val documents = ArrayList<SafDocument>()
                while (it.moveToNext()) {
                    documents += SafDocument(
                        documentId = it.stringOrNull(documentIdIndex),
                        name = it.stringOrNull(nameIndex),
                        mimeType = it.stringOrNull(mimeTypeIndex),
                        size = if (sizeIndex < 0 || it.isNull(sizeIndex)) {
                            0L
                        } else {
                            runCatching { it.getLong(sizeIndex) }.getOrDefault(0L)
                                .coerceAtLeast(0L)
                        },
                    )
                }
                documents
            }
        } catch (failure: ImportFailure) {
            throw failure
        } catch (error: Exception) {
            throw ImportFailure(failureMessage, error)
        }
    }

    private fun Cursor.stringOrNull(index: Int): String? =
        if (isNull(index)) null else getString(index)

    private fun unsupportedDocument(): ImportFailure =
        ImportFailure("The selected folder contains an unsupported document.")

    private fun validateProviderName(name: String) {
        if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name) {
            throw ImportFailure("The selected folder contains an unsafe file name.")
        }
    }

    private data class SafDocument(
        val documentId: String?,
        val name: String?,
        val mimeType: String?,
        val size: Long,
    )

    private companion object {
        const val MAX_DEPTH = 64
        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
    }
}
