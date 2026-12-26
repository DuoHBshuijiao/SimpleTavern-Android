package com.simpletavern.core.api

import com.simpletavern.core.data.NativeJsonInput
import com.simpletavern.core.llm.NoHttpReplayInterceptor
import com.simpletavern.core.model.StError
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import okhttp3.*

/** Selected provider/MCP authentication endpoints; not a public arbitrary-URL request API. */
internal class ProviderAuthHttp(private val client: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false)
    .followRedirects(false).followSslRedirects(false).addNetworkInterceptor(NoHttpReplayInterceptor())
    .callTimeout(30, TimeUnit.SECONDS).build()) {
    class Reply(val status: Int, val body: JsonObject?, val resourceMetadata: String? = null, val scope: String? = null) {
        fun requireObject(): JsonObject {
            if (status !in 200..299) throw StError.Provider("provider authentication HTTP request failed",
                mapOf("httpStatus" to status.toString()))
            return body ?: throw StError.Provider("invalid provider authentication response")
        }
        override fun toString() = "ProviderAuthReply(status=$status, body=<redacted>)"
    }
    suspend fun request(url: String, body: RequestBody? = null, headers: Map<String, String> = emptyMap(),
                        readBody: Boolean = true): Reply {
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .apply { headers.forEach { (name, value) -> header(name, value) }; if (body != null) post(body) }.build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(StError.Provider("provider authentication network request failed"))
                }
                override fun onResponse(call: Call, response: Response) {
                    // Keep cancellation wired to OkHttp while reading a slow body, not just the headers.
                    try {
                        val reply = response.use { read(it, readBody) }
                        continuation.resumeWith(Result.success(reply))
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(
                            e as? StError ?: StError.Provider("provider authentication response read failed"))
                    }
                }
            })
        }
    }

    private fun read(response: Response, readBody: Boolean): Reply {
        val challenge = response.challenges().firstOrNull { it.scheme.equals("Bearer", ignoreCase = true) }
        val metadata = challenge?.authParams?.get("resource_metadata")
        val scope = challenge?.authParams?.get("scope")
        // A successful GET to an MCP endpoint can be a live SSE stream. Only inspect its headers.
        if (!readBody) return Reply(response.code, null, metadata, scope)
        val source = response.body?.source() ?: throw StError.Provider("empty provider authentication response")
        if (source.request(65_537)) throw StError.Provider("provider authentication response exceeds budget")
        val bytes = source.readByteArray()
        val parsed = try { NativeJsonInput.parse(NativeJsonInput.utf8(bytes)) as? JsonObject }
            catch (_: StError) { null }
        return Reply(response.code, parsed, metadata, scope)
    }
}
