// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.wardtube.subs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The pictures of the Subscriptions screen (video thumbnails and channel avatars), read from the internet.
 *
 * No image library is used (the app keeps its size and memory small): pictures are decoded at a reduced size (16-bit
 * colour) and kept in a cache of about 14 MB. A row's views are reused while scrolling, so every request is tied to its
 * ImageView through the view's tag: a picture that arrives after the view was given to another item is dropped, and a
 * request that has not started yet is skipped.
 *
 * A picture goes through three steps, the cheapest first:
 *  1. the memory cache (answered at once on the main thread);
 *  2. **the copy kept on the phone** (2.6.201): every picture that is fetched is also written, as it came, to the app's
 *     cache folder. The list of the screen is kept on the phone too and shows at once when the app opens, but the pictures
 *     lived in memory only, so each start fetched all of them again. Now a picture seen before is read from the phone on
 *     its own two threads, so it never waits behind a download;
 *  3. the internet, on four background threads.
 *
 * Only this file knows about the pictures: how the screen reads its data (the list, the channels, the posts) is not
 * touched.
 */
object SubsImages {

    private const val MAX_BYTES = 3 * 1024 * 1024
    private const val TIMEOUT_MS = 8_000

    /** The copies on the phone may take at most about this much; past it the least recently used are deleted. */
    private const val DISK_LIMIT = 48L * 1024 * 1024

    /**
     * A copy of the *second* address (the usual picture that stands in when the first one, the larger one, does not exist
     * yet) is trusted for this long, then the first address is asked again: YouTube makes the larger picture of a new video
     * some time after it is published.
     */
    private const val FALLBACK_FRESH_MS = 12L * 60 * 60 * 1000

    private const val DISK_FOLDER = "subs-images"
    private const val TRIM_EVERY = 40

    private val cache = object : LruCache<String, Bitmap>(14 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * Addresses that gave no picture (YouTube answered "not found", or the bytes were no picture), with the time they were
     * given up on: not tried again for [MISSING_MS]. A network failure (a timeout, a dropped connection, a server error) is
     * no proof that the address has no picture, so it is never written here: it used to be, until the app restarted,
     * and one bad moment of the network then left that picture out for good.
     */
    private val missing = HashMap<String, Long>()
    private const val MISSING_MS = 3 * 60 * 1000L

    private fun isMissing(address: String): Boolean =
        synchronized(missing) {
            val at = missing[address] ?: return false
            if (System.currentTimeMillis() - at < MISSING_MS) return true
            missing.remove(address)
            false
        }

    private fun markMissing(address: String) {
        synchronized(missing) {
            if (missing.size > 800) missing.clear()
            missing[address] = System.currentTimeMillis()
        }
    }

    private val executor = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "wardtube-subs-image").apply { isDaemon = true }
    }

    /** A line of its own for the pictures of a sheet (the person is looking at it now), so they do not wait behind the screen's. */
    private val urgentExecutor = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "wardtube-subs-image-now").apply { isDaemon = true }
    }

    /** Reads (and decodes) the copies kept on the phone: quick work that must not wait behind the downloads. */
    private val diskExecutor = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "wardtube-subs-image-disk").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /**
     * One lock for each group of addresses: the same picture asked for by several rows at once (a channel's avatar is on
     * every card of that channel) is fetched once, and the others find it kept on the phone when their turn comes.
     */
    private val locks = Array(64) { Any() }

    private fun lockFor(url: String): Any = locks[(url.hashCode() and 0x7fffffff) % locks.size]

    private var folder: File? = null
    private val writes = AtomicInteger()

    /** The folder of the copies (made on first use), or null when the phone will not give one: then there is no copy, as before. */
    private fun diskFolder(view: ImageView): File? {
        folder?.let { return it }
        return runCatching {
            File(view.context.applicationContext.cacheDir, DISK_FOLDER).apply { mkdirs() }
        }.getOrNull()?.takeIf { it.isDirectory }?.also { folder = it }
    }

    /**
     * Puts the picture at [url] into [view]; when that address gives nothing, [fallback] is tried. [width] is about the
     * size, in pixels, the picture is shown at: the picture is decoded no larger than needed for it.
     */
    fun load(view: ImageView, url: String, fallback: String?, width: Int, urgent: Boolean = false) {
        view.tag = url
        val cached = cache.get(url)
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(null)
        if (url.isEmpty()) return

        val dir = diskFolder(view)
        (if (urgent) urgentExecutor else diskExecutor).execute {
            // The view was reused while this waited in line: nothing to do.
            if (view.tag != url) return@execute
            val kept = if (dir != null) readKept(dir, url, width) else null
            if (kept != null) {
                main.post { show(view, url, kept) }
                return@execute
            }
            // Not on the phone: the internet. A sheet's pictures stay on their own line.
            if (urgent) fromInternet(view, url, fallback, width, dir)
            else executor.execute { fromInternet(view, url, fallback, width, dir) }
        }
    }

    private fun show(view: ImageView, url: String, bitmap: Bitmap) {
        cache.put(url, bitmap)
        if (view.tag == url) view.setImageBitmap(bitmap)
    }

    private fun fromInternet(view: ImageView, url: String, fallback: String?, width: Int, dir: File?) {
        // The view was reused while this waited in line: nothing to do.
        if (view.tag != url) return
        var bitmap: Bitmap? = null
        synchronized(lockFor(url)) {
            if (view.tag != url) return
            // Another row may have fetched this very picture while this one waited for the lock.
            if (dir != null) bitmap = readKept(dir, url, width)
            if (bitmap == null) bitmap = fetchOnline(url, fallback, width, dir)
        }
        val result = bitmap ?: return
        main.post { show(view, url, result) }
    }

    private fun fetchOnline(url: String, fallback: String?, width: Int, dir: File?): Bitmap? {
        var bitmap: Bitmap? = null
        for (candidate in listOfNotNull(url, fallback)) {
            if (isMissing(candidate)) continue
            var trouble = false
            // Twice for a network failure. Anything thrown (an OutOfMemoryError too) is caught: a missing picture is
            // better than a crash.
            for (attempt in 0 until 2) {
                trouble = false
                try {
                    val bytes = download(candidate)
                    if (bytes != null) {
                        bitmap = decode(bytes, width)
                        // Kept under the FIRST address, whichever of the two gave the picture.
                        if (bitmap != null && dir != null) keep(dir, url, bytes, candidate != url)
                    }
                } catch (e: IOException) {
                    trouble = true
                } catch (e: Throwable) {
                    trouble = true
                }
                if (bitmap != null || !trouble) break
            }
            if (bitmap != null) break
            if (!trouble) markMissing(candidate)
        }
        return bitmap
    }

    /** The bytes of the picture at [address]; null when there is none. A failure of the network is thrown (see [fetchOnline]). */
    private fun download(address: String): ByteArray? {
        if (!address.startsWith("https://")) return null
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                // A server that is busy or failing may give the picture a moment later; any other answer is "no picture".
                if (code >= 500 || code == 429 || code == 408) throw IOException("HTTP $code")
                return null
            }
            if (connection.contentLength > MAX_BYTES) return null
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size > MAX_BYTES) return null
            return bytes
        } finally {
            connection.disconnect()
        }
    }

    /** The picture in [bytes], decoded no larger than needed for [width]; null when the bytes are no picture. */
    private fun decode(bytes: ByteArray, width: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    // ---- The copies kept on the phone ----

    private fun nameOf(url: String): String =
        MessageDigest.getInstance("SHA-1").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * The picture of [url] from the phone, decoded; null when there is no (fresh) copy. A copy that cannot be read or is
     * no picture is deleted, so the next try goes to the internet.
     */
    private fun readKept(dir: File, url: String, width: Int): Bitmap? {
        val name = nameOf(url)
        val primary = File(dir, "$name.p")
        val second = File(dir, "$name.f")
        val file = when {
            primary.isFile -> primary
            second.isFile && System.currentTimeMillis() - second.lastModified() < FALLBACK_FRESH_MS -> second
            else -> {
                if (second.isFile) second.delete()
                return null
            }
        }
        val bitmap = runCatching { decode(file.readBytes(), width) }.getOrNull()
        if (bitmap == null) {
            file.delete()
            return null
        }
        // Used just now: the cleaning deletes the least recently used first. (A copy of the second address keeps the time
        // it was made, which is what its freshness is counted from.)
        if (file === primary) runCatching { primary.setLastModified(System.currentTimeMillis()) }
        return bitmap
    }

    /** Writes [bytes], as they came, as the copy of [url]; [second] says they are the stand-in picture. Never throws. */
    private fun keep(dir: File, url: String, bytes: ByteArray, second: Boolean) {
        try {
            if (!dir.isDirectory) dir.mkdirs()
            val name = nameOf(url)
            val temp = File(dir, "$name.${Thread.currentThread().id}.tmp")
            temp.writeBytes(bytes)
            val target = File(dir, if (second) "$name.f" else "$name.p")
            if (temp.renameTo(target)) {
                // The other kind of copy of the same address is out of date now.
                File(dir, if (second) "$name.p" else "$name.f").delete()
                if (writes.incrementAndGet() % TRIM_EVERY == 0) trim(dir)
            } else {
                temp.delete()
            }
        } catch (e: Throwable) {
            // A copy that could not be written (the phone is full, say) is only a saving missed: the picture still shows.
        }
    }

    /** When the copies pass [DISK_LIMIT], deletes the least recently used until they take about three quarters of it. */
    private fun trim(dir: File) {
        val files = dir.listFiles() ?: return
        var total = 0L
        for (file in files) total += file.length()
        if (total <= DISK_LIMIT) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_LIMIT * 3 / 4) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }
}
