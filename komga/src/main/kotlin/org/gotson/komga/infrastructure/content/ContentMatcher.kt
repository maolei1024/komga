package org.gotson.komga.infrastructure.content

import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.service.PageAlignmentResult
import org.gotson.komga.domain.service.PageSequenceAligner
import org.gotson.komga.infrastructure.dedup.CoverPerceptualHasher
import org.jooq.DSLContext
import org.jooq.Record
import org.springframework.stereotype.Service
import java.text.Normalizer

internal fun Record.str(key: String) = get(key, String::class.java).orEmpty()

internal fun Record.num(key: String) = get(key, Int::class.java) ?: 0

internal fun Record.longValue(key: String) = get(key, Long::class.java) ?: 0L

internal fun placeholders(items: Collection<*>) = items.joinToString { "?" }

internal fun titleKey(value: String) =
  Normalizer
    .normalize(value, Normalizer.Form.NFKC)
    .lowercase()
    .replace(Regex("""\[[^\]]*(?:汉化|漢化|翻譯|翻译|翻訳|中文|中國語|中国語|chinese|scanlat|無修正|无修正)[^\]]*]"""), "")
    .replace(Regex("""[\s\p{Punct}·、。]+"""), "")

data class ContentComparison(
  val alignment: PageAlignmentResult,
  val leftPages: List<Int>,
  val rightPages: List<Int>,
  val informative: Boolean,
) {
  val matched get() = alignment.matches.size
  val duplicate get() = informative && matched * 2 > leftPages.size
  val equivalent get() = duplicate && matched == leftPages.size && matched == rightPages.size && alignment.matches.all { it.exact }

  fun evidence() =
    mapOf(
      "matched" to matched,
      "left" to leftPages.size,
      "right" to rightPages.size,
      "leftOnly" to (leftPages - alignment.matches.map { leftPages[it.leftPage - 1] }.toSet()),
      "rightOnly" to (rightPages - alignment.matches.map { rightPages[it.rightPage - 1] }.toSet()),
      "exact" to alignment.matches.count { it.exact },
      "informative" to informative,
    )
}

@Service
class ContentMatcher(
  private val db: DSLContext,
  private val aligner: PageSequenceAligner,
  private val hasher: CoverPerceptualHasher,
) {
  fun ads(): Set<String> = db.fetch("SELECT HASH FROM PAGE_HASH WHERE ACTION='DELETE_AUTO'").mapTo(hashSetOf()) { it.str("HASH") }

  // Common publisher pages can still be counted in the denominator, but
  // cannot be the only evidence for suppressing a new edition.
  fun frequent(pages: List<DedupPageFeature>): Set<String> =
    pages
      .mapNotNull { it.exactHash }
      .distinct()
      .chunked(400)
      .flatMap { hashes ->
        db
          .fetch(
            "SELECT EXACT_HASH FROM CONTENT_PAGE_FEATURE WHERE EXACT_HASH IN (" + placeholders(hashes) +
              ") GROUP BY EXACT_HASH HAVING count(DISTINCT EDITION_ID)>=8",
            *hashes.toTypedArray(),
          ).map { it.str("EXACT_HASH") }
      }.toSet()

  fun compare(
    left: List<DedupPageFeature>,
    right: List<DedupPageFeature>,
    ads: Set<String> = ads(),
    common: Set<String> = emptySet(),
  ): ContentComparison {
    val a = left.filterNot { it.exactHash in ads }
    val b = right.filterNot { it.exactHash in ads }
    val aligned = aligner.align(a.firstOrNull()?.bookId.orEmpty(), a, b.firstOrNull()?.bookId.orEmpty(), b, 24)
    val useful =
      aligned.matches.any {
        val first = a[it.leftPage - 1]
        val second = b[it.rightPage - 1]
        first.exactHash !in common && second.exactHash !in common && informative(first) && informative(second)
      }
    return ContentComparison(aligned, a.map { it.pageNumber }, b.map { it.pageNumber }, useful)
  }

  private fun informative(page: DedupPageFeature): Boolean = page.perceptualHash?.let(::informative) == true

  private fun informative(hash: ByteArray) = hash.sumOf { Integer.bitCount(it.toInt() and 255) } in 24..232

  fun coverMatches(
    a: ByteArray,
    b: ByteArray,
    distance: Int = 15,
  ) = a.size == 32 && b.size == 32 && informative(a) && informative(b) && hasher.distance(a, b) <= distance

  // Compact in-memory inverted index. Ignore hot buckets (blank pages,
  // boilerplate). The database remains authoritative after a restart.
  private val bands = arrayOfNulls<IntArray>(16 * 65536)
  private val editions = mutableMapOf<String, Int>()
  private val ids = mutableListOf<String>()
  private var loaded = false

  private inline fun eachBand(
    hash: ByteArray,
    f: (Int) -> Unit,
  ) {
    for (i in 0 until 16) f((i shl 16) or ((hash[2 * i].toInt() and 255) shl 8) or (hash[2 * i + 1].toInt() and 255))
  }

  private fun put(
    id: String,
    hash: ByteArray,
  ) {
    val key =
      editions.getOrPut(id) {
        ids.add(id)
        ids.lastIndex
      }
    eachBand(hash) { band ->
      val bucket = bands[band]
      if (bucket == null)
        bands[band] = intArrayOf(key)
      else if (bucket.size <= 64 && key !in bucket)
        bands[band] = bucket + key
    }
  }

  @Synchronized
  fun indexed(
    id: String,
    pages: List<DedupPageFeature>,
  ) {
    if (loaded && id !in editions) pages.forEach { it.perceptualHash?.let { hash -> put(id, hash) } }
  }

  @Synchronized
  fun candidates(
    pages: List<DedupPageFeature>,
    archiveHash: String,
    title: String,
  ): Set<String> {
    if (!loaded) {
      db.fetchLazy("SELECT EDITION_ID,PERCEPTUAL_HASH FROM CONTENT_PAGE_FEATURE").use { rows ->
        rows.forEach { put(it.str("EDITION_ID"), it["PERCEPTUAL_HASH"] as ByteArray) }
      }
      loaded = true
    }
    val scores = IntArray(ids.size)
    val counts = IntArray(ids.size)
    val touched = IntArray(16 * 64)
    val ads = ads()
    val eligible = pages.filter { it.exactHash !in ads && informative(it) }
    for (page in eligible) {
      var n = 0
      eachBand(page.perceptualHash!!) { band ->
        val bucket = bands[band]
        if (bucket != null && bucket.size <= 64)
          for (key in bucket) {
            if (counts[key]++ == 0) touched[n++] = key
          }
      }
      for (j in 0 until n) {
        val key = touched[j]
        if (counts[key] >= 2) scores[key] += counts[key]
        counts[key] = 0
      }
    }
    val out =
      scores.indices
        .filter { scores[it] >= 2 }
        .sortedByDescending { scores[it] }
        .take(24)
        .mapTo(linkedSetOf()) { ids[it] }
    eligible.mapNotNull { it.exactHash }.distinct().chunked(400).forEach { hashes ->
      db
        .fetch("SELECT EDITION_ID FROM CONTENT_PAGE_FEATURE WHERE EXACT_HASH IN (" + placeholders(hashes) + ") GROUP BY EDITION_ID ORDER BY count(*) DESC LIMIT 32", *hashes.toTypedArray())
        .forEach { out.add(it.str("EDITION_ID")) }
    }
    db.fetch("SELECT ID FROM CONTENT_EDITION WHERE ARCHIVE_HASH=? OR (TITLE_KEY<>'' AND TITLE_KEY=?)", archiveHash, titleKey(title)).forEach { out.add(it.str("ID")) }
    return out
  }
}
