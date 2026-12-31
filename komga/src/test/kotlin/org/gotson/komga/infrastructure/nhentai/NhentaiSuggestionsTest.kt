package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.metadata.enrichment.EhtagsDictionaryEntry
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentDictionaryService
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentTagIndex
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class NhentaiSuggestionsTest {
  @Test
  fun `reverse index preserves homonyms and refreshes on overrides and library changes`(
    @TempDir root: Path,
  ) {
    val props = KomgaProperties().apply { configDir = root.toString() }
    val dict = MetadataEnrichmentDictionaryService(props, jacksonObjectMapper())
    Files.createDirectories(dict.basePath.parent)
    Files.writeString(
      dict.basePath,
      """[
        {"t":"tag","k":"manga","v":"漫画","n":10},{"t":"tag","k":"comic","v":"漫画","n":12},
        {"t":"tag","k":"comic book","v":"漫画书"},{"t":"tag","k":"read","v":"看漫画"},
        {"t":"artist","k":"writer","v":"漫画家"},{"t":"genre","k":"manga","v":"漫画"}
      ]""",
    )
    dict.initialize()
    val tags = mockk<MetadataEnrichmentTagIndex>()
    var usage = emptyMap<String, MetadataEnrichmentTagIndex.IndexedTag>()
    every { tags.index() } answers { usage }
    val suggestions = NhentaiSuggestions(dict, tags)

    fun raws() = suggestions.search("漫画", "tag").map { it.raw }
    assertThat(raws()).containsExactly("comic", "manga", "comic book", "read")
    assertThat(suggestions.search("ＣＯＭＩＣ", "tag").map { it.raw }).containsExactly("comic", "comic book")
    assertThat(suggestions.search("漫画", "category").single().raw).isEqualTo("manga")
    assertThat(suggestions.search("漫画", "artist").single().raw).isEqualTo("writer")
    assertThat(suggestions.search("中文", "").single().raw).isEqualTo("chinese")
    usage =
      mapOf(
        "tag:manga" to MetadataEnrichmentTagIndex.IndexedTag("tag", "manga", setOf("a", "b")),
        "tag:local" to MetadataEnrichmentTagIndex.IndexedTag("tag", "Local", setOf("b")),
      )
    assertThat(raws()).containsExactly("manga", "comic", "comic book", "read")
    assertThat(suggestions.search("local", "tag").single().bookCount).isEqualTo(1)
    dict.putOverride(EhtagsDictionaryEntry(k = "read", v = "读漫画"))
    assertThat(raws().first()).isEqualTo("read")
    assertThat(suggestions.search("看漫画", "tag")).isEmpty()
    assertThat(suggestions.search("读漫画", "tag").single().custom).isTrue()
    dict.deleteOverride("tag", "read")
    assertThat(raws().last()).isEqualTo("read")
    Files.writeString(dict.overridesPath, (1..25).joinToString(",", "[", "]") { """{"k":"custom$it","v":"漫画$it","t":"tag"}""" })
    dict.reload()
    assertThat(raws()).hasSize(20).contains("manga", "comic")
    Files.writeString(dict.overridesPath, "[]")
    dict.replaceBase("""[{"k":"glasses","v":"眼镜","t":"tag"}]""".toByteArray())
    assertThat(suggestions.search("眼", "").single().raw).isEqualTo("glasses")
    assertThat(raws()).isEmpty()
  }
}
