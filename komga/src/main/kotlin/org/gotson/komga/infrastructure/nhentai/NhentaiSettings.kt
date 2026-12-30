package org.gotson.komga.infrastructure.nhentai

import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.infrastructure.jooq.main.ServerSettingsDao
import org.springframework.stereotype.Service
import java.nio.file.Files

class IntakeException(
  override val message: String,
  val status: Int = 400,
  val retryAt: Long = 0,
) : RuntimeException(message)

data class IntakeSettings(
  val libraryId: String,
  val apiKeyConfigured: Boolean,
  val intervalSeconds: Int,
  val credentialsInvalid: Boolean,
  val nextDownloadAt: Long,
  val limitedUntil: Long,
)

@Service
class NhentaiSettings(
  private val dao: ServerSettingsDao,
  private val libraries: LibraryRepository,
) {
  private fun get(key: String) = dao.getSettingByKey("NHENTAI_$key", String::class.java).orEmpty()

  fun read() =
    IntakeSettings(
      get("LIBRARY"),
      key().isNotBlank(),
      get("INTERVAL").toIntOrNull() ?: 35,
      get("INVALID") == "true",
      get("NEXT").toLongOrNull() ?: 0,
      get("LIMIT").toLongOrNull() ?: 0,
    )

  fun key(): String = get("API_KEY")

  @Synchronized
  fun update(
    libraryId: String,
    apiKey: String?,
    intervalSeconds: Int,
    clearKey: Boolean,
  ): IntakeSettings {
    if (intervalSeconds !in 30..3600) throw IntakeException("签发间隔需在 30 至 3600 秒之间")
    val storage = if (libraryId.isNotBlank() && !clearKey) mount(library(libraryId)) else null
    if (clearKey) {
      dao.deleteSetting("NHENTAI_API_KEY")
      dao.deleteSetting("NHENTAI_INVALID")
    } else if (!apiKey.isNullOrBlank()) {
      if (!apiKey.trim().matches(Regex("[!-~]{1,512}"))) throw IntakeException("API Key 格式无效")
      dao.saveSetting("NHENTAI_API_KEY", apiKey.trim())
      dao.deleteSetting("NHENTAI_INVALID")
    }
    dao.saveSetting("NHENTAI_INTERVAL", intervalSeconds)
    if (storage != null) dao.saveSetting("NHENTAI_STORAGE", storage)
    dao.saveSetting("NHENTAI_LIBRARY", libraryId)
    return read()
  }

  fun library(id: String): Library =
    libraries.findByIdOrNull(id)?.takeIf { it.scanCbx && it.unavailableDate == null }
      ?: throw IntakeException("请选择可用且支持 CBZ 的书库")

  fun configuredMount(library: Library): String {
    val storage = mount(library)
    if (storage != get("STORAGE")) throw IntakeException("目标书库挂载已改变，请检查补书设置")
    return storage
  }

  fun mount(library: Library): String {
    val root = library.path
    if (!Files.isDirectory(root) || !Files.isWritable(root)) throw IntakeException("书库未挂载或不可写")
    val store = Files.getFileStore(root)
    return "${root.toRealPath()}|${store.type()}|${store.name()}"
  }

  @Synchronized
  fun credentials(
    key: String,
    valid: Boolean,
  ) {
    if (key == key()) dao.saveSetting("NHENTAI_INVALID", !valid)
  }

  fun limited(now: Long): Boolean = (get("LIMIT").toLongOrNull() ?: 0) > now

  @Synchronized
  fun rateLimited(until: Long) {
    if (!limited(until)) dao.saveSetting("NHENTAI_LIMIT", until.toString())
    postpone(until)
  }

  private fun postpone(until: Long) {
    if (until > read().nextDownloadAt) dao.saveSetting("NHENTAI_NEXT", until.toString())
  }

  @Synchronized
  fun reserve() {
    val settings = read()
    val now = System.currentTimeMillis()
    if (!settings.apiKeyConfigured || settings.credentialsInvalid) throw IntakeException("请配置有效的 API Key", 401)
    if (now < settings.nextDownloadAt) throw IntakeException("等待下载额度", 429, settings.nextDownloadAt)
    postpone(now + settings.intervalSeconds * 1000L)
  }
}
