package com.opensync.foldersync.provider

import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Reports cumulative bytes transferred. Called on the transfer thread, often every few KB, so it
 * should be cheap; it may count up from 0 again if the transfer is retried.
 */
typealias UploadProgress = (sent: Long) -> Unit

/** An input stream that reports how many bytes have been read through it. */
internal class ProgressInputStream(input: InputStream, private val onProgress: UploadProgress?) : FilterInputStream(input) {
    private var count = 0L

    /** Reads data from the supplied source. */
    override fun read(): Int = super.read().also { if (it >= 0) advance(1) }

    /** Reads data from the supplied source. */
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) advance(it.toLong()) }

    /** Advances the cumulative byte count when callers skip bytes in the stream. */
    override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) advance(it) }

    /** Updates the cumulative count and notifies the optional progress listener. */
    private fun advance(n: Long) {
        count += n
        onProgress?.invoke(count)
    }
}

/** Wraps [input] so reading it reports progress, or returns it unchanged when nobody is listening. */
internal fun InputStream.reportingProgress(onProgress: UploadProgress?): InputStream =
    if (onProgress == null) this else ProgressInputStream(this, onProgress)

/** Copies this stream while reporting the cumulative number of bytes received. */
internal fun InputStream.copyToWithProgress(out: OutputStream, onProgress: UploadProgress?): Long {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var copied = 0L
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        out.write(buffer, 0, count)
        copied += count
        onProgress?.invoke(copied)
    }
    return copied
}

/**
 * This body, reporting the bytes OkHttp writes of it. [alreadySent] is added to the count, for a
 * chunk of a larger file sent in several requests.
 */
internal fun RequestBody.reportingProgress(onProgress: UploadProgress?, alreadySent: Long = 0L): RequestBody {
    if (onProgress == null) return this
    val inner = this
    return object : RequestBody() {
        /** Delegates the media type to the wrapped request body. */
        override fun contentType(): MediaType? = inner.contentType()
        /** Delegates the byte length to the wrapped request body. */
        override fun contentLength(): Long = inner.contentLength()
        /** Preserves the wrapped body's one-shot semantics for OkHttp retries. */
        override fun isOneShot(): Boolean = inner.isOneShot()

        /** Writes the body through a counting sink and reports cumulative uploaded bytes. */
        override fun writeTo(sink: BufferedSink) {
            var sent = alreadySent
            val counting = object : ForwardingSink(sink) {
                /** Forwards bytes to OkHttp's sink before publishing the updated byte count. */
                override fun write(source: Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    sent += byteCount
                    onProgress(sent)
                }
            }.buffer()
            inner.writeTo(counting)
            counting.emit() // hand on the last partial segment; OkHttp closes the sink itself
        }
    }
}
