package app.touchai.android

import app.touchai.core.openai.ApiProtocol
import app.touchai.core.openai.ChatMessage
import app.touchai.core.openai.LoggingChatClient
import app.touchai.core.openai.MessageRole
import app.touchai.core.openai.OpenAIModel
import app.touchai.core.openai.OpenAIModelConfig
import app.touchai.core.openai.OpenAIRequest
import app.touchai.core.openai.RequestLogRecord
import app.touchai.core.openai.RequestLogSink
import app.touchai.core.openai.ResponseInterruptedException
import io.ktor.client.HttpClient
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TouchAiHttpClientTest {
    private lateinit var server: MockWebServer
    private val clients = mutableListOf<HttpClient>()
    private val pools = mutableListOf<ConnectionPool>()
    private val request = OpenAIRequest(listOf(ChatMessage(MessageRole.User, "Hello")))

    @Before
    fun setUp() {
        server = MockWebServer().apply { start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0) }
    }

    @After
    fun tearDown() {
        clients.forEach { it.close() }
        pools.forEach { it.evictAll() }
        server.shutdown()
    }

    private fun newClient(
        clock: AtomicLong = AtomicLong(1_000L),
        staleThresholdMillis: Long = 45_000L,
        socketFactory: SocketFactory? = null,
    ): HttpClient {
        val pool = ConnectionPool(5, 5, TimeUnit.MINUTES)
        pools += pool
        val client = createTouchAiHttpClient(
            connectionPool = pool,
            staleIdleThresholdMillis = staleThresholdMillis,
            elapsedRealtimeMillis = clock::get,
            extraOkHttpConfig = {
                dns(Dns { listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) })
                if (socketFactory != null) socketFactory(socketFactory)
            },
        )
        clients += client
        return client
    }

    private fun config(timeoutMillis: Long = 5_000L) = OpenAIModelConfig(
        apiKey = "test-only-key",
        model = "test",
        baseUrl = server.url("/v1").toString(),
        protocol = ApiProtocol.ChatCompletions,
        timeoutMillis = timeoutMillis,
    )

    private fun okSseResponse(text: String = "OK"): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "text/event-stream; charset=utf-8")
            .setBody(
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n",
            )

    @Test
    fun retryPolicyMatrixRespectsDuplicateBillingBoundaries() {
        // 1. Pre-send failures (DNS / TCP connect / transient TLS) are always safe to retry.
        for (error in listOf(
            UnknownHostException("dns"),
            ConnectException("refused"),
            SocketException("reset"),
            EOFException("eof"),
            SSLHandshakeException("peer closed"),
        )) {
            assertTrue(
                "Expected pre-send ${error.javaClass.simpleName} to be retryable",
                TouchAiConnectionReliability.isSafeToRetry(
                    error = error,
                    didConnect = true,
                    requestSendStarted = false,
                    responseHeadersEnded = false,
                    requestBodyIsOneShot = false,
                ),
            )
        }

        // 2. HTTP/2 guaranteed-unprocessed errors are safe to retry even on a fresh connection.
        for (error in listOf(
            ConnectionShutdownException(),
            StreamResetException(ErrorCode.REFUSED_STREAM),
        )) {
            assertTrue(
                TouchAiConnectionReliability.isSafeToRetry(
                    error = error,
                    didConnect = true,
                    requestSendStarted = true,
                    responseHeadersEnded = false,
                    requestBodyIsOneShot = false,
                ),
            )
        }

        // 3. Reused pooled connection failing before response headers is safe to retry.
        for (error in listOf(
            EOFException("stale"),
            SocketException("Broken pipe"),
            StreamResetException(ErrorCode.INTERNAL_ERROR),
        )) {
            assertTrue(
                TouchAiConnectionReliability.isSafeToRetry(
                    error = error,
                    didConnect = false,
                    requestSendStarted = true,
                    responseHeadersEnded = false,
                    requestBodyIsOneShot = false,
                ),
            )
        }

        // 4. Fresh connection failing AFTER request sending started must NOT retry (prevents duplicate billing).
        for (error in listOf(
            EOFException("after post"),
            SocketException("Connection reset"),
            StreamResetException(ErrorCode.INTERNAL_ERROR),
        )) {
            assertFalse(
                "Fresh post-send ${error.javaClass.simpleName} must not retry",
                TouchAiConnectionReliability.isSafeToRetry(
                    error = error,
                    didConnect = true,
                    requestSendStarted = true,
                    responseHeadersEnded = false,
                    requestBodyIsOneShot = false,
                ),
            )
        }

        // 5. Never retry after response headers arrived, on timeouts, cert/protocol errors, or one-shot bodies.
        assertFalse(
            TouchAiConnectionReliability.isSafeToRetry(
                error = EOFException("mid-stream"),
                didConnect = false,
                requestSendStarted = true,
                responseHeadersEnded = true,
                requestBodyIsOneShot = false,
            ),
        )
        val certHandshake = SSLHandshakeException("untrusted").apply { initCause(CertificateException("bad cert")) }
        for (error in listOf(
            SocketTimeoutException("timeout"),
            InterruptedIOException("interrupted"),
            ProtocolException("bad http"),
            FileNotFoundException("missing"),
            SSLPeerUnverifiedException("hostname mismatch"),
            certHandshake,
        )) {
            assertFalse(
                "Non-recoverable ${error.javaClass.simpleName} must not retry",
                TouchAiConnectionReliability.isSafeToRetry(
                    error = error,
                    didConnect = false,
                    requestSendStarted = false,
                    responseHeadersEnded = false,
                    requestBodyIsOneShot = false,
                ),
            )
        }
        assertFalse(
            TouchAiConnectionReliability.isSafeToRetry(
                error = ConnectionShutdownException(),
                didConnect = false,
                requestSendStarted = true,
                responseHeadersEnded = false,
                requestBodyIsOneShot = true,
            ),
        )
    }

    @Test
    fun evictsIdlePooledConnectionWhenWallClockExceedsThreshold() = runBlocking {
        val clock = AtomicLong(10_000L)
        val model = OpenAIModel(newClient(clock = clock, staleThresholdMillis = 45_000L))

        server.enqueue(okSseResponse("One"))
        server.enqueue(okSseResponse("Two"))
        server.enqueue(okSseResponse("Three"))

        assertEquals("One", model.complete(config(), request).text)
        assertEquals(0, server.takeRequest(2, TimeUnit.SECONDS)!!.sequenceNumber)

        // Short gap (5s): keeps and reuses the pooled connection.
        clock.addAndGet(5_000L)
        assertEquals("Two", model.complete(config(), request).text)
        assertEquals(1, server.takeRequest(2, TimeUnit.SECONDS)!!.sequenceNumber)

        // Simulated Android deep sleep (20 min wall-clock jump while nanoTime barely moved): evicts pool first.
        clock.addAndGet(20 * 60_000L)
        assertEquals("Three", model.complete(config(), request).text)
        assertEquals(0, server.takeRequest(2, TimeUnit.SECONDS)!!.sequenceNumber)
    }

    @Test
    fun stalePooledConnectionRecoversAutomaticallyOnFreshConnection() = runBlocking {
        val clock = AtomicLong(10_000L)
        val model = OpenAIModel(newClient(clock = clock, staleThresholdMillis = 60_000L))

        // First request succeeds and leaves connection open in pool, then server drops the reused socket on the next request.
        server.enqueue(okSseResponse("First"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(okSseResponse("Recovered"))

        assertEquals("First", model.complete(config(), request).text)
        assertEquals(0, server.takeRequest(2, TimeUnit.SECONDS)!!.sequenceNumber)

        // Reuses pooled socket (5s < 60s), hits stale disconnect before response headers, evicts pool and succeeds on fresh socket.
        clock.addAndGet(5_000L)
        assertEquals("Recovered", model.complete(config(), request).text)
        assertEquals(1, server.takeRequest(2, TimeUnit.SECONDS)!!.sequenceNumber)
        assertEquals(0, server.takeRequest(2, TimeUnit.SECONDS)!!.sequenceNumber)
    }

    @Test
    fun preSendConnectFailureRetriesOnceAndSucceeds() = runBlocking {
        val attempts = AtomicInteger(0)
        val flakySocketFactory = failingConnectSocketFactory(failCount = 1, attempts = attempts) {
            ConnectException("transient dial fail")
        }
        val model = OpenAIModel(newClient(socketFactory = flakySocketFactory))

        server.enqueue(okSseResponse("ConnectedOnRetry"))
        assertEquals("ConnectedOnRetry", model.complete(config(), request).text)
        assertEquals(2, attempts.get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun repeatedPreSendFailuresPreserveBothErrorsInRequestLog() = runBlocking {
        val attempts = AtomicInteger(0)
        val alwaysFailFactory = failingConnectSocketFactory(failCount = 5, attempts = attempts) { n ->
            ConnectException("connect fail #$n")
        }
        val recorded = mutableListOf<RequestLogRecord>()
        val sink = object : RequestLogSink {
            override suspend fun started(record: RequestLogRecord) = Unit
            override suspend fun finished(record: RequestLogRecord) { recorded += record }
        }
        val logged = LoggingChatClient(OpenAIModel(newClient(socketFactory = alwaysFailFactory)), sink)

        val error = runCatching { logged.stream(config(), request).toList() }.exceptionOrNull()
        assertTrue(error is ResponseInterruptedException)
        val retryError = error!!.cause as? ConnectionRetryFailedException
        assertNotNull(retryError)
        assertEquals("connect fail #2", retryError!!.finalFailure.message)
        assertEquals("connect fail #1", retryError.firstFailure.message)
        assertEquals(1, retryError.suppressed.size)
        assertEquals(2, attempts.get())

        val log = recorded.single()
        assertEquals("Interrupted", log.status)
        assertEquals("ResponseInterruptedException", log.data.getValue("errorType").jsonPrimitive.content)
        assertEquals("ConnectException", log.data.getValue("errorCauseType").jsonPrimitive.content)
        assertTrue(log.data.getValue("errorCause").jsonPrimitive.content.contains("connect fail #2"))
        assertEquals(
            "ConnectException: connect fail #1",
            log.data.getValue("errorSuppressed").jsonArray.single().jsonPrimitive.content,
        )
    }

    @Test
    fun freshConnectionDisconnectingAfterPostIsNotRetried() = runBlocking {
        val model = OpenAIModel(newClient())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(okSseResponse("ShouldNotBeCalled"))

        val error = runCatching { model.complete(config(), request) }.exceptionOrNull()
        assertTrue(error is ResponseInterruptedException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun disconnectDuringResponseBodyIsNotRetried() = runBlocking {
        val model = OpenAIModel(newClient())
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setBody("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Partial\"},\"finish_reason\":null}]}\n\n")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        server.enqueue(okSseResponse("ShouldNotBeCalled"))

        val error = runCatching { model.complete(config(), request) }.exceptionOrNull()
        assertTrue(error is ResponseInterruptedException)
        assertEquals(1, server.requestCount)
    }

    private fun failingConnectSocketFactory(
        failCount: Int,
        attempts: AtomicInteger,
        createError: (Int) -> IOException,
    ): SocketFactory {
        val delegate = SocketFactory.getDefault()
        fun maybeFail() {
            val n = attempts.incrementAndGet()
            if (n <= failCount) throw createError(n)
        }
        return object : SocketFactory() {
            override fun createSocket(): Socket {
                maybeFail()
                return delegate.createSocket()
            }

            override fun createSocket(host: String, port: Int): Socket {
                maybeFail()
                return delegate.createSocket(host, port)
            }

            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
                maybeFail()
                return delegate.createSocket(host, port, localHost, localPort)
            }

            override fun createSocket(host: InetAddress, port: Int): Socket {
                maybeFail()
                return delegate.createSocket(host, port)
            }

            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
                maybeFail()
                return delegate.createSocket(address, port, localAddress, localPort)
            }
        }
    }
}
