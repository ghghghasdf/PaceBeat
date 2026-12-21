package com.pacebeat.app.data.youtube

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

internal class TransientHttpException(val code: Int, url: String) :
    IOException("HTTP $code (${url.toHttpUrl().host})")

class OkHttpDownloader(private val client: OkHttpClient = OkHttpClient()) : Downloader() {
    class CallScope {
        @Volatile var cancelled = false
            private set
        @Volatile var hadUnsuccessfulHttp = false
            private set
        private val active = ConcurrentHashMap.newKeySet<Call>()

        fun register(call: Call) {
            active.add(call)
            if (cancelled) call.cancel()
        }

        fun unregister(call: Call) {
            active.remove(call)
        }

        fun recordUnsuccessfulHttp() {
            hadUnsuccessfulHttp = true
        }

        fun resetUnsuccessfulHttp() {
            hadUnsuccessfulHttp = false
        }

        fun cancel() {
            cancelled = true
            active.forEach { it.cancel() }
        }
    }

    companion object {
        internal const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val currentScope = ThreadLocal<CallScope?>()

        suspend fun <T> runCancellable(block: (CallScope) -> T): T = withContext(Dispatchers.IO) {
            val scope = CallScope()
            // Job completion would wait for the blocking call to return.
            val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    scope.cancel()
                }
            }
            val previous = currentScope.get()
            currentScope.set(scope)
            try {
                currentCoroutineContext().ensureActive()
                block(scope)
            } finally {
                currentScope.set(previous)
                watcher.cancel()
            }
        }
    }

    override fun execute(request: Request): Response {
        val scope = currentScope.get()
        if (scope?.cancelled == true) throw InterruptedIOException("Cancelled")
        val method = request.httpMethod()
        val body = request.dataToSend()?.toRequestBody()
            ?: if (method in listOf("POST", "PUT", "PATCH")) byteArrayOf().toRequestBody() else null
        val builder = okhttp3.Request.Builder().url(request.url()).method(method, body)
        request.headers().forEach { (name, values) ->
            values.forEach { builder.addHeader(name, it) }
        }
        if (request.headers().none { (name, values) -> name.equals("User-Agent", true) && values.isNotEmpty() }) {
            builder.header("User-Agent", USER_AGENT)
        }
        val call = client.newCall(builder.build())
        scope?.register(call)
        try {
            call.execute().use { response ->
                val url = response.request.url.toString()
                if (response.code == 429) throw ReCaptchaException("요청이 너무 많습니다. 잠시 후 다시 시도하세요.", url)
                if (response.code == 408 || response.code in 500..599) {
                    throw TransientHttpException(response.code, url)
                }
                if (response.code !in 200..299) {
                    scope?.recordUnsuccessfulHttp()
                }
                return Response(
                    response.code, response.message, response.headers.toMultimap(), response.body?.string(), url
                )
            }
        } finally {
            scope?.unregister(call)
        }
    }
}

