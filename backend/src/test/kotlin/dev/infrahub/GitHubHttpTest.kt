package dev.infrahub

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CountDownLatch

class GitHubHttpTest {
    @Test fun `deadline includes the response body after headers arrive`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val releaseBody = CountDownLatch(1)
        val headersSent = CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, 2)
                it.responseBody.write(1)
                it.responseBody.flush()
                headersSent.countDown()
                releaseBody.await()
            }
        }
        server.start()
        try {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/"))
                .timeout(Duration.ofSeconds(10)).build()
            HttpClient.newHttpClient().use { client ->
                try {
                    assertThatThrownBy { client.sendWithin(request, limitedBody(32), Duration.ofSeconds(1)) }
                        .isInstanceOf(HttpTimeoutException::class.java)
                    check(headersSent.count == 0L)
                } finally {
                    releaseBody.countDown()
                }
            }
        } finally {
            releaseBody.countDown()
            server.stop(0)
        }
    }
}
