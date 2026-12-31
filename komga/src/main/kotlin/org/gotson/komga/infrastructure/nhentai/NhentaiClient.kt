package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.databind.JsonNode
import com.github.benmanes.caffeine.cache.Caffeine
import org.gotson.komga.domain.model.MetadataEnrichmentSourceTag
import org.gotson.komga.infrastructure.content.ContentArchive
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentDictionaryService
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentSourceExtractor
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class IntakeTag(
  val type: String,
  val raw: String,
  val label: String,
)

data class Gallery(
  val id: Long,
  val title: String,
  val subtitle: String,
  val pages: Int,
  val favorites: Int,
  val tags: List<IntakeTag>,
  val tagCount: Int?,
  val scanlator: String,
  val uploadedAt: Long,
)

data class GalleryPage(
  val results: List<Gallery>,
  val page: Int,
  val totalPages: Int?,
  val scanned: Int,
  val skipped: Int,
  val scanning: Boolean,
)

data class Candidate(
  val id: Long,
  val pages: Int,
  val filtered: Boolean = false,
)

data class CandidatePage(
  val results: List<Candidate>,
  val totalPages: Int,
)

@Service
class NhentaiClient(
  builder: WebClient.Builder,
  private val settings: NhentaiSettings,
  private val dictionary: MetadataEnrichmentDictionaryService,
  private val content: ContentArchive,
) {
  private val http =
    builder
      .clone()
      .defaultHeader(HttpHeaders.USER_AGENT, "Komga/nhentai-intake")
      .codecs { it.defaultCodecs().maxInMemorySize(8 * 1024 * 1024) }
      .build()
  private val tags =
    Caffeine
      .newBuilder()
      .maximumSize(50_000)
      .expireAfterWrite(Duration.ofHours(12))
      .build<Long, JsonNode>()
  private val thumbnails =
    Caffeine
      .newBuilder()
      .maximumSize(2000)
      .expireAfterWrite(Duration.ofMinutes(30))
      .build<Long, String>()
  private val covers =
    Caffeine
      .newBuilder()
      .maximumSize(512)
      .expireAfterWrite(Duration.ofMinutes(10))
      .build<Long, String>()
  private val servers = Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(1)).build<String, List<String>>()
  private val searches =
    Caffeine
      .newBuilder()
      .maximumSize(4)
      .expireAfterAccess(Duration.ofMinutes(10))
      .build<SearchKey, SearchResults>()

  private data class SearchKey(
    val filters: IntakeFilters,
    val query: String,
    val sort: String,
  )

  private class SearchResults {
    val rows = linkedMapOf<Long, JsonNode>()
    val filtered = hashSetOf<Long>()
    var sourcePage = 0
    var exhausted = false
  }

  fun test() {
    val key = settings.key()
    if (key.isEmpty()) throw IntakeException("请先保存 API Key")
    api("user", key = key)
    settings.credentials(key, true)
  }

  fun search(
    query: String,
    sort: String,
    page: Int,
    excluded: (List<Long>) -> Set<Long>,
    refresh: Boolean = false,
    filters: IntakeFilters = IntakeFilters(),
  ): GalleryPage {
    filters.validate()
    if (page < 1) throw IntakeException("查询页码无效")
    val key = SearchKey(filters, query, sort)
    if (refresh) searches.invalidate(key)
    val search = searches.get(key) { SearchResults() }
    synchronized(search) {
      // Recheck local state even on a cache hit. Jobs can be added or cancelled between page views.
      val skip = excluded(search.rows.keys.toList()) + search.filtered
      val matches =
        search.rows.keys
          .filterNot { it in skip }
          .toMutableList()
      val target = page.toLong() * PAGE_SIZE
      var remaining = SOURCE_PAGES_PER_REQUEST
      while (matches.size < target && !search.exhausted && remaining-- > 0) {
        val source = lookup(query, sort, search.sourcePage + 1)
        val ids = source.rows.map { it.path("id").asLong() }.filterNot(search.rows::containsKey)
        val known = excluded(ids)
        val candidates = source.rows.filter { it.path("id").asLong() in ids }
        search.filtered.addAll(filtered(candidates, filters))
        val hidden = known + search.filtered + precheckRows(candidates.filterNot { it.path("id").asLong() in known || it.path("id").asLong() in search.filtered })
        source.rows.forEach { search.rows.putIfAbsent(it.path("id").asLong(), it) }
        matches.addAll(ids.filterNot { it in hidden })
        search.sourcePage++
        search.exhausted = search.sourcePage >= source.totalPages || source.rows.isEmpty()
      }

      val scanned = search.rows.size
      val skipped = scanned - matches.size
      if (matches.size < target && !search.exhausted) {
        return GalleryPage(emptyList(), page, null, scanned, skipped, scanning = true)
      }
      // The final source pages may contain no new IDs. Stay on the last nonempty page.
      val total = if (search.exhausted) (matches.size + PAGE_SIZE - 1) / PAGE_SIZE else null
      val current = if (total == null) page else page.coerceAtMost(total.coerceAtLeast(1))
      val start = (current - 1) * PAGE_SIZE
      val visible = matches.subList(start, minOf(start + PAGE_SIZE, matches.size)).map(search.rows::getValue)
      return GalleryPage(galleries(visible), current, total, scanned, skipped, scanning = false)
    }
  }

  fun clearSearchCache() = searches.invalidateAll()

  private fun galleries(visible: List<JsonNode>): List<Gallery> {
    val tagIds = visible.flatMap { it.path("tag_ids").map(JsonNode::asLong) }.distinct()
    val resolved = tags.getAllPresent(tagIds).toMutableMap()
    (tagIds - resolved.keys).chunked(100).forEach { chunk ->
      api("tags/ids", mapOf("ids" to chunk.joinToString(",")), key = "").forEach { tag ->
        val id = tag.path("id").asLong()
        if (id in chunk) {
          tags.put(id, tag)
          resolved[id] = tag
        }
      }
    }
    return visible.map { gallery(it, resolved) }
  }

  // Resolve raw artists and request thumbnails only for plausible title matches.
  private fun precheckRows(rows: List<JsonNode>): Set<Long> {
    val possible = rows.filter { content.mayMatch(gallery(it, emptyMap()).subtitle) }
    if (possible.isEmpty()) return emptySet()
    return galleries(possible).filter { g -> content.precheck(g) { cover(g.id, false).second } }.mapTo(hashSetOf()) { it.id }
  }

  private fun filtered(
    rows: List<JsonNode>,
    filters: IntakeFilters,
  ): Set<Long> {
    if (filters == IntakeFilters()) return emptySet()
    val candidates = if (filters.chineseOnly || filters.excludeTags.isNotBlank()) galleries(rows) else rows.map { gallery(it, emptyMap()) }
    return candidates.filter(filters::rejected).mapTo(hashSetOf()) { it.id }
  }

  fun candidates(
    query: String,
    sort: String,
    page: Int,
    excluded: (List<Long>) -> Set<Long> = { emptySet() },
    filters: IntakeFilters = IntakeFilters(),
  ): CandidatePage {
    filters.validate()
    val result = lookup(query, sort, page)
    val known = excluded(result.rows.map { it.path("id").asLong() })
    val remaining = result.rows.filterNot { it.path("id").asLong() in known }
    val rejected = filtered(remaining, filters)
    precheckRows(remaining.filterNot { it.path("id").asLong() in rejected })
    return CandidatePage(result.rows.map { Candidate(it.path("id").asLong(), it.path("num_pages").asInt(), it.path("id").asLong() in rejected) }, result.totalPages)
  }

  private data class RawPage(
    val rows: List<JsonNode>,
    val totalPages: Int,
  )

  private fun lookup(
    query: String,
    sort: String,
    page: Int,
  ): RawPage {
    if (query.isBlank() || query.length > 500 || sort !in setOf("popular", "date") || page < 1) throw IntakeException("查询条件无效")
    val id = directId(query)
    if (id != null) return RawPage(if (page == 1) listOf(detail(id)) else emptyList(), 1)
    val response = api("search", mapOf("query" to query, "sort" to sort, "page" to page.toString()))
    val rows = response.path("result")
    if (!rows.isArray || rows.any { it.path("id").asLong() <= 0 || it.path("num_pages").asInt() <= 0 }) {
      throw IntakeException("搜索结果格式异常", 502)
    }
    return RawPage(rows.distinctBy { it.path("id").asLong() }, response.path("num_pages").asInt().coerceAtLeast(1))
  }

  private fun detail(id: Long): JsonNode {
    if (id <= 0) throw IntakeException("作品 ID 无效")
    val row = api("galleries/$id")
    if (row.path("id").asLong() != id || !row.path("tags").isArray || row.path("num_pages").asInt() !in 1..10000) {
      throw IntakeException("作品详情不完整", 502)
    }
    row
      .path("cover")
      .path("path")
      .asText("")
      .takeIf(String::isNotBlank)
      ?.let { covers.put(id, it) }
    return row
  }

  fun gallery(id: Long): Gallery = gallery(detail(id), emptyMap())

  fun label(
    type: String,
    raw: String,
  ): IntakeTag {
    val translation =
      when (type) {
        "language" -> languages[raw.lowercase()]
        "category" -> dictionary.lookup("genre", raw)
        "tag", "artist", "group", "character", "parody", "genre" -> dictionary.lookup(type, raw)
        else -> null
      }
    return IntakeTag(type, raw, translation ?: raw)
  }

  internal fun gallery(
    row: JsonNode,
    resolved: Map<Long, JsonNode>,
  ): Gallery {
    val id = row.path("id").asLong()
    val rawTags = if (row.path("tags").isArray) row.path("tags").toList() else row.path("tag_ids").map { resolved[it.asLong()] }
    val known = (row.path("tags").isArray || row.path("tag_ids").isArray) && rawTags.all { !it?.path("type")?.asText().isNullOrBlank() && !it?.path("name")?.asText().isNullOrBlank() }
    val sourceTags =
      rawTags
        .filterNotNull()
        .map { MetadataEnrichmentSourceTag(it.path("type").asText(), it.path("name").asText().trim()) }
        .filterNot { it.value.isBlank() || it.value.equals("unknown", true) || MetadataEnrichmentSourceExtractor.technicalTag(it.value) }
        .distinctBy { it.key }
    val title = row.path("title")
    val japanese = title.path("japanese").asText(row.path("japanese_title").asText(""))
    val english = title.path("english").asText(row.path("english_title").asText(""))
    val pretty = title.path("pretty").asText("")
    val thumb = row.path("thumbnail")
    val path = if (thumb.isObject) thumb.path("path").asText("") else thumb.asText("")
    if (path.isNotBlank()) thumbnails.put(id, path)
    return Gallery(
      id,
      english.ifBlank { pretty.ifBlank { japanese } },
      japanese.ifBlank { pretty.ifBlank { english } },
      row.path("num_pages").asInt(),
      row.path("num_favorites").asInt(),
      sourceTags.map { label(it.normalizedType, it.value) },
      if (known) sourceTags.count { it.normalizedType == "tag" } else null,
      row.path("scanlator").asText(""),
      row.path("upload_date").asLong(),
    )
  }

  fun cover(
    id: Long,
    large: Boolean,
  ): Pair<MediaType, ByteArray> {
    val path =
      if (large)
        covers.getIfPresent(id) ?: detail(id).path("cover").path("path").asText("")
      else
        thumbnails.getIfPresent(id) ?: detail(id).path("thumbnail").path("path").asText("")
    if (path.isBlank() || ".." in path || !path.matches(Regex("[a-zA-Z0-9/_.-]+"))) throw IntakeException("无可用封面", 404)
    return try {
      loadCover(path, 0)
    } catch (e: IntakeException) {
      // Only retry a transient cover failure. Never retry a rate limit or a ticket request here.
      if (e.status != 502) throw e
      loadCover(path, 1)
    }
  }

  private fun loadCover(
    path: String,
    attempt: Int,
  ): Pair<MediaType, ByteArray> {
    val hosts =
      servers.get("thumb") {
        api("cdn", key = "")
          .path("thumb_servers")
          .map { it.asText("") }
          .filter { it.isNotBlank() }
          .distinct()
          .ifEmpty { throw IntakeException("封面服务不可用", 502) }
      }
    val server = hosts[attempt % hosts.size]
    return remote {
      val response = request(http.get().uri(trusted("${server.trimEnd('/')}/${path.trimStart('/')}")), "").toEntity(ByteArray::class.java).block(Duration.ofSeconds(12))
      val type = response?.headers?.contentType
      if (type == null || "${type.type}/${type.subtype}" !in imageTypes) throw IntakeException("封面类型无效", 502)
      type to (response.body ?: throw IntakeException("无可用封面", 404))
    }
  }

  fun download(
    id: Long,
    destination: Path,
  ) {
    val maxBytes = minOf(MAX_ARCHIVE, (Files.getFileStore(destination).usableSpace - RESERVE) / 2)
    if (maxBytes <= 0) throw IntakeException("暂存目录空间不足")
    settings.reserve()
    val ticket = api("galleries/$id/download", mapOf("format" to "cbz"), post = true)
    if (ticket.path("expires_at").asLong() <= System.currentTimeMillis() / 1000) throw IntakeException("下载地址已过期", 502)
    val url = trusted(ticket.path("url").asText(""))
    remote {
      var size = 0L
      val stream =
        request(http.get().uri(url), "")
          .bodyToFlux(DataBuffer::class.java)
          .timeout(Duration.ofSeconds(60))
          .handle<DataBuffer> { buffer, sink ->
            size += buffer.readableByteCount()
            if (size > maxBytes) sink.error(IntakeException("文件超过空间或大小限制")) else sink.next(buffer)
          }.doOnDiscard(DataBuffer::class.java) { DataBufferUtils.release(it) }
      DataBufferUtils.write(stream, destination).block(Duration.ofMinutes(30))
    }
  }

  private fun api(
    path: String,
    params: Map<String, String> = emptyMap(),
    post: Boolean = false,
    key: String = settings.key(),
  ): JsonNode =
    remote {
      val method = if (post) http.post() else http.get()
      val spec =
        method.uri("https://nhentai.net/api/v2/$path") { builder ->
          params.keys.forEach { builder.queryParam(it, "{$it}") }
          builder.build(params)
        }
      if (key.isNotEmpty()) spec.header(HttpHeaders.AUTHORIZATION, "Key $key")
      request(spec, key).bodyToMono(JsonNode::class.java).block(Duration.ofSeconds(35)) ?: throw IntakeException("来源响应为空", 502)
    }

  private fun request(
    spec: WebClient.RequestHeadersSpec<*>,
    key: String,
  ) = spec.retrieve().onStatus({ !it.is2xxSuccessful }) { response ->
    val status = response.statusCode().value()
    val failure =
      when {
        status == 429 -> {
          val until = retryTime(response.headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER))
          settings.rateLimited(until)
          IntakeException("来源请求限流，稍后自动继续", 429, until)
        }
        status in listOf(401, 403) && key.isNotEmpty() -> {
          settings.credentials(key, false)
          IntakeException("API Key 无效或权限不足，请检查设置", 401)
        }
        status == 404 -> IntakeException("来源作品不存在", 404)
        else -> IntakeException("来源请求失败 (HTTP $status)", if (status >= 500 || status == 403) 502 else 400)
      }
    Mono.just(failure)
  }

  // Never forward WebClient exception messages (which can include signed URLs).
  private fun <T> remote(block: () -> T): T =
    try {
      block()
    } catch (e: IntakeException) {
      throw e
    } catch (_: Exception) {
      throw IntakeException("来源连接失败或响应异常", 502)
    }

  companion object {
    private const val PAGE_SIZE = 25
    private const val SOURCE_PAGES_PER_REQUEST = 4
    const val MAX_ARCHIVE = 2L * 1024 * 1024 * 1024
    const val RESERVE = 128L * 1024 * 1024
    internal val languages = mapOf("chinese" to "中文", "english" to "英语", "japanese" to "日语", "korean" to "韩语", "translated" to "翻译", "rewrite" to "改写")
    private val imageTypes = setOf("image/jpeg", "image/png", "image/gif", "image/webp", "image/avif")

    internal fun directId(query: String): Long? {
      if (query.isBlank()) return null
      val raw = Regex("""(?:https?://)?(?:www\.)?nhentai\.net/g/(\d+)/?(?:[?#].*)?""", RegexOption.IGNORE_CASE).matchEntire(query)?.groupValues?.get(1)
      if (raw == null && !query.all(Char::isDigit)) return null
      return (raw ?: query).toLongOrNull()?.takeIf { it > 0 } ?: throw IntakeException("作品 ID 无效")
    }

    internal fun trusted(value: String): URI {
      val uri = runCatching { URI(value) }.getOrNull()
      if (uri == null || uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443) ||
        (uri.host != "nhentai.net" && uri.host?.endsWith(".nhentai.net") != true)
      )
        throw IntakeException("来源返回了不受信任的下载地址", 502)
      return uri
    }

    internal fun retryTime(
      value: String?,
      now: Long = System.currentTimeMillis(),
    ): Long {
      val seconds = value?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
      val date = runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
      return maxOf(now + 1000, date ?: (now + (seconds ?: 300) * 1000))
    }
  }
}
