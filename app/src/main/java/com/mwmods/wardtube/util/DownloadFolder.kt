// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.mwmods.wardtube.R
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Where downloads are saved: Download/WardTube (the default), or a folder the person picked with the system's folder
 * picker, reached through the Storage Access Framework. Inside a picked folder the same sort folders are used, and only
 * those are listed, so picking a folder that already holds other things does not fill the Library with them.
 *
 * Kept in a small file and not in the preferences: the download service is another process and must see a change at
 * once. Line 1 is the folder in use (empty = default), the lines after it are folders used before, so that their files
 * stay in the Library.
 */
object DownloadFolder {

    private const val FILE = "download_folders"
    private const val PART = ".part"

    private val SORT_FOLDERS = setOf(
        DownloadStore.FOLDER_VIDEOS, DownloadStore.FOLDER_AUDIO, DownloadStore.FOLDER_LYRICS, DownloadStore.FOLDER_FILES,
    )

    private fun lines(context: Context): List<String> =
        runCatching { File(context.filesDir, FILE).readLines() }.getOrDefault(emptyList())

    /** The person has answered the "where to save" question (or chosen in the settings). */
    fun isDecided(context: Context): Boolean = File(context.filesDir, FILE).exists()

    /** The picked folder in use; null = Download/WardTube. */
    fun current(context: Context): Uri? = lines(context).firstOrNull()?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }

    fun useDefault(context: Context) = write(context, "")

    /** Keeps the access to [tree] after a restart and saves there from now on. False when the phone refuses. */
    fun use(context: Context, tree: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(
            tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        write(context, tree.toString())
    }.isSuccess

    private fun write(context: Context, current: String) {
        val others = lines(context).filter { it.isNotBlank() && it != current }.distinct()
        val tmp = File(context.filesDir, "$FILE.tmp")
        tmp.writeText((listOf(current) + others).joinToString("\n"))
        if (!tmp.renameTo(File(context.filesDir, FILE))) throw IOException("Could not save the choice")
    }

    /** The folder in use, in words a person knows. */
    fun label(context: Context): String {
        val tree = current(context) ?: return "Download/${DownloadStore.FOLDER}"
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return tree.toString()
        if (tree.authority == "com.android.externalstorage.documents") {
            val volume = id.substringBefore(':')
            val path = id.substringAfter(':', "")
            val where = context.getString(if (volume == "primary") R.string.folderInternal else R.string.folderSdCard)
            return if (path.isEmpty()) where else "$where/$path"
        }
        return id.substringAfterLast('/')
    }

    // ---- Saving ----

    /**
     * A new, still hidden file for [name] in [subFolder] of [tree]: (the file, its folder). [finishFile] gives it its
     * name. Throws when the folder is gone (deleted, memory card removed).
     */
    fun createFile(context: Context, tree: Uri, subFolder: String, name: String): Pair<Uri, Uri> {
        val resolver = context.contentResolver
        val dir = synchronized(this) {
            val top = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            children(context, tree, top).firstOrNull { it.isDirectory && it.name == subFolder }?.uri
                ?: DocumentsContract.createDocument(resolver, top, Document.MIME_TYPE_DIR, subFolder)
                ?: throw IOException("Could not create the folder")
        }
        val file = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", ".$name$PART")
            ?: throw IOException("Could not create the file")
        return file to dir
    }

    /** The file is complete: renamed to [name], or "name (1)" when that is taken. Returns its new address. */
    fun finishFile(context: Context, tree: Uri, file: Uri, dir: Uri, name: String): Uri = synchronized(this) {
        val taken = children(context, tree, dir).mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var free = name
        var index = 1
        while (free.lowercase(Locale.ROOT) in taken) free = "$base (${index++})$ext"
        DocumentsContract.renameDocument(context.contentResolver, file, free) ?: file
    }

    // ---- Listing ----

    private class Child(
        val uri: Uri, val name: String, val mimeType: String, val size: Long, val modified: Long,
    ) {
        val isDirectory get() = mimeType == Document.MIME_TYPE_DIR
    }

    private fun children(context: Context, tree: Uri, dir: Uri): List<Child> {
        val from = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(dir))
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
        val result = ArrayList<Child>()
        context.contentResolver.query(from, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                result += Child(
                    DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), name,
                    c.getString(2) ?: "application/octet-stream", c.getLong(3), c.getLong(4),
                )
            }
        }
        return result
    }

    /** The files of every picked folder, the one in use and the earlier ones. A folder that cannot be read is skipped. */
    fun list(context: Context): List<DownloadItem> = lines(context).filter { it.isNotBlank() }.distinct().flatMap { text ->
        runCatching {
            val tree = Uri.parse(text)
            val top = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            children(context, tree, top).filter { it.isDirectory && it.name in SORT_FOLDERS }.flatMap { dir ->
                children(context, tree, dir.uri)
                    .filter { !it.isDirectory && !it.name.startsWith(".") && it.size > 0 }
                    .map { file ->
                        DownloadItem(
                            // Below zero, so never the same as a MediaStore row.
                            id = -1L - (file.uri.toString().hashCode().toLong() and 0xffffffffL),
                            uri = file.uri,
                            name = file.name,
                            mimeType = file.mimeType,
                            sizeBytes = file.size,
                            dateAddedSec = file.modified / 1000,
                            path = null,
                            searchKey = DownloadStore.normalizeForSearch(file.name),
                            folder = dir.name,
                        )
                    }
            }
        }.getOrDefault(emptyList())
    }
}
