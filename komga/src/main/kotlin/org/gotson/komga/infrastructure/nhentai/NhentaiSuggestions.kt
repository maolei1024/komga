package org.gotson.komga.infrastructure.nhentai

import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentDictionaryService
import org.gotson.komga.infrastructure.metadata.enrichment.MetadataEnrichmentTagIndex
import org.springframework.stereotype.Service
import java.text.Normalizer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

data class IntakeSuggestion(
  val type: String,
  val raw: String,
  val label: String,
  val bookCount: Int,
  val custom: Boolean,
)

// Only local data participates in completion. Keep all raw keys for a shared translation.
@Service
class NhentaiSuggestions(
  private val dictionary: MetadataEnrichmentDictionaryService,
  private val tags: MetadataEnrichmentTagIndex,
) {
  private class Entry(
    val item: IntakeSuggestion,
    val frequency: Int,
  ) {
    private val raw = normalize(item.raw)
    private val label = normalize(item.label)

    fun rank(q: String): Int =
      when {
        q.isEmpty() || label == q || raw == q -> 0
        label.startsWith(q) || raw.startsWith(q) -> 1
        label.contains(q) || raw.contains(q) -> 2
        else -> -1
      }
  }

  private class Catalog(
    val version: String,
    val usage: Map<String, MetadataEnrichmentTagIndex.IndexedTag>,
    val entries: List<Entry>,
  )

  @Volatile
  private var catalog: Catalog? = null
  private val warming = AtomicBoolean()

  // The intake page requests its overview before the first keystroke. Avoid
  // delaying the overview itself, and leave the normal lookup path retryable.
  fun warmUp() {
    if (catalog != null || !warming.compareAndSet(false, true)) return
    CompletableFuture.runAsync {
      try {
        entries()
      } finally {
        warming.set(false)
      }
    }
  }

  // The tag index publishes a new immutable map after a library change. Dictionary
  // overrides have their own fingerprint and must also refresh previously seen tags.
  @Synchronized
  private fun entries(): List<Entry> {
    val version = dictionary.fingerprint()
    val usage = tags.index()
    catalog?.takeIf { it.version == version && it.usage === usage }?.let { return it.entries }
    val merged = mutableMapOf<String, Entry>()

    fun add(
      type: String,
      raw: String,
      label: String,
      custom: Boolean,
      frequency: Int,
    ) {
      val source = type.trim().lowercase().ifEmpty { "tag" }
      val field = if (source == "genre") "category" else source
      val name = raw.trim()
      if (field !in types || name.isEmpty() || name.any { it == '"' || it == '\\' || it.isISOControl() }) return
      val key = "$source:${name.lowercase()}"
      val count = usage[key]?.bookIds?.size ?: 0
      merged[key] = Entry(IntakeSuggestion(field, name, label.trim(), count, custom), frequency)
    }
    usage.values.forEach { add(it.type, it.value, it.value, false, 0) }
    val (base, overrides) = dictionary.entries()
    base.forEach { add(it.t, it.k, it.v, false, it.n?.asInt() ?: 0) }
    overrides.forEach { add(it.t, it.k, it.v, true, 0) }
    NhentaiClient.languages.forEach { (raw, label) -> add("language", raw, label, false, 0) }
    val sorted =
      merged.values.sortedWith(
        compareByDescending<Entry> { it.item.bookCount }
          .thenByDescending { it.frequency }
          .thenBy { it.item.raw },
      )
    catalog = Catalog(version, usage, sorted)
    return sorted
  }

  fun search(
    query: String,
    type: String,
  ): List<IntakeSuggestion> {
    val field = type.trim().lowercase()
    if (query.length > 500 || field.isNotEmpty() && field !in types) throw IntakeException("请检查补全条件")
    val q = normalize(query)
    if (q.isEmpty() && field.isEmpty()) return emptyList()
    // Already sorted by local usage. Bound memory even for a one-letter prefix.
    val buckets = Array(6) { mutableListOf<IntakeSuggestion>() }
    for (entry in entries()) {
      val item = entry.item
      if (field.isNotEmpty() && field != item.type) continue
      val rank = entry.rank(q)
      if (rank == -1) continue
      val bucket = buckets[rank + if (item.custom) 0 else 3]
      if (bucket.size < LIMIT) bucket.add(item)
    }
    // Reserve room for exact matches even when many overrides contain a
    // common word. Clients must be able to detect ambiguous translations.
    val partialSlots = (LIMIT - buckets[0].size - buckets[3].size).coerceAtLeast(0)
    val customPartials = (buckets[1] + buckets[2]).take(partialSlots)
    return (buckets[0] + customPartials + buckets[3] + buckets[4] + buckets[5]).take(LIMIT)
  }

  companion object {
    internal val types = setOf("tag", "artist", "character", "group", "parody", "language", "category")
    private const val LIMIT = 20

    private fun normalize(text: String) = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC).lowercase()
  }
}
