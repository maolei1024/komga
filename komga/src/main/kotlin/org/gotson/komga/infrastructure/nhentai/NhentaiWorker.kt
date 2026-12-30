package org.gotson.komga.infrastructure.nhentai

import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.annotation.PreDestroy
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.service.LibraryContentLifecycle
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.content.ContentArchive
import org.gotson.komga.infrastructure.content.Fingerprint
import org.gotson.komga.infrastructure.hash.Hasher
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipException

private val logger = KotlinLogging.logger {}

@Component
@Profile("!test")
class NhentaiWorker(
  private val settings: NhentaiSettings,
  private val queue: NhentaiQueue,
  private val client: NhentaiClient,
  private val archive: NhentaiArchive,
  private val lifecycle: LibraryContentLifecycle,
  private val hasher: Hasher,
  properties: KomgaProperties,
  private val content: ContentArchive,
) {
  private val staging =
    Path
      .of(properties.database.file)
      .toAbsolutePath()
      .parent
      .resolve("nhentai-staging")
  private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "nhentai-intake").apply { isDaemon = true } }

  @EventListener(ApplicationReadyEvent::class)
  fun start() {
    executor.scheduleWithFixedDelay({
      try {
        tick()
      } catch (e: Exception) {
        logger.warn { "Intake queue unavailable: ${e.javaClass.simpleName}" }
      }
    }, 2, 2, TimeUnit.SECONDS)
  }

  @PreDestroy
  fun stop() {
    executor.shutdownNow()
  }

  internal fun tick() {
    val now = System.currentTimeMillis()
    if (!queue.hasWork()) return
    val config = settings.read()
    val valid = config.apiKeyConfigured && !config.credentialsInvalid && !settings.limited(now)
    val work = queue.next(now, valid, valid && now >= config.nextDownloadAt) ?: return
    try {
      if (work.id == null) {
        queue.append(work, client.candidates(work.query, work.sort, work.page + 1, queue::excluded, work.filters))
      } else {
        val library = settings.library(work.library)
        verifyMount(work, library)
        when {
          work.target != null -> recover(work, library)
          !work.force && queue.known(work.id) -> queue.finish(work, reason = "KNOWN")
          else -> download(work, library)
        }
      }
    } catch (e: IntakeException) {
      queue.failed(work, e)
    } catch (_: ZipException) {
      queue.failed(work, IntakeException("CBZ 文件损坏，未发布"))
    } catch (_: IOException) {
      queue.failed(work, IntakeException("文件读写失败，请检查挂载和可用空间", 503))
    } catch (e: Exception) {
      logger.warn { "Intake batch ${work.batch} failed: ${e.javaClass.simpleName}" }
      queue.failed(work, IntakeException("入库异常，请重试", 503))
    }
  }

  private fun verifyMount(
    work: IntakeWork,
    library: Library,
  ) {
    val current = settings.library(work.library)
    if (current.path != library.path || settings.mount(current) != work.mount) throw IntakeException("书库路径或挂载已改变，暂不写入")
  }

  private fun download(
    work: IntakeWork,
    library: Library,
  ) {
    val id = checkNotNull(work.id)
    val gallery = client.gallery(id)
    if (!queue.active(work)) return
    if (!work.force && queue.known(id)) return queue.finish(work, reason = "KNOWN")
    if (work.filters.rejected(gallery)) return queue.finish(work, reason = "FILTER")
    if (!work.force && content.precheck(gallery) { client.cover(id, false).second }) return queue.finish(work, reason = "METADATA")
    if (Files.getFileStore(library.path).usableSpace <= NhentaiClient.RESERVE) throw IntakeException("书库空间不足")
    Files.createDirectories(staging)
    // Only the single consumer owns these two local files. Reuse the names so
    // an unclean shutdown cannot leave an unbounded collection of partial CBZs.
    val input = staging.resolve("download.part")
    val output = staging.resolve("prepared.part")
    Files.deleteIfExists(input)
    Files.deleteIfExists(output)
    try {
      Files.createFile(input)
      if (!queue.startDownload(work)) return
      client.download(id, input)
      if (!queue.active(work)) return
      Files.createFile(output)
      queue.stage(work, "PACKING")
      archive.prepare(input, output, gallery)
      val checksum = hasher.computeHash(output)
      verifyMount(work, library)
      queue.stage(work, "FINGERPRINT")
      val fp =
        runCatching { content.inspect(output, gallery, checksum) }.getOrElse {
          logger.warn { "Cannot fingerprint staged CBZ, scheduling library verification: " + it.javaClass.simpleName }
          null
        }
      if (!queue.active(work)) return
      queue.stage(work, "DEDUP")
      if (!work.force && fp != null && content.suppress(gallery, fp)) return queue.finish(work, reason = "CONTENT")
      queue.stage(work, "PUBLISHING")
      val destination = archive.destination(library, gallery)
      val file = destination.path
      if (Files.getFileStore(library.path).usableSpace < Files.size(output) + NhentaiClient.RESERVE) throw IntakeException("书库空间不足")
      if (!work.force && queue.known(id)) return queue.finish(work, reason = "KNOWN")
      val name = file.parent.fileName.toString()
      if (!queue.prepared(work, gallery, name, checksum)) return
      val prepared = work.copy(target = name, checksum = checksum, pages = gallery.pages)
      if (Files.notExists(file.parent)) Files.createDirectory(file.parent)
      val temp = archive.temporary(file, work)
      try {
        Files.copy(output, temp)
        register(prepared, library, file, fp) {
          verifyMount(work, library)
          if (archive.destination(library, gallery) != destination) throw IntakeException("目标文件已变化")
          archive.publish(file, prepared)
          queue.published(prepared)
        }
      } finally {
        Files.deleteIfExists(temp)
      }
    } finally {
      Files.deleteIfExists(input)
      Files.deleteIfExists(output)
    }
  }

  private fun recover(
    work: IntakeWork,
    library: Library,
  ) {
    val file = archive.target(library, checkNotNull(work.target))
    if (archive.matches(file, work)) {
      if (!work.published) queue.published(work)
      register(work, library, file) {}
    } else if (work.published) {
      throw IntakeException("已发布的文件缺失或已被替换，未重复下载")
    } else {
      Files.deleteIfExists(archive.temporary(file, work))
      queue.resetTarget(work)
    }
  }

  private fun register(
    work: IntakeWork,
    library: Library,
    file: Path,
    fp: Fingerprint? = null,
    publish: () -> Unit,
  ) {
    synchronized(content) {
      val book = lifecycle.registerPublishedBook(library, file, work.pages, checkNotNull(work.checksum), publish)
      if (fp != null) content.index(book, fp, work.checksum)
      content.keepOnIntake(book.id, checkNotNull(work.id), work.force)
      queue.finish(work, book.id, bytes = book.fileSize)
    }
  }
}
