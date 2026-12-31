package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import com.sun.net.httpserver.HttpServer
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookMetadataPatchCapability
import org.gotson.komga.domain.model.BookWithMedia
import org.gotson.komga.domain.model.DedupLibrarySettings
import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.model.KomgaUser
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.model.MetadataEnrichmentProcessor
import org.gotson.komga.domain.model.ReadProgress
import org.gotson.komga.domain.model.UserRoles
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.DedupRepository
import org.gotson.komga.domain.persistence.KomgaUserRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.domain.persistence.ReadProgressRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.domain.service.BookLifecycle
import org.gotson.komga.domain.service.BookMetadataLifecycle
import org.gotson.komga.domain.service.LibraryContentLifecycle
import org.gotson.komga.domain.service.MetadataEnrichmentLifecycle
import org.gotson.komga.domain.service.SeriesMetadataLifecycle
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.content.CleanupChoice
import org.gotson.komga.infrastructure.content.ContentArchive
import org.gotson.komga.infrastructure.content.ContentAutomation
import org.gotson.komga.infrastructure.content.ContentJobs
import org.gotson.komga.infrastructure.content.ContentJournal
import org.gotson.komga.infrastructure.content.ContentMemory
import org.gotson.komga.infrastructure.content.Fingerprint
import org.gotson.komga.infrastructure.dedup.CoverPerceptualHasher
import org.gotson.komga.infrastructure.hash.Hasher
import org.gotson.komga.infrastructure.jooq.main.ServerSettingsDao
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentDictionaryService
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentSettingsProvider
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentSourceExtractor
import org.gotson.komga.infrastructure.security.KomgaPrincipal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NhentaiIntakeTest(
  @Autowired private val mvc: MockMvc,
  @Autowired private val db: org.jooq.DSLContext,
  @Autowired private val queue: NhentaiQueue,
  @Autowired private val settings: NhentaiSettings,
  @Autowired private val settingsDao: ServerSettingsDao,
  @Autowired private val dictionary: MetadataEnrichmentDictionaryService,
  @Autowired private val mapper: ObjectMapper,
  @Autowired private val lifecycle: LibraryContentLifecycle,
  @Autowired private val books: BookRepository,
  @Autowired private val libraries: LibraryRepository,
  @Autowired private val users: KomgaUserRepository,
  @Autowired private val progress: ReadProgressRepository,
  @Autowired private val dedup: DedupRepository,
  @Autowired private val media: MediaRepository,
  @Autowired private val bookLifecycle: BookLifecycle,
  @Autowired private val enrichment: MetadataEnrichmentLifecycle,
  @Autowired private val ai: MetadataEnrichmentSettingsProvider,
  @Autowired private val bookMetadata: BookMetadataLifecycle,
  @Autowired private val seriesMetadata: SeriesMetadataLifecycle,
  @Autowired private val series: SeriesRepository,
  @Autowired private val extractor: MetadataEnrichmentSourceExtractor,
  @Autowired private val hasher: Hasher,
  @Autowired private val archive: NhentaiArchive,
  @Autowired private val jobs: ContentJobs,
  @Autowired private val automation: ContentAutomation,
  @Autowired private val journal: ContentJournal,
  @Autowired private val memory: ContentMemory,
  @Autowired private val content: ContentArchive,
) {
  @MockkBean(relaxed = true)
  private lateinit var emitter: TaskEmitter

  @TempDir
  lateinit var root: Path

  @AfterEach
  fun reset() {
    db.execute("DELETE FROM CONTENT_AUTOMATION")
    db.execute("DELETE FROM NHENTAI_ITEM")
    db.execute("DELETE FROM NHENTAI_BATCH")
    db.execute("DELETE FROM NHENTAI_HISTORY")
    db.execute("DELETE FROM SERVER_SETTINGS WHERE KEY LIKE 'NHENTAI_%'")
  }

  @Test
  @WithMockUser
  fun `regular user cannot access settings search or covers`() {
    listOf("settings", "suggestions?query=test", "search?query=art", "galleries/1/cover", "batches", "authors?bookId=1").forEach {
      mvc.get("/api/v1/nhentai/$it").andExpect { status { isForbidden() } }
    }
  }

  @Test
  @WithMockUser(roles = ["ADMIN"])
  fun `local tag completion and saved labels work without external credentials`() {
    val api = "/api/v1/nhentai"
    mvc.get("$api/suggestions?query=眼镜&type=tag").andExpect {
      status { isOk() }
      jsonPath("$[0].raw") { value("glasses") }
      jsonPath("$[0].type") { value("tag") }
    }
    mvc.get("$api/suggestions?query=gla&type=tag").andExpect {
      status { isOk() }
      jsonPath("$.length()") { value(org.hamcrest.Matchers.lessThanOrEqualTo(20)) }
    }
    mvc.get("$api/suggestions?type=unknown").andExpect { status { isBadRequest() } }
    mvc
      .post("$api/labels") {
        contentType = org.springframework.http.MediaType.APPLICATION_JSON
        content = """[{"type":"tag","raw":"full color"},{"type":"language","raw":"chinese"},{"type":"artist","raw":"unknown-original-name"}]"""
      }.andExpect {
        status { isOk() }
        jsonPath("$[0].label") { value("全彩") }
        jsonPath("$[1].label") { value("中文") }
        jsonPath("$[2].label") { value("unknown-original-name") }
      }
    assertThat(queue.hasWork()).isFalse()
  }

  @Test
  @WithMockUser(roles = ["ADMIN"])
  fun `configuration never returns the secret`() {
    mvc
      .put("/api/v1/nhentai/settings") {
        contentType = org.springframework.http.MediaType.APPLICATION_JSON
        content = """{"libraryId":"","apiKey":"test-only"}"""
      }.andExpect {
        status { isOk() }
        jsonPath("$.apiKey") { doesNotExist() }
      }
    mvc.get("/api/v1/nhentai/settings").andExpect {
      status { isOk() }
      jsonPath("$.apiKeyConfigured") { value(true) }
      jsonPath("$.apiKey") { doesNotExist() }
    }
  }

  @Test
  @WithMockUser(roles = ["ADMIN"])
  fun `batch list and detail preserve millisecond timestamps`() {
    val createdAt = 1_798_363_080_096L
    val retryAt = createdAt + 30_000L
    val batch = queue.create("L", "disk", "query", "popular", emptyList())
    db.execute("UPDATE NHENTAI_BATCH SET CREATED_AT=?, RETRY_AT=? WHERE ID=?", createdAt, retryAt, batch)

    mvc.get("/api/v1/nhentai/batches").andExpect {
      status { isOk() }
      jsonPath("$.batches[0].allPages") { value(true) }
      jsonPath("$.batches[0].createdAt") { value(createdAt) }
      jsonPath("$.batches[0].retryAt") { value(retryAt) }
    }
    mvc.get("/api/v1/nhentai/batches/$batch").andExpect {
      status { isOk() }
      jsonPath("$.batch.allPages") { value(true) }
      jsonPath("$.batch.createdAt") { value(createdAt) }
      jsonPath("$.batch.retryAt") { value(retryAt) }
    }
  }

  @Test
  fun `cancelled previews and fully skipped selections retain their scope`() {
    val preview = queue.create("L", "disk", "query", "popular", emptyList())
    queue.cancel(preview)
    queue.remember(1)
    val selected = queue.create("L", "disk", "query", "popular", listOf(1))

    val batches = queue.list().associateBy { it.id }
    assertThat(batches.getValue(preview).allPages).isTrue()
    assertThat(batches.getValue(selected).allPages).isFalse()
    assertThat(batches.getValue(selected).skipped).isEqualTo(1)
  }

  @Test
  fun `overlapping snapshots only enqueue new ids once and can retry just failures`() {
    queue.remember(1)
    val batch = queue.create("L", "disk", "query", "popular", emptyList())
    val preview = next()
    assertThat(preview.id).isNull()
    queue.append(preview, CandidatePage(listOf(Candidate(1, 10), Candidate(2, 20)), 2))
    queue.append(next(), CandidatePage(listOf(Candidate(2, 20), Candidate(3, 30)), 2))
    val ready = queue.list(batch).single()
    assertThat(ready.state).isEqualTo("READY")
    assertThat(ready.allPages).isTrue()
    assertThat(ready.total).isEqualTo(2)
    assertThat(ready.pages).isEqualTo(50)
    assertThat(ready.skipped).isEqualTo(1)
    val second = queue.create("L", "disk", "query", "date", listOf(2, 2))
    queue.confirm(batch)
    assertThat(queue.list(batch).single().allPages).isTrue()
    assertThat(queue.list(second).single().allPages).isFalse()
    assertThat(queue.list(batch).single().skipped).isEqualTo(2)
    assertThat(queue.excluded(listOf(1, 2, 3, 4))).containsExactlyInAnyOrder(1, 2, 3)
    queue.cancel(second)
    val item = next()
    assertThat(item.id).isEqualTo(3)
    queue.failed(item, IntakeException("invalid file"))
    assertThat(queue.list(batch).single().failed).isEqualTo(1)
    assertThat(queue.known(3)).isFalse()
    queue.retry(batch)
    queue.published(next())
    queue.finish(next(), error = "registration")
    queue.retry(batch)
    assertThat(next().published).isTrue()
    queue.finish(next(), "book")
    assertThat(queue.known(3)).isTrue()
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    assertThat(queue.list(batch).single().done).isEqualTo(1)
  }

  @Test
  fun `api handles rate limit credential pause and raw tag counting`() {
    settings.update("", "test-only", 35, false)
    var status = HttpStatus.TOO_MANY_REQUESTS
    val client =
      NhentaiClient(
        WebClient.builder().exchangeFunction {
          Mono.just(ClientResponse.create(status).header("Retry-After", "300").build())
        },
        settings,
        dictionary,
        content,
      )
    val now = System.currentTimeMillis()
    assertThatThrownBy { client.test() }.isInstanceOf(IntakeException::class.java)
    assertThat(settings.read().nextDownloadAt).isGreaterThanOrEqualTo(now + 300000)
    assertThatThrownBy { settings.reserve() }.isInstanceOf(IntakeException::class.java)
    status = HttpStatus.UNAUTHORIZED
    assertThatThrownBy { client.test() }.isInstanceOf(IntakeException::class.java)
    assertThat(settings.read().credentialsInvalid).isTrue()
    settings.update("", "other-test", 35, false)
    assertThat(settings.read().credentialsInvalid).isFalse()
    val tags = listOf("tag" to "Bird", "tag" to "bird", "tag" to "tagsize_1", "artist" to "Bird", "language" to "chinese")
    val row = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf("tags" to tags.map { mapOf("type" to it.first, "name" to it.second) }))
    val gallery = client.gallery(row, emptyMap())
    assertThat(gallery.tagCount).isEqualTo(1)
    assertThat(gallery.tags.last().label).isEqualTo("中文")
    assertThat(client.gallery(mapper.readTree("""{"tag_ids":[999]}"""), emptyMap()).tagCount).isNull()
    assertThat(NhentaiClient.directId("https://nhentai.net/g/12/?ref=home")).isEqualTo(12)
    assertThat(NhentaiClient.directId("artist:\"poet\"")).isNull()
    listOf("http://nhentai.net", "https://nhentai.net.fake.org/", "https://example.org@nhentai.net/").forEach {
      assertThatThrownBy { NhentaiClient.trusted(it) }.isInstanceOf(IntakeException::class.java)
    }
  }

  @Test
  fun `mocked signed CBZ goes through real analyzer enrichment collision and crash recovery`() {
    val library = Library("local", root.toUri().toURL(), emptyTrashAfterScan = true)
    libraries.insert(library)
    dedup.saveLibrarySettings(DedupLibrarySettings(library.id, enabled = true, paused = true))
    settings.update(library.id, "test-only", 35, false)
    var downloads = 0
    var galleryId = 11L
    var zip = cbz("01.png")
    val client =
      NhentaiClient(
        WebClient.builder().exchangeFunction { request ->
          val uri = request.url()
          val response = ClientResponse.create(HttpStatus.OK)
          if (uri.host == "files.nhentai.net") {
            assertThat(request.headers().getFirst("Authorization")).isNull()
            downloads++
            response.body(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(zip)))
          } else {
            assertThat(request.headers().getFirst("Authorization")).isEqualTo("Key test-only")
            val body =
              if (uri.path.endsWith("/download")) {
                assertThat(uri.query).isEqualTo("format=cbz")
                """{"url":"https://files.nhentai.net/original.cbz","expires_at":4102444800}"""
              } else {
                """{"id":$galleryId,"num_pages":${if (galleryId == 11L) 1 else 2},"title":{"japanese":"Title?A","english":"Art & Music"},
               "tags":[{"type":"artist","name":"Poet"},{"type":"tag","name":"bird"},{"type":"parody","name":"original"}]}"""
              }
            response.header("Content-Type", "application/json").body(body)
          }
          Mono.just(response.build())
        },
        settings,
        dictionary,
        content,
      )
    val properties = KomgaProperties().apply { database.file = root.resolve("config/database.sqlite").toString() }

    fun worker() = NhentaiWorker(settings, queue, client, archive, lifecycle, hasher, properties, content)

    fun create() = queue.create(library.id, settings.mount(library), "art", "popular", listOf(galleryId))
    val first = create()
    worker().tick()
    assertThat(queue.list(first).single().error).isNull()
    val book = books.findAll().single { it.libraryId == library.id }
    assertThat(book.path).isEqualTo(root.resolve("Title A/Title A.cbz"))
    verify { emitter.analyzeBook(any<Book>(), any()) }
    assertThat(dedup.findAllWork().map { it.targetKey }).contains(book.id)
    assertThat(dedup.findLibrarySettings(library.id)?.paused).isTrue()
    assertThat(dedup.findLibrarySettings(library.id)?.autoResolveSuggestions).isFalse()
    bookLifecycle.analyzeAndPersist(book)
    val analyzed = media.findById(book.id)
    assertThat(analyzed.status).isEqualTo(Media.Status.READY)
    val source = extractor.extract(BookWithMedia(book, analyzed))!!
    assertThat(source.galleryId).isEqualTo(11)
    assertThat(source.originalTitle).isEqualTo("Art & Music")
    assertThat(source.originalSeries).isEqualTo(source.originalTitle)
    assertThat(source.contentTagCount).isEqualTo(1)
    assertThat(enrichment.observe(book.id)).isTrue()
    db.execute("UPDATE BOOK_ENRICHMENT_STATE SET STATUS='FAILED',LAST_ERROR='HTTP 403' WHERE BOOK_ID=? AND PROCESSOR='AI_TITLE'", book.id)
    val imported = queue.books(first).single()
    assertThat(imported.aiStatus).isEqualTo("FAILED")
    assertThat(imported.aiError).isEqualTo("HTTP 403")
    assertThat(imported.error).isNull()
    verifyTitleRetry(book, first)
    assertThat(queue.authors(book.id, null)).containsExactly("Poet")
    assertThat(queue.authors(null, book.seriesId)).containsExactly("Poet")
    val collision = client.gallery(11).copy(id = 13, subtitle = "Title:A")
    assertThat(archive.destination(library, collision).path).isEqualTo(root.resolve("Title A [13]/Title A [13].cbz"))
    assertThat(archive.filename(collision.copy(subtitle = "图".repeat(200))).toByteArray().size).isLessThanOrEqualTo(200)
    val user = KomgaUser("local@example.org", "")
    users.insert(user)
    progress.save(ReadProgress(book.id, user.id, 1, true))
    zip = cbz("01.png", "02.png")
    galleryId = 12L
    settingsDao.deleteSetting("NHENTAI_NEXT")
    val second = create()
    worker().tick()
    assertThat(queue.list(second).single().error).isNull()
    val secondBook = books.findAll().single { it.libraryId == library.id && it.id != book.id }
    assertThat(secondBook.path).isEqualTo(root.resolve("Title A [12]/Title A [12].cbz"))
    assertThat(books.findByIdOrNull(book.id)?.fileHash).isEqualTo(book.fileHash)
    // Simulate process loss after atomic move but before recording history.
    db.execute("DELETE FROM NHENTAI_HISTORY WHERE GALLERY_ID=12")
    db.execute("UPDATE NHENTAI_BATCH SET STATE='RUNNING' WHERE ID=?", second)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='WORKING',BOOK_ID=NULL WHERE BATCH_ID=?", second)
    worker().tick()
    assertThat(queue.books(second).single().bookId).isEqualTo(secondBook.id)
    bookLifecycle.analyzeAndPersist(secondBook)
    assertThat(enrichment.observe(secondBook.id)).isTrue()
    assertThat(progress.findByBookIdAndUserIdOrNull(book.id, user.id)?.page).isEqualTo(1)
    assertThat(media.findById(secondBook.id).pageCount).isEqualTo(2)
    assertThat(db.fetchOne("SELECT GALLERY_ID FROM NHENTAI_LIBRARY_SOURCE WHERE BOOK_ID=?", secondBook.id)?.get(0, Long::class.java)).isEqualTo(12)
    assertThat(queue.known(11)).isTrue()
    assertThat(queue.known(12)).isTrue()
    Files.delete(book.path)
    val skipped = create()
    assertThat(queue.list(skipped).single().skipped).isEqualTo(1)
    assertThat(downloads).isEqualTo(2)
  }

  @Test
  @Transactional
  fun `work archive lists and details return UTC completion dates and 64 bit sizes in numeric order`() {
    val library = Library("archive", root.toUri().toURL())
    libraries.insert(library)
    val owner = KomgaUser("archive-list@example.org", "", roles = setOf(UserRoles.ADMIN))
    users.insert(owner)
    val primary = KomgaPrincipal(owner)
    val sizes = listOf(900L, 3_567_890_123L)
    val workIds =
      sizes.mapIndexed { i, bytes ->
        val file = Files.createDirectories(root.resolve("works$i")).resolve("archive.cbz")
        Files.write(file, cbz("page$i.png"))
        val book = lifecycle.registerPublishedBook(library, file, 1, hasher.computeHash(file)) {}
        bookLifecycle.analyzeAndPersist(book)
        content.index(book)
        bookLifecycle.markReadProgressCompleted(book.id, owner)
        // Model indexed multi-GiB files without allocating them. Updating FILE_SIZE invalidates the link.
        db.execute("UPDATE BOOK SET FILE_SIZE=? WHERE ID=?", bytes, book.id)
        db.execute("UPDATE CONTENT_BOOK_LINK SET STATE='READY' WHERE BOOK_ID=?", book.id)
        val edition = content.edition(book.id)!!
        db.execute("UPDATE CONTENT_EDITION SET TITLE='archive-size-test' WHERE ID=?", edition)
        db.fetchOne("SELECT WORK_ID FROM CONTENT_EDITION WHERE ID=?", edition)!!.get(0, String::class.java)
      }
    db.execute("UPDATE CONTENT_USER_STATE SET COMPLETED_AT='2026-12-27 21:20:21.264' WHERE USER_ID=?", owner.id)
    for (endpoint in listOf("/api/v1/works", "/api/v1/works/cleanup")) {
      mvc.get("$endpoint?sort=size&query=archive-size-test") { with(user(primary)) }.andExpect {
        status { isOk() }
        jsonPath("$.total") { value(2) }
        jsonPath("$.bytes") { value(sizes.sum()) }
        jsonPath("$.items[0].bytes") { value(sizes.last()) }
        jsonPath("$.items[0].completedAt") { value("2026-12-27T21:20:21.264Z") }
      }
    }
    mvc.get("/api/v1/works/${workIds.last()}") { with(user(primary)) }.andExpect {
      status { isOk() }
      jsonPath("$.versions[0].completedAt") { value("2026-12-27T21:20:21.264Z") }
    }
  }

  @Test
  fun `completion survives reset and hard removal while cleanup verifies all copies before deleting`() {
    val library = Library("memory", root.toUri().toURL())
    libraries.insert(library)
    val owner = KomgaUser("memory@example.org", "", roles = setOf(UserRoles.ADMIN))
    users.insert(owner)
    val primary = KomgaPrincipal(owner)
    val booksToClean =
      (1..2).map { n ->
        val file = Files.createDirectories(root.resolve("clean" + n)).resolve("copy.cbz")
        Files.write(file, cbz("page" + n + ".png"))
        val book = lifecycle.registerPublishedBook(library, file, 1, hasher.computeHash(file)) {}
        bookLifecycle.analyzeAndPersist(book)
        content.index(book)
        bookLifecycle.markReadProgressCompleted(book.id, owner)
        book
      }
    val first = booksToClean.first()
    assertThat(memory.excludedSeries(owner.id)).contains(first.seriesId)
    bookLifecycle.deleteReadProgress(first, owner)
    assertThat(memory.excludedSeries(owner.id)).contains(first.seriesId)
    bookLifecycle.markReadProgressCompleted(first.id, owner)
    mvc.get("/api/v1/works/cleanup") { with(user(primary)) }.andExpect {
      status { isOk() }
      jsonPath("$.total") { value(2) }
      jsonPath("$.items[0].editionId") { isNotEmpty() }
      jsonPath("$.items[0].hash") { isNotEmpty() }
    }
    val choices = booksToClean.map { CleanupChoice(it.id, content.edition(it.id)!!, it.fileHash) }
    val interrupted = jobs.start(owner.id, "CLEANUP", choices)
    db.execute("UPDATE CONTENT_JOB_ITEM SET STATE='DELETING' WHERE JOB_ID=? AND BOOK_ID=?", interrupted, first.id)
    jobs.tick()
    assertThat(Files.exists(first.path)).isTrue()
    assertThatThrownBy { jobs.change(interrupted, owner.id, "retry") }.isInstanceOf(IllegalArgumentException::class.java)
    val id = jobs.start(owner.id, "CLEANUP", choices)
    val other = booksToClean.last().path
    val original = Files.readAllBytes(other)
    Files.write(other, original.copyOf().apply { this[21] = (this[21] + 1).toByte() })
    jobs.tick()
    assertThat(Files.exists(first.path)).isTrue()
    assertThat(Files.exists(other)).isTrue()
    assertThat(db.fetchOne("SELECT STATE FROM CONTENT_JOB WHERE ID=?", id)!!.get(0)).isEqualTo("FAILED")
    Files.write(other, original)
    jobs.change(id, owner.id, "retry")
    jobs.tick()
    assertThat(Files.exists(first.path)).isFalse()
    assertThat(Files.exists(other)).isFalse()
    val edition = choices.first().editionId
    bookLifecycle.deleteMany(booksToClean)
    assertThat(content.pages(edition)).hasSize(1)
    assertThat(db.fetchOne("SELECT 1 FROM CONTENT_BLOCKER WHERE ID=?", edition)).isNotNull()
    memory.read(owner.id, edition, false)
    assertThat(db.fetchOne("SELECT 1 FROM CONTENT_BLOCKER WHERE ID=?", edition)).isNull()
  }

  @Test
  fun `a different upload is blocked by a single read edition even after removal with no transitive blocking`() {
    val library = Library("archive", root.toUri().toURL())
    libraries.insert(library)
    val owner = KomgaUser("works@example.org", "", roles = setOf(UserRoles.ADMIN))
    users.insert(owner)

    fun fingerprint(
      start: Int,
      end: Int,
      id: Long,
    ): Fingerprint =
      Fingerprint(
        "edition-$id",
        listOf("author"),
        id,
        "file-$id",
        (start..end).mapIndexed { i, n ->
          DedupPageFeature("book", "", 1, i + 1, "body-$n", kotlin.random.Random(n).nextBytes(32), 100)
        },
      )

    fun book(
      id: Long,
      start: Int,
      end: Int,
    ): Book {
      val file = Files.createDirectories(root.resolve("edition$id")).resolve("book.cbz")
      Files.write(file, cbz("p$id.png"))
      val book = lifecycle.registerPublishedBook(library, file, 1, hasher.computeHash(file)) {}
      content.index(book, fingerprint(start, end, id))
      return book
    }
    val old = book(801, 1, 51)
    val edition = content.edition(old.id)!!
    val other = book(802, 1, 100)
    val second = content.edition(other.id)!!
    memory.read(owner.id, edition, true)
    assertThat(memory.excludedSeries(owner.id)).contains(old.seriesId, other.seriesId)
    assertThat(content.reviewPairs(old)).hasSize(1)
    memory.decide(edition, second, "PARTIAL", owner.id)
    assertThat(dedup.findPairDecisions(library.id)).hasSize(1)
    assertThat(memory.excludedSeries(owner.id)).doesNotContain(other.seriesId)
    bookLifecycle.deleteMany(listOf(old, other))
    val g = Gallery(803, "translated", "translated", 100, 0, emptyList(), 0, "", 0)
    assertThat(content.suppress(g, fingerprint(38, 137, 803))).isFalse()
    assertThat(content.suppress(g, fingerprint(2, 101, 803))).isTrue()
    assertThat(content.suppress(g, fingerprint(1, 100, 803))).isTrue()
    assertThat(queue.known(803)).isTrue()
    assertThat(db.fetchOne("SELECT 1 FROM NHENTAI_HISTORY WHERE GALLERY_ID=803")).isNull()
    assertThat(content.suppress(g.copy(id = 804), fingerprint(52, 100, 804))).isFalse()
    memory.read(owner.id, edition, false)
    assertThat(queue.known(803)).isFalse()
    assertThat(content.suppress(g, fingerprint(1, 100, 803))).isFalse()
  }

  @Test
  fun `precheck requires all four signals and revocation survives a repeated search`() {
    val owner = KomgaUser("signal@example.org", "", roles = setOf(UserRoles.ADMIN))
    users.insert(owner)
    val cover = BufferedImage(34, 32, BufferedImage.TYPE_INT_RGB)
    for (x in 0 until 34) for (y in 0 until 32) cover.setRGB(x, y, if (x / 2 % 2 == 0) 0xffffff else 0)
    val encoded = ByteArrayOutputStream().also { ImageIO.write(cover, "png", it) }.toByteArray()
    val hash = CoverPerceptualHasher().hash(encoded).hash
    for (id in listOf("version-a", "version-b", "version-c")) {
      db.execute("INSERT INTO CONTENT_WORK(ID) VALUES(?)", id)
      db.execute(
        """INSERT INTO CONTENT_EDITION(ID,WORK_ID,TITLE,TITLE_KEY,AUTHORS,PAGE_COUNT,COVER)
                 VALUES(?,?,'Volume 2','volume2','["artist"]',100,?)""",
        id,
        id,
        hash,
      )
    }
    memory.read(owner.id, "version-a", true)
    val gallery = Gallery(6803, "title", "[汉化组] Volume ２", 90, 0, listOf(IntakeTag("artist", "Artist", "Artist")), 1, "", 0)
    assertThat(content.precheck(gallery.copy(pages = 89)) { error("page mismatch") }).isFalse()
    assertThat(content.precheck(gallery.copy(tags = emptyList())) { error("no artist") }).isFalse()
    assertThat(content.precheck(gallery.copy(subtitle = "Volume 3")) { error("volume mismatch") }).isFalse()
    assertThat(content.precheck(gallery) { encoded }).isTrue()
    assertThat(queue.known(gallery.id)).isTrue()
    mvc.post("/api/v1/works/decisions/6803/revoke") { with(user(KomgaPrincipal(owner))) }.andExpect { status { isOk() } }
    assertThat(content.precheck(gallery) { error("revoked") }).isFalse()
    assertThat(queue.known(gallery.id)).isFalse()

    memory.decide("version-a", "version-b", "BOTH", owner.id)
    memory.decide("version-b", "version-c", "SAME", owner.id)
    assertThat(db.fetchOne("SELECT count(*) FROM CONTENT_BLOCKER WHERE ID LIKE 'version-%'")!!.get(0, Int::class.java)).isEqualTo(3)
    memory.decide("version-a", "version-c", "DISTINCT", owner.id)
    memory.merge("version-b", "version-c", automatic = true)
    assertThat(db.fetchOne("SELECT 1 FROM CONTENT_BLOCKER WHERE ID='version-c'")).isNull()
    assertThat(db.fetchOne("SELECT 1 FROM CONTENT_BLOCKER WHERE ID='version-b'")).isNotNull()
  }

  @Test
  fun `unsafe archive paths mismatched pages and symlinks are rejected`() {
    val input = root.resolve("input.zip")
    val output = Files.createFile(root.resolve("out.cbz"))
    val gallery = Gallery(10, "test", "test", 1, 0, emptyList(), 0, "", 0)
    Files.write(input, cbz("../unsafe.png"))
    assertThatThrownBy { archive.prepare(input, output, gallery) }.isInstanceOf(IntakeException::class.java)
    Files.write(input, cbz("1.png"))
    assertThatThrownBy { archive.prepare(input, output, gallery.copy(pages = 2)) }.isInstanceOf(IntakeException::class.java)
    Files.createSymbolicLink(root.resolve("test"), root.parent)
    assertThatThrownBy { archive.destination(Library("test", root.toUri().toURL()), gallery) }.isInstanceOf(IntakeException::class.java)
  }

  private fun verifyTitleRetry(
    book: Book,
    batch: String,
  ) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/chat/completions") { exchange ->
      val request = mapper.readTree(exchange.requestBody)
      val response =
        if (request.path("max_tokens").asInt() <= 1024)
          """{"choices":[{"finish_reason":"length","message":{"content":null}}]}"""
        else
          """{"choices":[{"finish_reason":"stop","message":{"content":"AAAA春日花园BBBB"}}]}"""
      val bytes = response.toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    val previousUrl = ai.aiBaseUrl
    val previousModel = ai.aiModel
    val previousKey = ai.aiApiKey
    val previousEnabled = ai.aiEnabled
    try {
      ai.aiBaseUrl = "http://127.0.0.1:${server.address.port}"
      ai.aiApiKey = "test-only"
      ai.aiModel = "test"
      ai.aiEnabled = true
      val processor = MetadataEnrichmentProcessor.AI_TITLE
      assertThat(enrichment.requestRun(book.id, processor)).isTrue()
      val revision = db.fetchOne("SELECT REVISION FROM BOOK_ENRICHMENT_STATE WHERE BOOK_ID=? AND PROCESSOR='AI_TITLE'", book.id)!!.get(0, Long::class.java)!!
      enrichment.process(book.id, processor, revision, 0)
      bookMetadata.refreshMetadata(book, setOf(BookMetadataPatchCapability.TITLE))
      seriesMetadata.refreshMetadata(series.findByIdOrNull(book.seriesId)!!)
      val imported = queue.books(batch).single()
      assertThat(imported.aiStatus).isEqualTo("SUCCESS")
      assertThat(imported.title).isEqualTo("春日花园")
      assertThat(db.fetchOne("SELECT TITLE FROM SERIES_METADATA WHERE SERIES_ID=?", book.seriesId)!!.get(0)).isEqualTo(imported.title)
    } finally {
      server.stop(0)
      ai.aiEnabled = previousEnabled
      ai.aiBaseUrl = previousUrl
      ai.aiModel = previousModel
      ai.aiApiKey = previousKey
    }
  }

  @Test
  fun `search fills pages after history and queue exclusions and keeps overflow in source order`() {
    val requests = mutableListOf<Int>()
    val client = searchClient(listOf(1L..25L, 26L..50L, 51L..75L, 75L..99L, 100L..105L), requests)
    (1L..24L).forEach(queue::remember)
    val pending = queue.create("L", "disk", "query", "popular", (26L..50L).toList())

    fun page(number: Int) = client.search("query", "popular", number, queue::excluded)
    val first = page(1)
    assertThat(first.results.map { it.id }).isEqualTo(listOf(25L) + (51L..74L))
    assertThat(first.skipped).isEqualTo(49)
    assertThat(first.totalPages).isNull()
    assertThat(first.scanning).isFalse()
    assertThat(requests).containsExactly(1, 2, 3)
    assertThat(page(2).results.map { it.id }).isEqualTo((75L..99L).toList())
    val last = page(3)
    assertThat(last.results.map { it.id }).isEqualTo((100L..105L).toList())
    assertThat(last.totalPages).isEqualTo(3)
    assertThat(last.scanned).isEqualTo(105)
    assertThat(page(1).results).isEqualTo(first.results)

    (100L..105L).forEach(queue::remember)
    val shortened = page(3)
    assertThat(shortened.page).isEqualTo(2)
    assertThat(shortened.totalPages).isEqualTo(2)
    assertThat(shortened.results.map { it.id }).isEqualTo((75L..99L).toList())
    queue.cancel(pending)
    assertThat(page(1).results.map { it.id }).isEqualTo((25L..49L).toList())
    assertThat(requests).containsExactly(1, 2, 3, 4, 5)

    // The full-batch preview must still enumerate the original source pages.
    val raw = client.candidates("query", "popular", 1)
    assertThat(raw.results.map { it.id }).isEqualTo((1L..25L).toList())
    assertThat(raw.totalPages).isEqualTo(5)
  }

  @Test
  fun `a sparse 252 page search fetches each source page once and fills the first page before the end`() {
    val requests = mutableListOf<Int>()
    val client = searchClient((0L..251L).map { (it * 25 + 1)..(it * 25 + 25) }, requests)
    val fresh = listOf(25L) + (1L..25L).map { it * 250 }

    fun page(number: Int): GalleryPage {
      repeat(63) {
        val result = client.search("art", "popular", number, { ids -> ids.toSet() - fresh.toSet() })
        if (!result.scanning) return result
      }
      error("Search did not make progress")
    }

    assertThat(page(1).results.map { it.id }).isEqualTo(fresh.take(25))
    assertThat(requests).hasSize(240)
    val last = page(2)
    assertThat(last.results.single().id).isEqualTo(fresh.last())
    assertThat(last.skipped).isEqualTo(6274)
    assertThat(last.totalPages).isEqualTo(2)
    assertThat(page(1).results.map { it.id }).isEqualTo(fresh.take(25))
    assertThat(requests).isEqualTo((1..252).toList())
  }

  @Test
  fun `search bounds work per request and never exposes a page of skipped results`() {
    val requests = mutableListOf<Int>()
    val client = searchClient((0L..5L).map { (it * 25 + 1)..(it * 25 + 25) }, requests)

    fun page(number: Int) = client.search("query", "date", number, queue::excluded)
    (1L..100L).forEach(queue::remember)
    (126L..150L).forEach(queue::remember)
    val progress = page(1)
    assertThat(progress.scanning).isTrue()
    assertThat(progress.scanned).isEqualTo(100)
    assertThat(progress.totalPages).isNull()
    assertThat(requests).containsExactly(1, 2, 3, 4)
    val first = page(1)
    assertThat(first.results.map { it.id }).isEqualTo((101L..125L).toList())
    assertThat(first.totalPages).isNull()
    assertThat(requests).containsExactly(1, 2, 3, 4, 5)
    val end = page(2)
    assertThat(end.results).isEqualTo(first.results)
    assertThat(end.page).isEqualTo(1)
    assertThat(end.totalPages).isEqualTo(1)
    assertThat(end.scanning).isFalse()
    (101L..125L).forEach(queue::remember)
    val empty = page(1)
    assertThat(empty.results).isEmpty()
    assertThat(empty.skipped).isEqualTo(150)
    assertThat(empty.totalPages).isZero()
    assertThat(empty.scanning).isFalse()
    assertThat(requests).containsExactly(1, 2, 3, 4, 5, 6)
    assertThat(client.search("query", "date", 1, queue::excluded, refresh = true).scanning).isTrue()
    assertThat(requests.takeLast(4)).containsExactly(1, 2, 3, 4)
    assertThatThrownBy { page(0) }.isInstanceOf(IntakeException::class.java)
  }

  private fun searchClient(
    pages: List<LongRange>,
    requests: MutableList<Int>,
  ) = NhentaiClient(
    WebClient.builder().exchangeFunction { req ->
      assertThat(req.url().path).isEqualTo("/api/v2/search")
      val page =
        req
          .url()
          .query
          .substringAfter("page=")
          .toInt()
      requests.add(page)
      val rows = pages[page - 1].map { mapOf("id" to it, "num_pages" to 10) }
      Mono.just(
        ClientResponse
          .create(HttpStatus.OK)
          .header("Content-Type", "application/json")
          .body(mapper.writeValueAsString(mapOf("result" to rows, "num_pages" to pages.size)))
          .build(),
      )
    },
    settings,
    dictionary,
    content,
  )

  @Test
  fun `native search syntax is encoded once and tags are batched only for new works`() {
    val requests = mutableListOf<String>()
    settings.update("", "test-only", 35, false)
    queue.remember(55)
    val ids = (1..101).joinToString(",")
    val client =
      NhentaiClient(
        WebClient.builder().exchangeFunction { req ->
          val uri = req.url()
          requests += uri.path
          val body =
            when (uri.path) {
              "/api/v2/search" -> {
                assertThat(uri.rawQuery).contains("query=artist%3A%22A%2BB%20%26%20C%22", "sort=popular")
                """{"result":[{"id":55,"num_pages":2,"tag_ids":[999]},{"id":56,"num_pages":4,"thumbnail":"test/a.png","tag_ids":[$ids]}],"num_pages":2}"""
              }
              "/api/v2/tags/ids" -> {
                val chunk = uri.query.substringAfter("ids=").split(",")
                assertThat(chunk).hasSizeLessThanOrEqualTo(100).doesNotContain("999")
                mapper.writeValueAsString(chunk.map { mapOf("type" to "tag", "id" to it.toInt(), "name" to "tag-$it") })
              }
              "/api/v2/cdn" -> """{"thumb_servers":["https://t1.nhentai.net","https://t2.nhentai.net"]}"""
              else -> {
                assertThat(req.headers().getFirst("Authorization")).isNull()
                if (uri.host == "t1.nhentai.net") return@exchangeFunction Mono.just(ClientResponse.create(HttpStatus.BAD_GATEWAY).build())
                assertThat(uri.toString()).isEqualTo("https://t2.nhentai.net/test/a.png")
                return@exchangeFunction Mono.just(
                  ClientResponse
                    .create(HttpStatus.OK)
                    .header("Content-Type", "image/png")
                    .body("test")
                    .build(),
                )
              }
            }
          Mono.just(
            ClientResponse
              .create(HttpStatus.OK)
              .header("Content-Type", "application/json")
              .body(body)
              .build(),
          )
        },
        settings,
        dictionary,
        content,
      )
    repeat(2) {
      val result = client.search("""artist:"A+B & C"""", "popular", 1, queue::excluded)
      assertThat(result.skipped).isEqualTo(1)
      assertThat(result.results.single().tagCount).isEqualTo(101)
      assertThat(result.results.single().id).isEqualTo(56)
    }
    assertThat(requests.count { it.endsWith("/tags/ids") }).isEqualTo(2)
    assertThat(client.cover(56, false).second).isEqualTo("test".toByteArray())
    assertThat(requests.count { it.endsWith("/test/a.png") }).isEqualTo(2)
  }

  @Test
  fun `search filters are isolated from the unfiltered cache and match automatic paging`() {
    settings.update("", "test-only", 35, false)
    val client =
      NhentaiClient(
        WebClient.builder().exchangeFunction { req ->
          val body =
            when (req.url().path) {
              "/api/v2/search" ->
                """{"result":[{"id":91,"num_pages":17,"num_favorites":999,"tag_ids":[1]},
          {"id":92,"num_pages":20,"num_favorites":100,"tag_ids":[1,2]},
          {"id":93,"num_pages":20,"num_favorites":107,"tag_ids":[1]},
          {"id":94,"num_pages":26,"num_favorites":40,"tag_ids":[1]},{"id":95,"num_pages":25,"num_favorites":500,"tag_ids":[]}],"num_pages":1}"""
              "/api/v2/tags/ids" -> """[{"id":1,"type":"language","name":"chinese"},{"id":2,"type":"tag","name":"bird"}]"""
              else -> error("unexpected request")
            }
          Mono.just(
            ClientResponse
              .create(HttpStatus.OK)
              .header("Content-Type", "application/json")
              .body(body)
              .build(),
          )
        },
        settings,
        dictionary,
        content,
      )
    val filters = IntakeFilters(18, 30, 100, true, "other，bird")
    val page = client.search("test", "date", 1, queue::excluded, filters = filters)
    assertThat(page.results.map { it.id }).containsExactly(93)
    assertThat(page.skipped).isEqualTo(4)
    assertThat(client.search("test", "date", 1, queue::excluded).results).hasSize(5)
    assertThat(
      client
        .candidates("test", "date", 1, queue::excluded, filters)
        .results
        .filterNot { it.filtered }
        .map { it.id },
    ).containsExactly(93)
    assertThatThrownBy { client.search("test", "date", 1, queue::excluded, filters = IntakeFilters(20, 10)) }.isInstanceOf(IntakeException::class.java)
  }

  private fun next() = queue.next(Long.MAX_VALUE, true, true)!!

  private fun indexed(
    library: Library,
    name: String,
    seed: Int,
    count: Int,
  ): Book {
    val file = Files.createDirectories(root.resolve(name)).resolve(name + ".cbz")
    ZipOutputStream(Files.newOutputStream(file)).use { zip ->
      for (i in 1..count) {
        val image = BufferedImage(34, 32, BufferedImage.TYPE_INT_RGB)
        val random = kotlin.random.Random(seed + i)
        for (x in 0 until 34) for (y in 0 until 32) image.setRGB(x, y, random.nextInt())
        zip.putNextEntry(ZipEntry("page$i.png"))
        ImageIO.write(image, "png", zip)
        zip.closeEntry()
      }
    }
    val book = lifecycle.registerPublishedBook(library, file, count, hasher.computeHash(file)) {}
    bookLifecycle.analyzeAndPersist(book)
    content.index(book)
    return book
  }

  @Test
  fun `automatic preview is read only and verified cleanup retains history without duplicate decisions`() {
    val library = Library("auto", root.toUri().toURL())
    val owner = KomgaUser("auto@example.org", "", roles = setOf(UserRoles.ADMIN))
    libraries.insert(library)
    users.insert(owner)
    val smaller = indexed(library, "short", 34871, 5)
    val larger = indexed(library, "long", 34871, 8)
    val first = content.edition(smaller.id)!!
    val api = "/api/v1/dedup/automation"
    mvc.get("$api/records") { with(user("unprivileged")) }.andExpect { status { isForbidden() } }
    val admin = KomgaPrincipal(owner)
    mvc
      .post("$api/runs") {
        with(user(admin))
        contentType = org.springframework.http.MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("libraryId" to library.id))
      }.andExpect {
        status { isOk() }
        jsonPath("$.candidates") { value(1) }
        jsonPath("$.items[0].bookId") { value(smaller.id) }
        jsonPath("$.items[0].targetBook") { value(larger.id) }
      }
    assertThat(automation.configured()).isFalse()
    assertThat(Files.exists(smaller.path)).isTrue()
    val run = automation.run(owner.id, library.id, true)
    assertThat(automation.status(run)!!["pending"].toString()).isEqualTo("1")
    automation.tick()
    assertThat(automation.status(run)!!["deleted"].toString()).isEqualTo("1")
    assertThat(Files.exists(smaller.path)).isFalse()
    assertThat(Files.exists(larger.path)).isTrue()
    assertThat(content.pages(first)).hasSize(5)
    assertThat(books.findByIdOrNull(smaller.id)!!.deletedDate).isNotNull()
    assertThat(automation.preview(owner.id, library.id)["candidates"]).isEqualTo(0)
    automation.run(owner.id, library.id)
    assertThat(db.fetchOne("SELECT count(*) FROM CONTENT_ACTION WHERE BOOK_ID=?", smaller.id)!!.get(0, Int::class.java)).isEqualTo(1)
    mvc.get("$api/records?filter=DELETED") { with(user(admin)) }.andExpect {
      status { isOk() }
      jsonPath("$.items[0].matched") { value(5) }
    }
  }

  @Test
  fun `changed keeper files pins and interrupted deletions stop automatic unlink`() {
    val library = Library("guard", root.toUri().toURL())
    val owner = KomgaUser("guard@example.org", "", roles = setOf(UserRoles.ADMIN))
    libraries.insert(library)
    users.insert(owner)
    val pairs =
      (1..4).map { index ->
        indexed(library, "small$index", 50000 + index * 100, 5) to indexed(library, "large$index", 50000 + index * 100, 7)
      }
    val run = automation.run(owner.id, library.id, true)

    fun action(index: Int) = db.fetchOne("SELECT ID FROM CONTENT_ACTION WHERE RUN_ID=? AND BOOK_ID=?", run, pairs[index].first.id)!!.get(0, String::class.java)!!
    val keeper = pairs[0].second.path
    Files.write(keeper, Files.readAllBytes(keeper).apply { this[42] = (this[42] + 1).toByte() })
    journal.keep(action(1))
    journal.state(action(2), "QUEUED", "DELETING")
    bookLifecycle.markReadProgressCompleted(pairs[3].first.id, owner)
    automation.tick()
    assertThat(journal.detail(action(0))!!["state"]).isEqualTo("ERROR")
    assertThat(journal.detail(action(1))!!["state"]).isEqualTo("KEPT")
    assertThat(journal.detail(action(2))!!["state"]).isEqualTo("UNCERTAIN")
    assertThat(journal.detail(action(3))!!["state"]).isEqualTo("ERROR")
    assertThat(memory.excludedSeries(owner.id)).doesNotContain(pairs[1].first.seriesId)
    pairs.forEach { assertThat(Files.exists(it.first.path)).isTrue() }
  }

  @Test
  fun `staged winner is published and a skipped translation can be forced without displacing existing keeper`() {
    val library = Library("staged", root.toUri().toURL())
    val owner = KomgaUser("staged@example.org", "", roles = setOf(UserRoles.ADMIN))
    libraries.insert(library)
    users.insert(owner)
    val existing = indexed(library, "existing", 65230, 8)
    val pages = content.pages(content.edition(existing.id)!!)
    val gallery = Gallery(73761, "title", "title", 5, 0, emptyList(), 0, "", 0)
    val translated = Fingerprint("translation", emptyList(), gallery.id, "staged-checksum", pages.take(5).map { it.copy(exactHash = "edited-" + it.pageNumber) })
    val longer = translated.copy(pages = pages + pages.take(2).map { it.copy(pageNumber = it.pageNumber + 8) })
    assertThat(content.suppress(gallery.copy(pages = 10), longer)).isFalse()
    assertThat(content.suppress(gallery, translated)).isTrue()
    assertThat(queue.known(gallery.id)).isTrue()
    val decision = db.fetchOne("SELECT ID,EXACT,MATCHED FROM CONTENT_ACTION WHERE GALLERY_ID=?", gallery.id)!!
    assertThat(decision.get("EXACT", Int::class.java)).isEqualTo(0)
    assertThat(decision.get("MATCHED", Int::class.java)).isEqualTo(5)
    journal.keep(decision.get("ID", String::class.java)!!)
    assertThat(queue.known(gallery.id)).isFalse()
    assertThat(content.suppress(gallery, translated)).isFalse()
    val restored = indexed(library, "forced", 65230, 5)
    content.keepOnIntake(restored.id, gallery.id, true)
    assertThat(automation.preview(owner.id, library.id)["filtered"]).isEqualTo(0)
    assertThat(memory.excludedSeries(owner.id)).doesNotContain(existing.seriesId, restored.seriesId)
  }

  @Test
  fun `automatic records preserve UTC timestamps large file sizes and the idle sweep deadline`() {
    val library = Library("wide", root.toUri().toURL())
    val owner = KomgaUser("wide@example.org", "", roles = setOf(UserRoles.ADMIN))
    libraries.insert(library)
    users.insert(owner)
    val id = automation.run(owner.id, library.id, true)
    val bytes = 3_567_890_123L
    val date = "2026-12-29 09:39:39"
    val utc = "2026-12-29T09:39:39Z"
    db.execute("UPDATE CONTENT_RUN SET BYTES=?,CREATED_AT=? WHERE ID=?", bytes, date, id)
    db.execute(
      """INSERT INTO CONTENT_ACTION(ID,RUN_ID,TARGET_ID,TITLE,TARGET_TITLE,REASON,STATE,MATCHED,PAGES,TARGET_PAGES,EXACT,BYTES,UPDATED_AT)
      VALUES(?,?,'version','test','copy','OVERLAP','DELETED',10,10,20,10,?,?)""",
      id,
      id,
      bytes,
      date,
    )
    try {
      val result = automation.status(id)!!
      assertThat(result["bytes"]).isEqualTo(bytes)
      assertThat(result["freed"]).isEqualTo(bytes)
      assertThat(result["createdAt"]).isEqualTo(utc)
      assertThat(journal.detail(id)!!["bytes"]).isEqualTo(bytes)
      assertThat(journal.detail(id)!!["updatedAt"]).isEqualTo(utc)
      assertThat((journal.records("ALL", 0, 10)["stats"] as Map<*, *>)["bytes"] as Long).isGreaterThanOrEqualTo(bytes)
      automation.tick()
      assertThat(db.fetchOne("SELECT count(*) FROM CONTENT_RUN WHERE LIBRARY_ID=?", library.id)!!.get(0, Int::class.java)).isEqualTo(1)
    } finally {
      db.execute("DELETE FROM CONTENT_ACTION WHERE ID=?", id)
    }
  }

  @Test
  @Transactional
  fun `refill counts only net visible ready additions and stops reserving at the goal`() {
    val library = Library("refill", root.toUri().toURL())
    val owner = KomgaUser("refill@example.org", "", roles = setOf(UserRoles.ADMIN))
    libraries.insert(library)
    users.insert(owner)
    settings.update(library.id, "test-only", 35, false)
    indexed(library, "present", 880000, 6)
    queue.remember(91000)
    val batch = queue.create(library.id, "disk", "refill", "date", emptyList(), owner = owner.id, goal = 2)

    fun status() = queue.list(batch).single()
    queue.pause(batch, true)
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    assertThat(status().paused).isTrue()
    queue.pause(batch, false)
    val page = next()
    assertThat(page.id).isNull()
    queue.append(page, CandidatePage((91000L..91003L).map { Candidate(it, 10) }, 2))
    assertThat(queue.excluded(listOf(91001, 91002, 91003))).containsExactly(91001)
    queue.finish(next(), reason = "CONTENT")
    queue.failed(next(), IntakeException("broken"))

    fun publish(
      id: Long,
      name: String,
      seed: Int,
      pages: Int,
    ): Book {
      val work = next()
      assertThat(work.id).isEqualTo(id)
      val book = indexed(library, name, seed, pages)
      assertThat(queue.startDownload(work)).isTrue()
      val gallery = Gallery(id, name, name, pages, 0, emptyList(), 0, "", 0)
      assertThat(queue.prepared(work, gallery, name, book.fileHash)).isTrue()
      queue.published(work)
      queue.finish(work, book.id, bytes = book.fileSize)
      return book
    }
    publish(91003, "upgrade", 880000, 9)
    val second = next()
    assertThat(second.id).isNull()
    assertThat(status().added).isZero()
    assertThat(queue.books(batch).last().outcome).isEqualTo("UPGRADE")
    queue.append(second, CandidatePage((91004L..91007L).map { Candidate(it, 10) }, 2))
    val small = publish(91004, "new", 881000, 6)
    db.execute("UPDATE CONTENT_BOOK_LINK SET STATE='PENDING' WHERE BOOK_ID=?", small.id)
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    assertThat(status().phase).isEqualTo("VERIFYING")
    db.execute("UPDATE CONTENT_BOOK_LINK SET STATE='READY' WHERE BOOK_ID=?", small.id)
    val winner = publish(91005, "longer", 881000, 10)
    assertThat(status().added).isEqualTo(1)
    val last = publish(91006, "last", 882000, 7)
    assertThat(status().added).isEqualTo(1)
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    val done = status()
    assertThat(done.state).isEqualTo("COMPLETED")
    assertThat(done.endReason).isEqualTo("GOAL")
    assertThat(done.added).isEqualTo(2)
    assertThat(done.done).isEqualTo(4)
    assertThat(done.addedBytes).isEqualTo(winner.fileSize + last.fileSize)
    assertThat(done.bytes).isGreaterThan(done.addedBytes)
    mvc.get("/api/v1/nhentai/overview") { with(user(KomgaPrincipal(owner))) }.andExpect {
      jsonPath("$.total") { value(5) }
      jsonPath("$.unread") { value(3) }
      jsonPath("$.today") { value(3) }
      jsonPath("$.cleanBytes") { value(0) }
    }
    assertThat(done.failed).isEqualTo(1)
    assertThat(done.skipCounts).containsEntry("HISTORY", 1).containsEntry("CONTENT", 1)
    assertThat(queue.excluded(listOf(91007))).isEmpty()
  }

  @Test
  fun `refill exhausts filtered pages and stops at download limit without scheduling more`() {
    val batch = queue.create("L", "disk", "q", "date", emptyList(), owner = "u", goal = 1, maxDownloads = 1)
    queue.append(next(), CandidatePage(listOf(Candidate(201, 8, true)), 2))
    val more = next()
    assertThat(more.page).isEqualTo(1)
    queue.append(more, CandidatePage(listOf(Candidate(202, 11), Candidate(203, 30)), 2))
    val download = next()
    assertThat(queue.startDownload(download)).isTrue()
    queue.finish(download, reason = "CONTENT")
    val done = queue.list(batch).single()
    assertThat(done.added).isZero()
    assertThat(done.endReason).isEqualTo("LIMIT")
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    val empty = queue.create("L", "disk", "z", "date", emptyList(), owner = "u", goal = 25)
    queue.append(next(), CandidatePage(emptyList(), 0))
    assertThat(queue.list(empty).single().endReason).isEqualTo("EXHAUSTED")
    val selected = queue.create("L", "disk", "z", "date", listOf(401, 402))
    queue.failed(next(), IntakeException("bad"))
    queue.failed(next(), IntakeException("bad"))
    queue.retry(selected, 402L)
    val single = next()
    assertThat(single.id).isEqualTo(402)
    queue.finish(single, reason = "KNOWN")
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    assertThat(queue.list(selected).single().failed).isEqualTo(1)
  }

  @Test
  @Transactional
  fun `saved plans snapshot search filters and do not download on save`() {
    val library = Library("plans", root.toUri().toURL())
    libraries.insert(library)
    val owner = KomgaUser("plans@example.org", "", roles = setOf(UserRoles.ADMIN))
    users.insert(owner)
    val primary = KomgaPrincipal(owner)
    settings.update(library.id, "test-only", 35, false)
    val response =
      mvc
        .post("/api/v1/nhentai/plans") {
          with(user(primary))
          contentType = org.springframework.http.MediaType.APPLICATION_JSON
          content = """{"name":"recent","query":"q","goal":21,"filters":{"minPages":12,"chineseOnly":true,"excludeTags":"bird"}}"""
        }.andExpect { status { isOk() } }
        .andReturn()
        .response
    val plan = mapper.readTree(response.contentAsByteArray).path("id").asText()
    assertThat(queue.hasWork()).isFalse()
    mvc.post("/api/v1/nhentai/plans/$plan/run") { with(user(primary)) }.andExpect { status { isOk() } }
    mvc.get("/api/v1/nhentai/plans") { with(user(primary)) }.andExpect {
      jsonPath("$[0].name") { value("recent") }
      jsonPath("$[0].lastRun") { isNumber() }
    }
    val batch = queue.list().single()
    assertThat(batch.goal).isEqualTo(21)
    assertThat(batch.allPages).isFalse()
    val work = next()
    assertThat(work.filters.minPages).isEqualTo(12)
    assertThat(work.filters.chineseOnly).isTrue()
    assertThat(work.filters.excludeTags).isEqualTo("bird")
    val gallery = Gallery(1, "a", "a", 12, 20, listOf(IntakeTag("language", "chinese", "中文")), 0, "", 0)
    assertThat(work.filters.rejected(gallery)).isFalse()
    assertThat(work.filters.rejected(gallery.copy(tags = gallery.tags + IntakeTag("tag", "bird", "鸟")))).isTrue()
    mvc.get("/api/v1/nhentai/overview") { with(user(primary)) }.andExpect { status { isOk() } }
    mvc
      .post("/api/v1/nhentai/batches") {
        with(user(primary))
        contentType = org.springframework.http.MediaType.APPLICATION_JSON
        content = """{"query":"q","goal":2,"allPages":true}"""
      }.andExpect { status { isBadRequest() } }
  }

  @Test
  fun `manual retry of a capped refill cannot extend the original run or reserve the next candidate`() {
    val batch = queue.create("L", "disk", "refill", "date", emptyList(), owner = "u", goal = 1, maxDownloads = 1)
    queue.append(next(), CandidatePage(listOf(Candidate(205, 9), Candidate(206, 12)), 3))
    val download = next()
    queue.pause(batch, true)
    assertThat(queue.startDownload(download)).isFalse()
    assertThat(queue.next(Long.MAX_VALUE, true, true)).isNull()
    queue.pause(batch, false)
    val resumed = next()
    assertThat(resumed.id).isEqualTo(205L)
    assertThat(queue.startDownload(resumed)).isTrue()
    queue.failed(resumed, IntakeException("temporary", 503))
    val done = queue.list(batch).single()
    assertThat(done.endReason).isEqualTo("LIMIT")
    assertThat(done.failed).isEqualTo(1)
    assertThat(done.skipCounts).containsEntry("LIMIT", 1)
    queue.retry(batch, 205)
    val retry = next()
    assertThat(retry.batch).isNotEqualTo(batch)
    assertThat(retry.id).isEqualTo(205L)
    assertThat(queue.list(batch).single()).isEqualTo(done)
    assertThat(queue.startDownload(retry)).isTrue()
    queue.finish(retry, reason = "CONTENT")
    assertThat(queue.hasWork()).isFalse()
  }

  @Test
  fun `pausing a scan at the last page does not strand a confirmed full selection`() {
    val batch = queue.create("L", "disk", "full", "date", emptyList())
    val scan = next()
    queue.pause(batch, true)
    queue.append(scan, CandidatePage(listOf(Candidate(303, 2)), 1))
    assertThat(queue.list(batch).single().paused).isFalse()
    queue.confirm(batch)
    assertThat(next().id).isEqualTo(303L)
    queue.cancel(batch)
    assertThat(queue.list(batch).single().skipCounts).containsEntry("CANCELLED", 1)
    assertThat(queue.hasWork()).isFalse()
  }

  private fun cbz(vararg names: String): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
      names.forEach { name ->
        zip.putNextEntry(ZipEntry(name))
        ImageIO.write(BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "png", zip)
        zip.closeEntry()
      }
    }
    return output.toByteArray()
  }
}
