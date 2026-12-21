package com.pacebeat.app.data.youtube

import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

class OkHttpDownloader(private val client: OkHttpClient = OkHttpClient()) : Downloader() {
    class CallScope {
        @Volatile var cancelled = false
            private set
        private val active = ConcurrentHashMap.newKeySet<Call>()

        fun register(call: Call) {
            active.add(call)
            if (cancelled) call.cancel()
        }

        fun unregister(call: Call) {
            active.remove(call)
        }

        fun cancel() {
            cancelled = true
            active.forEach { it.cancel() }
        }
    }

    companion object {
        private val currentScope = ThreadLocal<CallScope?>()

        suspend fun <T> runCancellable(block: () -> T): T = withContext(Dispatchers.IO) {
            val scope = CallScope()
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) scope.cancel()
            }
            val previous = currentScope.get()
            currentScope.set(scope)
            try {
                currentCoroutineContext().ensureActive()
                block()
            } finally {
                currentScope.set(previous)
                handle?.dispose()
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
        val call = client.newCall(builder.build())
        scope?.register(call)
        try {
            call.execute().use { response ->
                val url = response.request.url.toString()
                if (response.code == 429) throw ReCaptchaException("요청이 너무 많습니다. 잠시 후 다시 시도하세요.", url)
                return Response(
                    response.code, response.message, response.headers.toMultimap(), response.body?.string(), url
                )
            }
        } finally {
            scope?.unregister(call)
        }
    }
}

