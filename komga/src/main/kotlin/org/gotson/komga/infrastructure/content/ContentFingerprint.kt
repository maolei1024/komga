package org.gotson.komga.infrastructure.content

import com.fasterxml.jackson.databind.ObjectMapper
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookPage
import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.domain.service.BookAnalyzer
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.dedup.CoverPerceptualHasher
import org.gotson.komga.infrastructure.hash.Hasher
import org.gotson.komga.infrastructure.nhentai.Gallery
import org.gotson.komga.infrastructure.nhentai.NhentaiClient
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipFile

data class Fingerprint(
  val title: String,
  val authors: List<String>,
  val source: Long?,
  val hash: String,
  val pages: List<DedupPageFeature>,
  val width: Int = 0,
)

@Service
class ContentFingerprint(
  private val db: DSLContext,
  private val media: MediaRepository,
  private val mapper: ObjectMapper,
  private val analyzer: BookAnalyzer,
  private val perceptual: CoverPerceptualHasher,
  private val hasher: Hasher,
  properties: KomgaProperties,
) {
  private val staging =
    Path
      .of(properties.database.file)
      .toAbsolutePath()
      .parent
      .resolve("content-staging")

  fun cover(bytes: ByteArray) = perceptual.hash(bytes).hash

  fun hashPage(
    id: String,
    hash: String,
    number: Int,
    page: BookPage,
    bytes: ByteArray,
    edge: (Int) -> Unit = {},
  ): DedupPageFeature {
    val result = perceptual.hash(bytes)
    edge(result.shortEdge)
    return DedupPageFeature(id, hash, 1, number, analyzer.hashPage(page, bytes), result.hash, result.quality)
  }

  fun staged(
    path: Path,
    gallery: Gallery,
    checksum: String,
  ): Fingerprint = extract(path, checksum, null, gallery, null)

  fun book(
    book: Book,
    cache: (String) -> List<DedupPageFeature> = { emptyList() },
  ): Fingerprint {
    val path = book.path
    val before = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    check(before.isRegularFile && before.size() == book.fileSize && book.fileSize > 0) { "文件大小已变化" }
    Files.createDirectories(staging)
    check(Files.getFileStore(staging).usableSpace > book.fileSize + NhentaiClient.RESERVE) { "本地暂存空间不足" }
    // ContentArchive serializes local indexing. Reuse the one temporary path
    // so an unclean shutdown cannot accumulate old copies.
    val copy = staging.resolve("index.part")
    Files.deleteIfExists(copy)
    try {
      Files.copy(path, copy)
      val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
      check(Files.size(copy) == before.size() && before.fileKey() == after.fileKey() && before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()) { "暂存时原文件变化" }
      val hash = hasher.computeHash(copy)
      val known = media.findByIdOrNull(book.id)?.pages?.takeIf { it.isNotEmpty() }
      return extract(copy, hash, book, null, known, cache(hash))
    } finally {
      Files.deleteIfExists(copy)
    }
  }

  private fun extract(
    path: Path,
    hash: String,
    book: Book?,
    gallery: Gallery?,
    known: List<BookPage>?,
    cached: List<DedupPageFeature> = emptyList(),
  ): Fingerprint =
    ZipFile(path.toFile()).use { zip ->
      val entries =
        zip
          .entries()
          .asSequence()
          .filterNot { it.isDirectory }
          .toList()
      val metadata =
        entries
          .firstOrNull { it.name.equals("metadata.json", true) && it.size in 1..1048576 }
          ?.let { runCatching { zip.getInputStream(it).use { stream -> mapper.readTree(stream.readNBytes(1048576)) } }.getOrNull() }
      val source = book?.let { db.fetchOne("SELECT INPUT_JSON FROM BOOK_ENRICHMENT_SOURCE WHERE BOOK_ID=?", it.id)?.str("INPUT_JSON")?.let(mapper::readTree) }
      val authors =
        gallery?.tags?.filter { it.type == "artist" }?.map { it.raw }
          ?: metadata?.path("artist")?.takeIf { it.isArray }?.map { it.asText() }
          ?: source
            ?.path("tags")
            ?.filter { it.path("type").asText() == "artist" }
            ?.map { it.path("value").asText() }
            .orEmpty()
      val title = listOfNotNull(gallery?.subtitle, metadata?.path("subtitle")?.asText(), source?.path("summary")?.asText(), source?.path("originalTitle")?.asText(), metadata?.path("title")?.asText(), book?.name).first { it.isNotBlank() }
      val galleryId =
        gallery?.id ?: listOfNotNull(metadata?.path("URL")?.asText(), metadata?.path("url")?.asText(), source?.path("sourceUrl")?.asText())
          .firstNotNullOfOrNull { url ->
            Regex("""https?://nhentai\.net/g/(\d+)/?""", RegexOption.IGNORE_CASE)
              .matchEntire(url)
              ?.groupValues
              ?.get(1)
              ?.toLongOrNull()
          }
      val files =
        known ?: entries.filter { it.name.substringAfterLast('.').lowercase() in extensions }.sortedBy { it.name }.map {
          BookPage(it.name, if (it.name.substringAfterLast('.').lowercase() in listOf("jpg", "jpeg")) "image/jpeg" else "image/other")
        }
      check(files.size in 1..10000 && (gallery == null || files.size == gallery.pages)) { "归档页数不符" }
      var width = 0L
      val pages =
        if (cached.size == files.size && cached.map { it.pageNumber } == (1..files.size).toList())
          cached
        else
          files.mapIndexed { index, page ->
            check(!Thread.currentThread().isInterrupted)
            val entry = checkNotNull(zip.getEntry(page.fileName)) { "缺少页面" }
            check(entry.size in 1..134217728)
            val bytes = zip.getInputStream(entry).use { it.readNBytes(entry.size.toInt() + 1) }
            check(bytes.size.toLong() == entry.size)
            hashPage(book?.id.orEmpty(), hash, index + 1, page, bytes) { width += it }
          }
      Fingerprint(title, authors.map { it.lowercase().trim() }.filter { it.isNotBlank() && it != "unknown" }.distinct(), galleryId, hash, pages, ((width + pages.size / 2) / pages.size).toInt())
    }

  private val extensions = setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp", "jxl")
}
