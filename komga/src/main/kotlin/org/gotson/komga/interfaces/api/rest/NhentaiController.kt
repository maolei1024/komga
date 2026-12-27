package org.gotson.komga.interfaces.api.rest

import com.fasterxml.jackson.annotation.JsonProperty
import org.gotson.komga.infrastructure.nhentai.IntakeException
import org.gotson.komga.infrastructure.nhentai.NhentaiClient
import org.gotson.komga.infrastructure.nhentai.NhentaiQueue
import org.gotson.komga.infrastructure.nhentai.NhentaiSettings
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Duration

@RestController
@RequestMapping("api/v1/nhentai")
@PreAuthorize("hasRole('ADMIN')")
class NhentaiController(
  private val settings: NhentaiSettings,
  private val client: NhentaiClient,
  private val queue: NhentaiQueue,
) {
  class UpdateSettings(
    val libraryId: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val apiKey: String? = null,
    val intervalSeconds: Int = 35,
    val clearKey: Boolean = false,
  )

  data class CreateBatch(
    val query: String,
    val sort: String = "popular",
    val ids: List<Long> = emptyList(),
    val allPages: Boolean = false,
    val force: Boolean = false,
  )

  @ExceptionHandler(IntakeException::class)
  fun handle(e: IntakeException) =
    ResponseEntity
      .status(if (e.status == 401) 400 else e.status)
      .body(mapOf("message" to e.message, "retryAt" to e.retryAt))

  @GetMapping("settings")
  fun read() = settings.read()

  @PutMapping("settings")
  fun update(
    @RequestBody input: UpdateSettings,
  ) = settings.update(input.libraryId, input.apiKey, input.intervalSeconds, input.clearKey).also { client.clearSearchCache() }

  @PostMapping("test")
  fun test() = client.test()

  @GetMapping("authors")
  fun authors(
    @RequestParam(required = false) bookId: String?,
    @RequestParam(required = false) seriesId: String?,
  ) = queue.authors(bookId, seriesId).map { client.label("artist", it) }

  @GetMapping("search")
  fun search(
    @RequestParam query: String,
    @RequestParam(defaultValue = "popular") sort: String,
    @RequestParam(defaultValue = "1") page: Int,
    @RequestParam(defaultValue = "false") refresh: Boolean,
  ) = client.search(query.trim(), sort, page, queue::excluded, refresh)

  @GetMapping("galleries/{id}")
  fun gallery(
    @PathVariable id: Long,
  ) = client.gallery(id)

  @GetMapping("galleries/{id}/cover")
  fun cover(
    @PathVariable id: Long,
    @RequestParam(defaultValue = "false") large: Boolean,
  ): ResponseEntity<ByteArray> {
    val (type, image) = client.cover(id, large)
    return ResponseEntity
      .ok()
      .contentType(type)
      .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
      .body(image)
  }

  @PostMapping("batches")
  fun create(
    @RequestBody input: CreateBatch,
  ): Map<String, String> {
    if (input.query.isBlank() || input.query.length > 500 || input.sort !in setOf("popular", "date") ||
      (input.force && input.ids.size != 1) || input.allPages != input.ids.isEmpty() || input.ids.size > 10000 || input.ids.any { it <= 0 }
    )
      throw IntakeException("请检查搜索条件和所选作品")
    val config = settings.read()
    if (!config.apiKeyConfigured || config.credentialsInvalid) throw IntakeException("请先设置有效的 API Key")
    val library = settings.library(config.libraryId)
    return mapOf("id" to queue.create(library.id, settings.configuredMount(library), input.query.trim(), input.sort, input.ids, input.force))
  }

  @GetMapping("batches")
  fun list() = mapOf("batches" to queue.list(), "settings" to settings.read())

  @GetMapping("batches/{id}")
  fun batch(
    @PathVariable id: String,
  ) = mapOf("batch" to (queue.list(id).singleOrNull() ?: throw IntakeException("任务不存在", 404)), "books" to queue.books(id), "skipped" to queue.skipped(id))

  @PostMapping("batches/{id}/confirm")
  fun confirm(
    @PathVariable id: String,
  ) = queue.confirm(id)

  @PostMapping("batches/{id}/retry")
  fun retry(
    @PathVariable id: String,
  ) = queue.retry(id)

  @PostMapping("batches/{id}/cancel")
  fun cancel(
    @PathVariable id: String,
  ) = queue.cancel(id)
}
