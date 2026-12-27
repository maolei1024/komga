package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookWithMedia
import org.gotson.komga.domain.model.DedupLibrarySettings
import org.gotson.komga.domain.model.KomgaUser
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.model.ReadProgress
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.DedupRepository
import org.gotson.komga.domain.persistence.KomgaUserRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.domain.persistence.ReadProgressRepository
import org.gotson.komga.domain.service.BookLifecycle
import org.gotson.komga.domain.service.LibraryContentLifecycle
import org.gotson.komga.domain.service.MetadataEnrichmentLifecycle
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.hash.Hasher
import org.gotson.komga.infrastructure.jooq.main.ServerSettingsDao
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentDictionaryService
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentSourceExtractor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.put
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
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
  @Autowired private val extractor: MetadataEnrichmentSourceExtractor,
  @Autowired private val hasher: Hasher,
  @Autowired private val archive: NhentaiArchive,
) {
  @MockkBean(relaxed = true)
  private lateinit var emitter: TaskEmitter

  @TempDir
  lateinit var root: Path

  @AfterEach
  fun reset() {
    db.execute("DELETE FROM NHENTAI_ITEM")
    db.execute("DELETE FROM NHENTAI_BATCH")
    db.execute("DELETE FROM NHENTAI_HISTORY")
    db.execute("DELETE FROM SERVER_SETTINGS WHERE KEY LIKE 'NHENTAI_%'")
  }

  @Test
  @WithMockUser
  fun `regular user cannot access settings search or covers`() {
    listOf("settings", "search?query=art", "galleries/1/cover", "batches", "authors?bookId=1").forEach {
      mvc.get("/api/v1/nhentai/$it").andExpect { status { isForbidden() } }
    }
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
  fun `overlapping snapshots only enqueue new ids once and can retry just failures`() {
    queue.remember(1)
    val batch = queue.create("L", "disk", "query", "popular", emptyList())
    val preview = next()
    assertThat(preview.id).isNull()
    queue.append(preview, CandidatePage(listOf(Candidate(1, 10), Candidate(2, 20)), 2))
    queue.append(next(), CandidatePage(listOf(Candidate(2, 20), Candidate(3, 30)), 2))
    val ready = queue.list(batch).single()
    assertThat(ready.state).isEqualTo("READY")
    assertThat(ready.pages).isEqualTo(50)
    assertThat(ready.skipped).isEqualTo(1)
    val second = queue.create("L", "disk", "query", "date", listOf(2, 2))
    queue.confirm(batch)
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
  fun `mocked signed CBZ goes through real analyzer enrichment overwrite and crash recovery`() {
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
               "tags":[{"type":"artist","name":"Poet"},{"type":"tag","name":"bird"}]}"""
              }
            response.header("Content-Type", "application/json").body(body)
          }
          Mono.just(response.build())
        },
        settings,
        dictionary,
      )
    val properties = KomgaProperties().apply { database.file = root.resolve("config/database.sqlite").toString() }

    fun worker() = NhentaiWorker(settings, queue, client, archive, lifecycle, hasher, properties)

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
    assertThat(source.contentTagCount).isEqualTo(1)
    assertThat(enrichment.observe(book.id)).isTrue()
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
    assertThat(books.findAll().single { it.libraryId == library.id }.id).isEqualTo(book.id)
    assertThat(books.findByIdOrNull(book.id)?.fileHash).isNotEqualTo(book.fileHash)
    // Simulate process loss after atomic move but before recording history.
    db.execute("DELETE FROM NHENTAI_HISTORY WHERE GALLERY_ID=12")
    db.execute("UPDATE NHENTAI_BATCH SET STATE='RUNNING' WHERE ID=?", second)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='WORKING',BOOK_ID=NULL WHERE BATCH_ID=?", second)
    worker().tick()
    assertThat(queue.books(second).single().bookId).isEqualTo(book.id)
    val replaced = books.findByIdOrNull(book.id)!!
    bookLifecycle.analyzeAndPersist(replaced)
    assertThat(enrichment.observe(book.id)).isTrue()
    assertThat(progress.findByBookIdAndUserIdOrNull(book.id, user.id)?.page).isEqualTo(2)
    assertThat(media.findById(book.id).pageCount).isEqualTo(2)
    assertThat(db.fetchOne("SELECT GALLERY_ID FROM NHENTAI_LIBRARY_SOURCE WHERE BOOK_ID=?", book.id)?.get(0, Long::class.java)).isEqualTo(12)
    assertThat(queue.known(11)).isTrue()
    assertThat(queue.known(12)).isTrue()
    Files.delete(book.path)
    val skipped = create()
    assertThat(queue.list(skipped).single().skipped).isEqualTo(1)
    assertThat(downloads).isEqualTo(2)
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

  private fun next() = queue.next(Long.MAX_VALUE, true, true)!!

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
