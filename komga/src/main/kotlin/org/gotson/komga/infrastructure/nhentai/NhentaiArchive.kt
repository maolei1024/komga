package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.databind.ObjectMapper
import org.gotson.komga.domain.model.Library
import org.gotson.komga.infrastructure.hash.Hasher
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.stream.XMLOutputFactory

@Component
class NhentaiArchive(
  private val mapper: ObjectMapper,
  private val hasher: Hasher,
) {
  data class Destination(
    val path: Path,
    val previousId: Long?,
  )

  // The download can contain meta.json and ComicInfo.xml. Only carry validated
  // image pages over to Komga, and build both metadata formats from v2 detail.
  fun prepare(
    source: Path,
    output: Path,
    gallery: Gallery,
  ) {
    if (gallery.pages !in 1..10000 || gallery.subtitle.isBlank()) throw IntakeException("缺少标题或页数")
    ZipFile(source.toFile()).use { input ->
      if (input.size() > gallery.pages + 32) throw IntakeException("压缩包内文件过多")
      val entries = input.entries().asSequence().toList()
      if (entries.any { !safe(it.name) } || entries.distinctBy { it.name.lowercase() }.size != entries.size) {
        throw IntakeException("压缩包内路径异常")
      }
      val pages =
        entries
          .filter { !it.isDirectory && it.name.substringAfterLast('.').lowercase() in extensions }
          .sortedWith(compareBy({ number.find(it.name.substringAfterLast('/'))?.value?.toIntOrNull() ?: Int.MAX_VALUE }, { it.name }))
      if (pages.size != gallery.pages || pages.any { it.size !in 1..MAX_PAGE } ||
        pages.sumOf { it.size } > minOf(NhentaiClient.MAX_ARCHIVE, Files.getFileStore(output).usableSpace - NhentaiClient.RESERVE)
      )
        throw IntakeException("页数不符、图片过大或空间不足")
      ZipOutputStream(Files.newOutputStream(output).buffered()).use { zip ->
        zip.setLevel(0)
        val buffer = ByteArray(65536)
        pages.forEachIndexed { index, entry ->
          val extension = entry.name.substringAfterLast('.').lowercase()
          zip.putNextEntry(ZipEntry((index + 1).toString().padStart(5, '0') + "." + extension))
          val crc = CRC32()
          var length = 0L
          input.getInputStream(entry).buffered().use { stream ->
            stream.mark(32)
            if (!image(stream.readNBytes(16))) throw IntakeException("图片格式无效")
            stream.reset()
            while (true) {
              val count = stream.read(buffer)
              if (count < 0) break
              length += count
              if (length > entry.size) throw IntakeException("页面大小异常")
              crc.update(buffer, 0, count)
              zip.write(buffer, 0, count)
            }
          }
          if (length != entry.size || crc.value != entry.crc) throw IntakeException("页面校验失败")
          zip.closeEntry()
        }
        metadata(gallery, zip)
      }
    }
  }

  private fun safe(name: String): Boolean =
    name.isNotEmpty() && !name.startsWith("/") && '\\' !in name && ':' !in name &&
      name.split('/').none { it == ".." || it == "." } && name.none { it.isISOControl() }

  private fun image(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    val magic = bytes.toString(Charsets.ISO_8859_1)
    return magic.startsWith("\u00ff\u00d8\u00ff") || magic.startsWith("\u0089PNG\r\n\u001a\n") ||
      magic.startsWith("GIF87a") || magic.startsWith("GIF89a") ||
      (magic.startsWith("RIFF") && magic.startsWith("WEBP", 8)) || magic.startsWith("ftypavif", 4)
  }

  private fun metadata(
    g: Gallery,
    zip: ZipOutputStream,
  ) {
    val source = "https://nhentai.net/g/${g.id}/"
    val types = listOf("tag", "artist", "character", "group", "category", "language", "parody")
    val tags = types.associateWith { type -> g.tags.filter { it.type == type }.map { it.raw } }
    val date = g.uploadedAt.takeIf { it > 0 }?.let { Instant.ofEpochSecond(it).atOffset(ZoneOffset.UTC) }
    val metadata =
      tags +
        mapOf(
          "title" to g.title,
          "subtitle" to g.subtitle,
          "favorite_counts" to g.favorites,
          "upload_date" to date?.toString().orEmpty(),
          "scanlator" to g.scanlator,
          "URL" to source,
          "Pages" to g.pages,
        )
    zip.putNextEntry(ZipEntry("metadata.json"))
    zip.write(mapper.writeValueAsBytes(metadata))
    zip.closeEntry()

    val xml = ByteArrayOutputStream()
    val writer = XMLOutputFactory.newFactory().createXMLStreamWriter(xml, "UTF-8")

    fun field(
      name: String,
      value: Any?,
    ) {
      if (value == null || value.toString().isBlank()) return
      writer.writeStartElement(name)
      writer.writeCharacters(value.toString().filterNot(Char::isISOControl))
      writer.writeEndElement()
    }
    writer.writeStartDocument("UTF-8", "1.0")
    writer.writeStartElement("ComicInfo")
    field("Manga", "Yes")
    field("Title", g.title)
    field("Summary", g.subtitle)
    field("PageCount", g.pages)
    field("URL", source)
    field("Web", source)
    field("NhentaiId", g.id)
    field("Favorites", g.favorites)
    field("Year", date?.year)
    field("Month", date?.monthValue)
    field("Day", date?.dayOfMonth)
    // One directory per gallery. The source's parody tag (often "original") stays in metadata.json.
    field("Series", g.title.ifBlank { g.subtitle })
    field("Writer", tags.getValue("artist").joinToString(" & "))
    field("Groups", tags.getValue("group").joinToString())
    field("Characters", tags.getValue("character").joinToString())
    field("Tags", tags.getValue("tag").joinToString())
    field("Genre", tags.getValue("category").joinToString())
    val languages = mapOf("chinese" to "zh", "japanese" to "ja", "english" to "en", "korean" to "ko")
    field("LanguageISO", tags.getValue("language").firstNotNullOfOrNull { languages[it.lowercase()] })
    writer.writeEndElement()
    writer.writeEndDocument()
    writer.close()
    zip.putNextEntry(ZipEntry("ComicInfo.xml"))
    zip.write(xml.toByteArray())
    zip.closeEntry()
  }

  internal fun filename(gallery: Gallery): String {
    val cleaned =
      gallery.subtitle
        .replace(Regex("""[\\'/:,;*?"<>|\p{Cc}\s]+"""), " ")
        .replace("[]", "")
        .trim()
        .trim('.')
        .trim()
    var end = 0
    var bytes = 0
    while (end < cleaned.length) {
      val next = cleaned.offsetByCodePoints(end, 1)
      bytes += cleaned.substring(end, next).toByteArray().size
      if (bytes > 200) break
      end = next
    }
    return cleaned.take(end).trimEnd('.', ' ').ifBlank { "nhentai-${gallery.id}" }
  }

  private fun identity(path: Path): Pair<String, Long?>? =
    try {
      ZipFile(path.toFile()).use { zip ->
        val entry = zip.getEntry("metadata.json") ?: return null
        if (entry.size !in 1..1048576) return null
        val data = zip.getInputStream(entry).use { it.readNBytes(1048577) }
        if (data.size.toLong() != entry.size) return null
        val json = mapper.readTree(data)
        val url = json.path("URL").asText(json.path("url").asText(""))
        json.path("subtitle").asText("") to NhentaiClient.directId(url)
      }
    } catch (_: IOException) {
      null
    } catch (_: IntakeException) {
      null
    }

  fun target(
    library: Library,
    name: String,
  ): Path {
    if (!safe(name) || '/' in name || name.startsWith(".") || name.isBlank()) throw IntakeException("文件名无效")
    val dir = library.path.resolve(name)
    val file = dir.resolve("$name.cbz")
    if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(file) || (Files.exists(dir) && !Files.isDirectory(dir)) ||
      library.scanDirectoryExclusions.any { dir.toString().contains(it, true) }
    )
      throw IntakeException("目标目录不可用或已被书库排除")
    return file
  }

  fun destination(
    library: Library,
    gallery: Gallery,
  ): Destination {
    val name = filename(gallery)
    for (candidate in listOf(name, "$name [${gallery.id}]")) {
      val file = target(library, candidate)
      if (Files.notExists(file, NOFOLLOW_LINKS)) return Destination(file, null)
      if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw IntakeException("无法确认现有文件")
      val old = identity(file)
      if (old?.first == gallery.subtitle) return Destination(file, old.second)
    }
    throw IntakeException("同名路径冲突，保留原文件")
  }

  fun matches(
    file: Path,
    work: IntakeWork,
  ): Boolean = Files.isRegularFile(file, NOFOLLOW_LINKS) && identity(file)?.second == work.id && hasher.computeHash(file) == work.checksum

  fun temporary(
    file: Path,
    work: IntakeWork,
  ) = file.resolveSibling(".komga-${work.batch}-${work.id}.part")

  fun publish(
    file: Path,
    work: IntakeWork,
  ) {
    val temp = temporary(file, work)
    if (!matches(temp, work)) throw IntakeException("书库临时文件校验失败")
    Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
  }

  companion object {
    private const val MAX_PAGE = 128L * 1024 * 1024
    private val extensions = setOf("jpg", "jpeg", "png", "gif", "webp", "avif")
    private val number = Regex("""\d+(?=\.[^.]+$)""")
  }
}
