package org.gotson.komga.interfaces.api.rest

import com.fasterxml.jackson.annotation.JsonProperty
import org.gotson.komga.infrastructure.nhentai.IntakeException
import org.gotson.komga.infrastructure.nhentai.IntakeFilters
import org.gotson.komga.infrastructure.nhentai.IntakePlan
import org.gotson.komga.infrastructure.nhentai.NhentaiClient
import org.gotson.komga.infrastructure.nhentai.NhentaiInventory
import org.gotson.komga.infrastructure.nhentai.NhentaiPlans
import org.gotson.komga.infrastructure.nhentai.NhentaiQueue
import org.gotson.komga.infrastructure.nhentai.NhentaiSettings
import org.gotson.komga.infrastructure.nhentai.NhentaiSuggestions
import org.gotson.komga.infrastructure.security.KomgaPrincipal
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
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
  private val plans: NhentaiPlans,
  private val inventory: NhentaiInventory,
  private val suggestions: NhentaiSuggestions,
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
    val goal: Int = 0,
    val maxDownloads: Int = 0,
    val filters: IntakeFilters = IntakeFilters(),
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

  @GetMapping("suggestions")
  fun suggest(
    @RequestParam(defaultValue = "") query: String,
    @RequestParam(defaultValue = "") type: String,
  ) = suggestions.search(query, type)

  data class LabelRequest(
    val type: String,
    val raw: String,
  )

  @PostMapping("labels")
  fun labels(
    @RequestBody tags: List<LabelRequest>,
  ) = tags
    .also {
      if (it.size > 200 || it.any { tag -> tag.type !in NhentaiSuggestions.types || tag.raw.isBlank() || tag.raw.length > 500 })
        throw IntakeException("请检查标签类型和数量")
    }.map { client.label(it.type, it.raw) }

  @GetMapping("search")
  fun search(
    @RequestParam query: String,
    @RequestParam(defaultValue = "popular") sort: String,
    @RequestParam(defaultValue = "1") page: Int,
    @RequestParam(defaultValue = "false") refresh: Boolean,
    @RequestParam(defaultValue = "0") minPages: Int,
    @RequestParam(defaultValue = "0") maxPages: Int,
    @RequestParam(defaultValue = "0") minFavorites: Int,
    @RequestParam(defaultValue = "false") chineseOnly: Boolean,
    @RequestParam(defaultValue = "") excludeTags: String,
  ) = client.search(query.trim(), sort, page, queue::excluded, refresh, IntakeFilters(minPages, maxPages, minFavorites, chineseOnly, excludeTags))

  @GetMapping("overview")
  fun overview(
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ): Map<String, Any> {
    suggestions.warmUp()
    return inventory.summary(principal.user.id, settings.read().libraryId)
  }

  @GetMapping("plans")
  fun plans(
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ) = plans.list(principal.user.id, settings.read().libraryId)

  @PostMapping("plans")
  fun save(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody plan: IntakePlan,
  ): Map<String, String> {
    val library = settings.library(settings.read().libraryId)
    return mapOf("id" to plans.save(principal.user.id, library.id, plan))
  }

  @DeleteMapping("plans/{id}")
  fun delete(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable id: String,
  ) = plans.delete(principal.user.id, settings.read().libraryId, id)

  @PostMapping("plans/{id}/run")
  fun run(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable id: String,
  ): Map<String, String> {
    val library = settings.read().libraryId
    val plan = plans.list(principal.user.id, library).find { it.id == id } ?: throw IntakeException("方案不存在", 404)
    return submit(principal.user.id, CreateBatch(plan.query, plan.sort, goal = plan.goal, maxDownloads = plan.maxDownloads, filters = plan.filters), id, library)
  }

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
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody input: CreateBatch,
  ) = submit(principal.user.id, input)

  private fun submit(
    user: String,
    input: CreateBatch,
    planId: String? = null,
    expectedLibrary: String? = null,
  ): Map<String, String> {
    if (input.query.isBlank() || input.query.length > 500 || input.sort !in setOf("popular", "date") ||
      (input.force && input.ids.size != 1) || listOf(input.allPages, input.goal > 0, input.ids.isNotEmpty()).count { it } != 1 || input.ids.size > 10000 || input.ids.any { it <= 0 }
    )
      throw IntakeException("请检查搜索条件和所选作品")
    val config = settings.read()
    if (!config.apiKeyConfigured || config.credentialsInvalid) throw IntakeException("请先设置有效的 API Key")
    if (expectedLibrary != null && expectedLibrary != config.libraryId) throw IntakeException("书库已切换，请刷新", 409)
    val library = settings.library(config.libraryId)
    return mapOf("id" to queue.create(library.id, settings.configuredMount(library), input.query.trim(), input.sort, input.ids, input.force, user, input.goal, input.maxDownloads, input.filters, planId))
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
    @RequestParam(required = false) galleryId: Long?,
  ) = queue.retry(id, galleryId)

  @PostMapping("batches/{id}/pause")
  fun pause(
    @PathVariable id: String,
  ) = queue.pause(id, true)

  @PostMapping("batches/{id}/resume")
  fun resume(
    @PathVariable id: String,
  ) = queue.pause(id, false)

  @PostMapping("batches/{id}/cancel")
  fun cancel(
    @PathVariable id: String,
  ) = queue.cancel(id)
}
