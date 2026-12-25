package com.usesense.sdk.upload

import com.usesense.sdk.InternalUseSenseApi
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

/**
 * Wraps a request body and reports real bytes as OkHttp writes them
 * (SPEC section 2, "sending"). Works for any body: multipart, or the JSON
 * body of a Flow document upload (the wire format stays as it is). A retry
 * re-enters [writeTo], so progress starts again from zero, which is the
 * honest thing to show. [onBytes] is called on the OkHttp writer thread.
 */
@InternalUseSenseApi
class CountingRequestBody(
    private val delegate: RequestBody,
    private val onBytes: (sentBytes: Long, totalBytes: Long) -> Unit,
) : RequestBody() {

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun isOneShot(): Boolean = delegate.isOneShot()

    override fun writeTo(sink: BufferedSink) {
        val total = contentLength()
        var written = 0L
        onBytes(0L, total)
        val counting = object : ForwardingSink(sink) {
            override fun write(source: Buffer, byteCount: Long) {
                super.write(source, byteCount)
                written += byteCount
                onBytes(written, total)
            }
        }
        val buffered = counting.buffer()
        delegate.writeTo(buffered)
        buffered.flush()
    }
}
