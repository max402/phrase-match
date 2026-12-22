package dev.phrasematch.android.network

import java.io.IOException
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink

/** The one-shot PUT body of a card save (ticket #126): the encoded CardContent
 *  bytes may be written to the wire exactly once.
 *
 *  The shared client is built with no connection retries and no redirects, so
 *  a follow-up transmission should never happen — this guard makes it
 *  impossible to miss when it does: a second [writeTo] throws instead of
 *  resending, so a retrying transport layer can never silently duplicate a
 *  save the backend already applied. */
internal class OneShotJsonBody(private val content: ByteArray) : RequestBody() {

    @Volatile
    private var written = false

    override fun contentType(): MediaType = JSON_MEDIA_TYPE

    override fun contentLength(): Long = content.size.toLong()

    /** Tells OkHttp not to replay the body in a follow-up, such as after a
     *  503 with `Retry-After: 0`: that response is returned as it is. */
    override fun isOneShot(): Boolean = true

    @Throws(IOException::class)
    override fun writeTo(sink: BufferedSink) {
        if (written) {
            throw IOException("this one-shot PUT body has already been transmitted")
        }
        written = true
        sink.write(content)
    }

    private companion object {
        val JSON_MEDIA_TYPE: MediaType = "application/json".toMediaType()
    }
}