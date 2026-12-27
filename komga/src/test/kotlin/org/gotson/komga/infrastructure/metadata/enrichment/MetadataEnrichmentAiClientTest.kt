package org.gotson.komga.infrastructure.metadata.enrichment

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.web.reactive.function.client.WebClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MetadataEnrichmentAiClientTest {
  private lateinit var server: HttpServer
  private val requestPath = AtomicReference<String>()
  private val authorization = AtomicReference<String>()
  private val requestBody = AtomicReference<String>()
  private val completion = AtomicReference<String>()

  @BeforeEach
  fun setup() {
    completion.set("""{"choices":[{"finish_reason":"stop","message":{"content":"AAAA中文标题BBBB"}}]}""")
    server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      requestPath.set(exchange.requestURI.path)
      authorization.set(exchange.requestHeaders.getFirst("Authorization"))
      requestBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
      respond(exchange, completion.get())
    }
    server.start()
  }

  @AfterEach
  fun tearDown() {
    server.stop(0)
  }

  private fun client(): MetadataEnrichmentAiClient {
    val settings = mockk<MetadataEnrichmentSettingsProvider>()
    every { settings.aiEnabled } returns true
    every { settings.aiConfigured } returns true
    every { settings.aiBaseUrl } returns "HTTP://${server.address.hostString}:${server.address.port}"
    every { settings.aiModel } returns "model"
    every { settings.aiPrompt } returns "model-specific system prompt"
    every { settings.aiApiKey } returns "secret"
    every { settings.aiTimeoutSeconds } returns 5
    every { settings.aiMaxRetries } returns 0
    return MetadataEnrichmentAiClient(settings, WebClient.builder())
  }

  @Test
  fun `root compatible endpoint uses v1 and parses marked title`() {
    val client = client()
    assertThat(client.translate("原始简介")).isEqualTo("中文标题")
    assertThat(requestPath.get()).isEqualTo("/v1/chat/completions")
    assertThat(authorization.get()).isEqualTo("Bearer secret")
    assertThat(requestBody.get()).contains("model-specific system prompt", """"max_tokens":4096""")
  }

  @Test
  fun `an incomplete completion or a null message never becomes a title`() {
    val client = client()
    listOf(
      """{"finish_reason":"length","message":{"content":null}}""",
      """{"finish_reason":"length","message":{"content":"Partial title"}}""",
      """{"finish_reason":"stop","message":{"content":null}}""",
      """{"message":{"content":"null"}}""",
    ).forEach { choice ->
      completion.set("""{"choices":[$choice]}""")
      assertThatThrownBy { client.translate("Test") }.isInstanceOf(IllegalStateException::class.java)
    }
  }

  @Test
  fun `access denial stops retries and reveals only the status code`() {
    val requests = AtomicInteger()
    server.createContext("/denied/chat/completions") { exchange ->
      requests.incrementAndGet()
      exchange.sendResponseHeaders(403, -1)
      exchange.close()
    }
    val settings = mockk<MetadataEnrichmentSettingsProvider>(relaxed = true)
    every { settings.aiEnabled } returns true
    every { settings.aiConfigured } returns true
    every { settings.aiBaseUrl } returns "http://${server.address.hostString}:${server.address.port}/denied"
    every { settings.aiTimeoutSeconds } returns 5
    every { settings.aiMaxRetries } returns 3
    val client = MetadataEnrichmentAiClient(settings, WebClient.builder())

    assertThatThrownBy { client.translate("Test") }
      .isInstanceOf(MetadataEnrichmentAiClient.HttpFailure::class.java)
      .hasMessage("AI title request failed (HTTP 403)")
    assertThat(requests.get()).isEqualTo(1)
  }

  @Test
  fun `response parser rejects multiline refusals and malformed markers`() {
    val client = MetadataEnrichmentAiClient(mockk(relaxed = true), WebClient.builder())

    assertThat(client.parseTitle("「单行标题」")).isEqualTo("单行标题")
    assertThat(client.parseTitle("第一行\n第二行")).isNull()
    assertThat(client.parseTitle("抱歉，我无法翻译")).isNull()
    assertThat(client.parseTitle("AAAA缺少结束标记")).isNull()
    assertThat(client.parseTitle("AAAAnullBBBB")).isNull()
    assertThat(client.parseTitle("AAAA第一行\n第二行BBBB")).isNull()
  }

  private fun respond(
    exchange: HttpExchange,
    body: String,
  ) {
    val bytes = body.toByteArray()
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(200, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }
}
