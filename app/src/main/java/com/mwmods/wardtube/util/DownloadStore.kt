// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.util

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.annotation.RequiresApi
import android.provider.MediaStore
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What the Library filter sorts files by. [OTHER] (an unknown extension) only shows under "All". */
enum class MediaCategory { VIDEO, AUDIO, LYRICS, OTHER }

private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "3gp")
private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "opus", "ogg", "flac", "wav")

/** One file in the Library. */
data class DownloadItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    /** Absolute path; only filled on Android 9 and older, where files are deleted from disk directly. */
    val path: String?,
    /** [name] normalised once, so typing in the search field does not recompute it per key press. */
    val searchKey: String,
    /**
     * The sort folder of Download/WardTube the file sits in (`فيديوهات`, `أصوات`, `كلمات`, `ملفات`); empty for the main
     * folder and when the system did not say where the file is.
     */
    val folder: String = "",
) {
    val extensionUpper: String
        get() = if (name.contains('.')) name.substringAfterLast('.').uppercase(Locale.ROOT) else ""

    /** A subtitle / lyrics file: text, not media, so the Library shows a document icon instead of a play button. */
    val isSubtitle: Boolean
        get() = name.endsWith(".srt", ignoreCase = true) || name.endsWith(".lrc", ignoreCase = true)

    /** Video, audio or lyrics: decided by the extension first, then by the type the system recorded. */
    val category: MediaCategory
        get() {
            if (isSubtitle) return MediaCategory.LYRICS
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when {
                ext in VIDEO_EXTENSIONS || mimeType.startsWith("video/") -> MediaCategory.VIDEO
                ext in AUDIO_EXTENSIONS || mimeType.startsWith("audio/") -> MediaCategory.AUDIO
                else -> MediaCategory.OTHER
            }
        }
}

/** How [DownloadStore.rename] ended. */
sealed interface RenameResult {
    /** The file has its new name (the Library should be read again: the system may have added " (1)" to it). */
    object Done : RenameResult

    object Failed : RenameResult

    /** The app does not own the file (it came from an earlier install): [sender] asks the person; null = cannot ask. */
    class NeedsUser(val sender: IntentSender?) : RenameResult
}

/**
 * A file that is still being written (see [DownloadStore.begin]): the bytes go to [output], and the file only joins the
 * Library once [DownloadStore.commit] is called; [DownloadStore.discard] throws a half-written file away.
 */
class PendingFile internal constructor(
    /** Android 10+: the MediaStore row, hidden from every other app and from the Library until it is committed. */
    internal val uri: Uri?,
    /** Android 9 and older: where the file will be, and the hidden file that is written meanwhile. */
    internal val target: File?,
    internal val work: File?,
    internal val mimeType: String,
    val output: OutputStream,
    /** A folder the person picked ([DownloadFolder]): the folder chosen, the sort folder in it and the final name. */
    internal val tree: Uri? = null,
    internal val dir: Uri? = null,
    internal val name: String? = null,
)

/**
 * Saves downloaded files into Download/WardTube and lists them again for the Library.
 * Each kind of file gets its own sub-folder: videos, audio and lyrics / subtitles (see [subFolderFor]).
 *
 * - Android 10+: MediaStore.Downloads (no permission needed for files this app created).
 * - Android 9 and older: a real file in the public Downloads folder, registered with the media scanner.
 */
object DownloadStore {

    const val FOLDER = "WardTube"

    // Sub-folder names are fixed Arabic names on purpose: they are names on the disk, so they must not change
    // when the phone's language does (or the files would be split between two folders).
    const val FOLDER_VIDEOS = "فيديوهات"
    const val FOLDER_AUDIO = "أصوات"
    const val FOLDER_LYRICS = "كلمات"
    private const val DIRECTORY_MIME = "vnd.android.document/directory"

    /** Files saved from the browser screen that are not media (zip, pdf, apk...). */
    const val FOLDER_FILES = "ملفات"

    /**
     * The sub-folder of Download/WardTube a file belongs in: lyrics / subtitles (.srt / .lrc), videos, or audio.
     * Null (anything else) leaves the file in the main folder.
     */
    fun subFolderFor(fileName: String, mimeType: String): String? = when {
        fileName.endsWith(".srt", ignoreCase = true) || fileName.endsWith(".lrc", ignoreCase = true) -> FOLDER_LYRICS
        mimeType.startsWith("video/") -> FOLDER_VIDEOS
        mimeType.startsWith("audio/") -> FOLDER_AUDIO
        else -> null
    }

    // ---- Saving ----

    /** Copies [input] into the Library folder and returns the new file's Uri. Throws on failure. */
    fun save(context: Context, fileName: String, mimeType: String, input: InputStream): Uri {
        val safeName = sanitize(fileName)
        val subFolder = subFolderFor(safeName, mimeType)
        beginPicked(context, safeName, mimeType, subFolder)?.let { pending ->
            try {
                input.copyTo(pending.output)
                return commit(context, pending)
            } catch (e: Exception) {
                discard(context, pending)
                throw e
            }
        }
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveWithMediaStore(context, safeName, mimeType, subFolder, input)
        } else {
            saveLegacy(context, safeName, mimeType, subFolder, input)
        }
        remember(context, uri)
        return uri
    }

    /** The name a saved file really has: the system may have added " (1)" to the one asked for. Null when unknown. */
    fun displayNameOf(context: Context, uri: Uri): String? {
        if (uri.scheme != "content") return uri.lastPathSegment
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: RuntimeException) {
            null
        }
    }

    // ---- Own record of saved files ----
    // The Library normally finds files by their folder. Every Uri MediaStore hands back when a file is saved is also
    // kept here, so a file (a subtitle: .srt / .lrc) whose path or type the system recorded differently still shows up.

    private const val RECORD_PREFS = "wardtube_saved_files"
    private const val RECORD_KEY = "uris"

    private fun remember(context: Context, uri: Uri) {
        if (uri.scheme != "content") return
        synchronized(this) {
            val prefs = context.getSharedPreferences(RECORD_PREFS, Context.MODE_PRIVATE)
            val all = HashSet(prefs.getStringSet(RECORD_KEY, emptySet()).orEmpty())
            if (all.add(uri.toString())) prefs.edit().putStringSet(RECORD_KEY, all).apply()
        }
    }

    private fun forget(context: Context, uris: Collection<String>) {
        if (uris.isEmpty()) return
        synchronized(this) {
            val prefs = context.getSharedPreferences(RECORD_PREFS, Context.MODE_PRIVATE)
            val all = HashSet(prefs.getStringSet(RECORD_KEY, emptySet()).orEmpty())
            if (all.removeAll(uris.toSet())) prefs.edit().putStringSet(RECORD_KEY, all).apply()
        }
    }

    private fun remembered(context: Context): List<String> = synchronized(this) {
        context.getSharedPreferences(RECORD_PREFS, Context.MODE_PRIVATE)
            .getStringSet(RECORD_KEY, emptySet()).orEmpty().toList()
    }

    private val RECORD_PROJECTION = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED,
    )

    private fun rowToItem(cursor: Cursor, uri: Uri, id: Long): DownloadItem? {
        val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)) ?: return null
        return DownloadItem(
            id = id,
            uri = uri,
            name = name,
            mimeType = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE))
                ?: "application/octet-stream",
            sizeBytes = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
            dateAddedSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)),
            path = null,
            searchKey = normalizeForSearch(name),
        )
    }

    /** Adds the recorded files the folder query missed; drops records of files that no longer exist. */
    private fun addRecorded(context: Context, into: MutableMap<Long, DownloadItem>) {
        val gone = ArrayList<String>()
        for (text in remembered(context)) {
            val uri = Uri.parse(text)
            val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: continue
            if (into.containsKey(id)) continue
            val row: DownloadItem? = try {
                val cursor = context.contentResolver.query(uri, RECORD_PROJECTION, null, null, null) ?: continue
                cursor.use { c -> if (c.moveToFirst()) rowToItem(c, uri, id) else null }
            } catch (e: RuntimeException) {
                continue // could not ask (permission, provider hiccup): keep the record, try again next time
            }
            if (row != null) into[id] = row else gone.add(text) // no row: the file was deleted
        }
        forget(context, gone)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveWithMediaStore(
        context: Context, name: String, mimeType: String, subFolder: String?, input: InputStream,
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            val relative = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER" + (subFolder?.let { "/$it" } ?: "")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the file")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Could not open the file")
            out.use { input.copyTo(it) }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) } // never leave a half-written file behind
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(
        context: Context, name: String, mimeType: String, subFolder: String?, input: InputStream,
    ): Uri {
        val main = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        val dir = if (subFolder != null) File(main, subFolder) else main
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create the folder")
        val target = uniqueFile(dir, name)
        try {
            target.outputStream().use { input.copyTo(it) }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        return scan(context, target, mimeType)
    }

    /** Registers a file with MediaStore so that it shows up in the Library (and in other apps). */
    private fun scan(context: Context, target: File, mimeType: String): Uri {
        var scanned: Uri? = null
        val latch = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType)) { _, uri ->
            scanned = uri
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        return scanned ?: Uri.fromFile(target)
    }

    // ---- Saving while the bytes still arrive (the app's own file downloads) ----

    /**
     * Starts a file whose bytes are not all there yet (a download in progress): write to [PendingFile.output], then
     * call [commit]. Nothing is copied twice and no temporary copy fills the phone's internal storage, which matters
     * for big files. Throws on failure; nothing is left behind then.
     */
    fun begin(context: Context, fileName: String, mimeType: String, subFolder: String?): PendingFile {
        val safeName = sanitize(fileName)
        beginPicked(context, safeName, mimeType, subFolder)?.let { return it }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            beginWithMediaStore(context, safeName, mimeType, subFolder)
        } else {
            beginLegacy(safeName, mimeType, subFolder)
        }
    }

    /** The file is complete: it becomes visible and the Library finds it. Returns its Uri. Throws on failure. */
    fun commit(context: Context, pending: PendingFile): Uri {
        pending.output.close()
        val uri = pending.uri
        if (pending.tree != null && uri != null) {
            return DownloadFolder.finishFile(context, pending.tree, uri, pending.dir!!, pending.name!!)
        }
        if (uri != null) {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            context.contentResolver.update(uri, done, null, null)
            remember(context, uri)
            return uri
        }
        val target = pending.target ?: throw IOException("Could not save the file")
        val work = pending.work ?: throw IOException("Could not save the file")
        if (!work.renameTo(target)) {
            work.delete()
            throw IOException("Could not save the file")
        }
        val scanned = scan(context, target, pending.mimeType)
        remember(context, scanned)
        return scanned
    }

    /** The download failed or was cancelled: whatever was written is deleted. */
    fun discard(context: Context, pending: PendingFile) {
        runCatching { pending.output.close() }
        pending.uri?.let {
            runCatching {
                if (pending.tree != null) DocumentsContract.deleteDocument(context.contentResolver, it)
                else context.contentResolver.delete(it, null, null)
            }
        }
        pending.work?.let { runCatching { it.delete() } }
    }

    /**
     * A file in the picked folder. Null when the default folder is in use, or when the picked one cannot be written any
     * more (deleted, memory card removed): the file then goes to Download/WardTube so the download is not lost.
     */
    private fun beginPicked(context: Context, name: String, mimeType: String, subFolder: String?): PendingFile? {
        val tree = DownloadFolder.current(context) ?: return null
        return runCatching {
            val (file, dir) = DownloadFolder.createFile(context, tree, subFolder ?: FOLDER_FILES, name)
            val out = context.contentResolver.openOutputStream(file) ?: throw IOException("Could not open the file")
            PendingFile(file, null, null, mimeType, out, tree, dir, name)
        }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun beginWithMediaStore(context: Context, name: String, mimeType: String, subFolder: String?): PendingFile {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            val relative = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER" + (subFolder?.let { "/$it" } ?: "")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the file")
        val out = try {
            resolver.openOutputStream(uri) ?: throw IOException("Could not open the file")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) } // never leave an empty row behind
            throw e
        }
        return PendingFile(uri, null, null, mimeType, out)
    }

    @Suppress("DEPRECATION")
    private fun beginLegacy(name: String, mimeType: String, subFolder: String?): PendingFile {
        val main = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        val dir = if (subFolder != null) File(main, subFolder) else main
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create the folder")
        val target = uniqueFile(dir, name)
        // Written under a hidden name (the Library skips names that start with a dot) and renamed when complete, so
        // that a download cut short by the system never leaves a broken file in the folder.
        val work = File(dir, ".${target.name}.part")
        return PendingFile(null, target, work, mimeType, work.outputStream())
    }

    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        if (!file.exists()) return file
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var index = 1
        while (file.exists()) file = File(dir, "$base ($index)$ext").also { index++ }
        return file
    }

    private fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.')
        return cleaned.ifEmpty { "download" }.take(120)
    }

    // ---- Renaming ----

    /**
     * Gives [item] the name [baseName] (without the extension: the file keeps the one it has, so its type and its place
     * in the Library never change). Blocking: call it from a worker thread.
     *
     * Android 10+ renames the MediaStore row (the system renames the file with it, and adds " (1)" when the name is
     * taken); Android 9 and older renames the real file and tells MediaStore. A file the app does not own asks the
     * person first ([RenameResult.NeedsUser]); once approved, call this again.
     */
    fun rename(context: Context, item: DownloadItem, baseName: String): RenameResult {
        val extension = item.name.substringAfterLast('.', "")
        val clean = sanitize(baseName)
        val newName = if (extension.isEmpty()) clean else "$clean.$extension"
        if (newName == item.name) return RenameResult.Done
        val resolver = context.contentResolver
        if (DocumentsContract.isDocumentUri(context, item.uri)) {
            val renamed = runCatching { DocumentsContract.renameDocument(resolver, item.uri, newName) }
            return if (renamed.isSuccess) RenameResult.Done else RenameResult.Failed
        }
        return try {
            val path = item.path
            if (path != null) renameLegacy(context, item, File(path), newName) else renameInMediaStore(resolver, item, newName)
        } catch (e: SecurityException) {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                    RenameResult.NeedsUser(MediaStore.createWriteRequest(resolver, listOf(item.uri)).intentSender)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && e is RecoverableSecurityException ->
                    RenameResult.NeedsUser(e.userAction.actionIntent.intentSender)
                else -> RenameResult.Failed
            }
        } catch (e: RuntimeException) {
            RenameResult.Failed
        }
    }

    private fun renameInMediaStore(resolver: ContentResolver, item: DownloadItem, newName: String): RenameResult {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
        return if (resolver.update(item.uri, values, null, null) > 0) RenameResult.Done else RenameResult.Failed
    }

    @Suppress("DEPRECATION")
    private fun renameLegacy(context: Context, item: DownloadItem, from: File, newName: String): RenameResult {
        val dir = from.parentFile ?: return RenameResult.Failed
        val target = uniqueFile(dir, newName)
        if (!from.renameTo(target)) return RenameResult.Failed
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, target.name)
            put(MediaStore.MediaColumns.DATA, target.absolutePath)
        }
        val updated = runCatching { context.contentResolver.update(item.uri, values, null, null) }.getOrDefault(0)
        // The row could not follow the file: drop it, the scan below registers the file under its new name.
        if (updated == 0) runCatching { context.contentResolver.delete(item.uri, null, null) }
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
        return RenameResult.Done
    }

    // ---- Listing ----

    /** Every file saved by this app, newest first: the default folder's and the picked folders'. */
    fun query(context: Context): List<DownloadItem> {
        val standard = queryStandard(context)
        val picked = DownloadFolder.list(context)
        if (picked.isEmpty()) return standard
        // A picked folder inside Download/WardTube is listed by both: one row for each file.
        val known = standard.mapTo(HashSet()) { it.name to it.sizeBytes }
        return (standard + picked.filter { (it.name to it.sizeBytes) !in known }).sortedByDescending { it.dateAddedSec }
    }

    @Suppress("DEPRECATION")
    private fun queryStandard(context: Context): List<DownloadItem> {
        val legacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        if (legacy) {
            val indexed = queryCollection(
                context, MediaStore.Files.getContentUri("external"), legacy = true,
                selection = "${MediaStore.Files.FileColumns.DATA} LIKE ?",
                args = arrayOf("%/${Environment.DIRECTORY_DOWNLOADS}/$FOLDER/%"),
            )
            return addUnindexed(context, indexed, legacy = true)
        }
        val args = arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$FOLDER%")
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        // The Downloads view can leave out files the system does not classify as media (subtitles: .srt / .lrc),
        // so the general Files collection is read as well. Both share the same ids: merge by id.
        val merged = LinkedHashMap<Long, DownloadItem>()
        val collections = listOf(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        )
        for (collection in collections) {
            for (item in queryCollection(context, collection, legacy = false, selection = selection, args = args)) {
                merged.putIfAbsent(item.id, item)
            }
        }
        addRecorded(context, merged)
        val result = merged.values.sortedByDescending { it.dateAddedSec }
        // With "All files access" the folder can be read directly: a file the index lacks is registered now.
        return if (Permissions.canRequestAllFiles() && Permissions.hasAllFiles()) {
            addUnindexed(context, result, legacy = false)
        } else {
            result
        }
    }

    /**
     * Files that sit in the folder but that MediaStore does not list (typically a .srt / .lrc the media scanner
     * skipped). They are handed to the media scanner, and the Uri it returns makes them listable, openable and
     * deletable like every other row. Whatever the scanner cannot register stays hidden: there is no safe Uri for it.
     */
    @Suppress("DEPRECATION")
    private fun addUnindexed(context: Context, indexed: List<DownloadItem>, legacy: Boolean): List<DownloadItem> {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        if (dir.listFiles() == null) return indexed // folder unreadable (no permission) or missing
        // The main folder and its sub-folders (videos / audio / lyrics): files saved by older versions sit in the main one.
        val onDisk = dir.walkTopDown().maxDepth(2)
            .filter { it.isFile && it.length() > 0 && !it.name.startsWith(".") }
            .toList()
        val known = indexed.mapTo(HashSet()) { it.name }
        val missing = onDisk.filter { it.name !in known }
        if (missing.isEmpty()) return indexed

        val scanned = ConcurrentHashMap<String, Uri>()
        val latch = CountDownLatch(missing.size)
        MediaScannerConnection.scanFile(context, missing.map { it.absolutePath }.toTypedArray(), null) { path, uri ->
            if (path != null && uri != null) scanned[path] = uri
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)

        val merged = LinkedHashMap<Long, DownloadItem>()
        for (item in indexed) merged[item.id] = item
        for (file in missing) {
            val uri = scanned[file.absolutePath] ?: continue
            val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: continue
            merged.putIfAbsent(
                id,
                DownloadItem(
                    id = id,
                    uri = uri,
                    name = file.name,
                    mimeType = "application/octet-stream",
                    sizeBytes = file.length(),
                    dateAddedSec = file.lastModified() / 1000,
                    path = if (legacy) file.absolutePath else null,
                    searchKey = normalizeForSearch(file.name),
                    folder = folderOf(file.absolutePath),
                ),
            )
        }
        return merged.values.sortedByDescending { it.dateAddedSec }
    }

    @Suppress("DEPRECATION")
    private fun queryCollection(
        context: Context,
        collection: Uri,
        legacy: Boolean,
        selection: String,
        args: Array<String>,
    ): List<DownloadItem> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATA,
        )

        val items = ArrayList<DownloadItem>()
        try {
            context.contentResolver.query(
                collection, projection, selection, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val dataCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val rawMime = cursor.getString(mimeCol)
                    val data = cursor.getString(dataCol)
                    if (isFolderRow(rawMime, name, data)) continue // the folders themselves are not files
                    items += DownloadItem(
                        id = id,
                        uri = ContentUris.withAppendedId(collection, id),
                        name = name,
                        mimeType = rawMime ?: "application/octet-stream",
                        sizeBytes = cursor.getLong(sizeCol),
                        dateAddedSec = cursor.getLong(dateCol),
                        path = if (legacy) data else null,
                        searchKey = normalizeForSearch(name),
                        folder = folderOf(data),
                    )
                }
            }
        } catch (e: SecurityException) {
            // Read permission refused: nothing to show.
        } catch (e: RuntimeException) {
            // A collection this device does not answer for: the other one still lists the files.
        }
        return items
    }

    /**
     * The sort folder a file sits in, read from its path: `.../Download/WardTube/كلمات/Song.lrc` -> "كلمات".
     * Empty for a file straight in Download/WardTube (saved by an earlier version) and for an unknown path. Only the
     * folder directly above the file counts, so a file that merely has the word in its own path elsewhere is not taken.
     */
    private fun folderOf(path: String?): String {
        val parent = path?.let { File(it).parentFile } ?: return ""
        val grand = parent.parentFile
        return if (grand != null && grand.name == FOLDER) parent.name else ""
    }

    /**
     * MediaStore's Files collection lists folders as well as files. The sort folders inside Download/WardTube
     * (videos / audio / lyrics / files) match the Library's path query like the files in them do, and showed up as nameless
     * "files" with a document icon (and could even have been picked for deletion). A folder row is recognised by:
     * the type the system gives directories, one of the app's own sort-folder names (a file always has an extension,
     * so no file is called just that), a path that is a directory on disk, or no type and no extension at all.
     */
    private fun isFolderRow(mimeType: String?, name: String, path: String?): Boolean {
        if (mimeType == DIRECTORY_MIME) return true
        if (name == FOLDER_VIDEOS || name == FOLDER_AUDIO || name == FOLDER_LYRICS || name == FOLDER_FILES) return true
        val untyped = mimeType == null || mimeType == "application/octet-stream"
        if (untyped && path != null && File(path).isDirectory) return true // only asked of rows that could be folders
        return mimeType == null && !name.contains('.')
    }

    // ---- Search ----

    /** Lower-case, no Arabic diacritics, and the common Arabic letter variants unified. */
    fun normalizeForSearch(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text.lowercase(Locale.ROOT)) {
            when (ch) {
                in '\u064B'..'\u065F', '\u0640' -> Unit // diacritics, tatweel
                'أ', 'إ', 'آ' -> sb.append('ا')
                'ى' -> sb.append('ي')
                'ة' -> sb.append('ه')
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }
}
