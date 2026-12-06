package app.touchai.android

import android.os.SystemClock
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException

internal const val DEFAULT_IDLE_KEEP_ALIVE_SECONDS: Long = 45L
internal const val DEFAULT_STALE_IDLE_THRESHOLD_MILLIS: Long = 45_000L

internal fun createTouchAiHttpClient(
    connectionPool: ConnectionPool = ConnectionPool(5, DEFAULT_IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS),
    staleIdleThresholdMillis: Long = DEFAULT_STALE_IDLE_THRESHOLD_MILLIS,
    elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
    extraOkHttpConfig: OkHttpClient.Builder.() -> Unit = {},
): HttpClient {
    val reliability = TouchAiConnectionReliability(
        connectionPool = connectionPool,
        staleIdleThresholdMillis = staleIdleThresholdMillis,
        elapsedRealtimeMillis = elapsedRealtimeMillis,
    )
    return HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 120_000
        }
        engine {
            config {
                retryOnConnectionFailure(false)
                connectionPool(connectionPool)
                addInterceptor(reliability.interceptor)
                eventListenerFactory(reliability.eventListenerFactory)
                extraOkHttpConfig()
            }
        }
    }
}

/**
 * Mitigates stale pooled HTTP/2 & keep-alive sockets across Android deep sleep and VPN/NAT idle
 * drops while preserving duplicate-billing protection for non-idempotent LLM POST requests:
 *
 * 1. Evicts idle pooled connections whenever wall-clock [elapsedRealtimeMillis] exceeds
 *    [staleIdleThresholdMillis] (unlike OkHttp's internal pool timer which uses `System.nanoTime()`
 *    and pauses during Android deep sleep).
 * 2. Keeps OkHttp's broad `retryOnConnectionFailure` disabled, but performs at most one automatic
 *    retry on a fresh connection when the failure is provably safe to retry:
 *    - before any request bytes were sent (DNS / TCP connect / TLS handshake),
 *    - on HTTP/2 `ConnectionShutdownException` or `StreamResetException(REFUSED_STREAM)`, or
 *    - when a reused pooled connection fails before response headers are received.
 */
internal class TouchAiConnectionReliability(
    private val connectionPool: ConnectionPool,
    private val staleIdleThresholdMillis: Long = DEFAULT_STALE_IDLE_THRESHOLD_MILLIS,
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    internal class AttemptState {
        @Volatile var didConnect: Boolean = false
        @Volatile var requestSendStarted: Boolean = false
        @Volatile var responseHeadersEnded: Boolean = false

        fun reset() {
            didConnect = false
            requestSendStarted = false
            responseHeadersEnded = false
        }
    }

    private val trackers = ConcurrentHashMap<Call, AttemptState>()
    private val lastActivityElapsedMillis = AtomicLong(NO_ACTIVITY)

    val eventListenerFactory: EventListener.Factory = EventListener.Factory {
        object : EventListener() {
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                trackers[call]?.didConnect = true
            }

            override fun requestHeadersStart(call: Call) {
                trackers[call]?.requestSendStarted = true
            }

            override fun requestBodyStart(call: Call) {
                trackers[call]?.requestSendStarted = true
            }

            override fun responseHeadersEnd(call: Call, response: Response) {
                trackers[call]?.responseHeadersEnded = true
            }

            override fun connectionReleased(call: Call, connection: Connection) {
                markActivity()
            }

            override fun callEnd(call: Call) {
                markActivity()
            }
        }
    }

    val interceptor: Interceptor = Interceptor { chain ->
        evictIdlePoolIfStale()
        val call = chain.call()
        val request = chain.request()
        val state = AttemptState()
        trackers[call] = state
        try {
            var firstFailure: IOException? = null
            for (attempt in 0..1) {
                try {
                    return@Interceptor chain.proceed(request)
                } catch (error: IOException) {
                    if (attempt == 0 && shouldRetry(call, request, error, state)) {
                        firstFailure = error
                        connectionPool.evictAll()
                        state.reset()
                        continue
                    }
                    val previous = firstFailure
                    if (previous != null && previous !== error) {
                        throw ConnectionRetryFailedException(previous, error)
                    }
                    throw error
                }
            }
            error("Unreachable")
        } finally {
            trackers.remove(call)
        }
    }

    private fun evictIdlePoolIfStale() {
        val now = elapsedRealtimeMillis()
        val previous = lastActivityElapsedMillis.get()
        if (previous != NO_ACTIVITY && now - previous >= staleIdleThresholdMillis) {
            connectionPool.evictAll()
            lastActivityElapsedMillis.compareAndSet(previous, now)
        }
    }

    private fun markActivity() {
        val now = elapsedRealtimeMillis()
        while (true) {
            val previous = lastActivityElapsedMillis.get()
            if (previous != NO_ACTIVITY && previous >= now) return
            if (lastActivityElapsedMillis.compareAndSet(previous, now)) return
        }
    }

    companion object {
        private const val NO_ACTIVITY = Long.MIN_VALUE

        internal fun shouldRetry(
            call: Call,
            request: Request,
            error: IOException,
            state: AttemptState,
        ): Boolean {
            if (call.isCanceled()) return false
            return isSafeToRetry(
                error = error,
                didConnect = state.didConnect,
                requestSendStarted = state.requestSendStarted,
                responseHeadersEnded = state.responseHeadersEnded,
                requestBodyIsOneShot = request.body?.isOneShot() == true,
            )
        }

        internal fun isSafeToRetry(
            error: IOException,
            didConnect: Boolean,
            requestSendStarted: Boolean,
            responseHeadersEnded: Boolean,
            requestBodyIsOneShot: Boolean,
        ): Boolean {
            if (responseHeadersEnded) return false
            if (!isRecoverableTransportError(error)) return false
            if (requestSendStarted && requestBodyIsOneShot) return false

            // 1. Failure before any request bytes were written (DNS, TCP connect, TLS handshake).
            if (!requestSendStarted) return true

            // 2. HTTP/2 explicitly guarantees the stream was never processed by the server.
            if (isUnprocessedHttp2Error(error)) return true

            // 3. Reused pooled connection failed before any response headers arrived.
            return !didConnect
        }

        private fun isUnprocessedHttp2Error(error: IOException): Boolean =
            error is ConnectionShutdownException ||
                (error is StreamResetException && error.errorCode == ErrorCode.REFUSED_STREAM)

        private fun isRecoverableTransportError(error: IOException): Boolean {
            if (error is ProtocolException) return false
            if (error is InterruptedIOException) return false
            if (error is FileNotFoundException) return false
            if (error is SSLPeerUnverifiedException) return false
            if (error is SSLHandshakeException && hasCertificateCause(error)) return false
            return true
        }

        private fun hasCertificateCause(error: Throwable): Boolean {
            val seen = mutableSetOf<Throwable>(error)
            var current = error.cause
            while (current != null && seen.add(current)) {
                if (current is CertificateException) return true
                current = current.cause
            }
            return false
        }
    }
}

/**
 * Wraps the final [IOException] after an automatic connection retry so both the retry error and
 * the initial failure survive Kotlin coroutine stack-trace recovery intact for request logging.
 */
internal class ConnectionRetryFailedException(
    val firstFailure: IOException,
    val finalFailure: IOException,
) : IOException("Retry failed after initial connection error", finalFailure) {
    init {
        addSuppressed(firstFailure)
    }
}
