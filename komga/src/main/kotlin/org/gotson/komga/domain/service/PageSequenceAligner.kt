package org.gotson.komga.domain.service

import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.model.DedupRelationType
import org.gotson.komga.infrastructure.dedup.CoverPerceptualHasher
import org.springframework.stereotype.Service

data class PageAlignmentResult(
  val relationType: DedupRelationType,
  val matches: List<PageMatch>,
  val coverageLeft: Double,
  val coverageRight: Double,
  val longestMatchedRun: Int,
  val unmatchedLeft: UnmatchedPages,
  val unmatchedRight: UnmatchedPages,
  val containedBookId: String? = null,
  val containerBookId: String? = null,
)

data class PageMatch(
  val leftPage: Int,
  val rightPage: Int,
  val exact: Boolean,
  val perceptualDistance: Int? = null,
)

data class UnmatchedPages(
  val prefixCount: Int,
  val suffixCount: Int,
  val internalCount: Int,
  val ranges: List<String>,
) {
  val total: Int = prefixCount + suffixCount + internalCount
}

@Service
class PageSequenceAligner(
  private val perceptualHasher: CoverPerceptualHasher,
) {
  fun align(
    leftBookId: String,
    left: List<DedupPageFeature>,
    rightBookId: String,
    right: List<DedupPageFeature>,
    perceptualDistance: Int = 8,
  ): PageAlignmentResult {
    if (left.isEmpty() || right.isEmpty()) {
      return PageAlignmentResult(
        relationType = DedupRelationType.NO_MATCH,
        matches = emptyList(),
        coverageLeft = 0.0,
        coverageRight = 0.0,
        longestMatchedRun = 0,
        unmatchedLeft = unmatched(left.size, emptySet()),
        unmatchedRight = unmatched(right.size, emptySet()),
      )
    }

    // Two score rows and one direction byte per cell. An object matrix can
    // exhaust the heap for long anthologies. Prefer more pages, then exact hits.
    val directions = Array(left.size) { ByteArray(right.size) }
    var next = IntArray(right.size + 1)
    var row = IntArray(right.size + 1)
    val weight = minOf(left.size, right.size) + 1
    for (i in left.indices.reversed()) {
      for (j in right.indices.reversed()) {
        val hit = matchKind(left[i], right[j], perceptualDistance)
        val diagonal = if (hit == null) -1 else next[j + 1] + weight + if (hit.exact) 1 else 0
        val best = maxOf(diagonal, next[j], row[j + 1])
        row[j] = best
        directions[i][j] =
          when (best) {
            diagonal -> 1
            next[j] -> 2
            else -> 3
          }
      }
      val tmp = next
      next = row
      row = tmp
    }
    val matches = mutableListOf<PageMatch>()
    var i = 0
    var j = 0
    while (i < left.size && j < right.size) {
      when (directions[i][j].toInt()) {
        1 -> {
          val hit = checkNotNull(matchKind(left[i], right[j], perceptualDistance))
          matches += PageMatch(i + 1, j + 1, hit.exact, hit.perceptualDistance)
          i++
          j++
        }
        2 -> i++
        else -> j++
      }
    }

    val matchedLeft = matches.map { it.leftPage }.toSet()
    val matchedRight = matches.map { it.rightPage }.toSet()
    val coverageLeft = matches.size.toDouble() / left.size
    val coverageRight = matches.size.toDouble() / right.size
    val unmatchedLeft = unmatched(left.size, matchedLeft)
    val unmatchedRight = unmatched(right.size, matchedRight)
    val longestMatchedRun = longestRun(matches)
    val classification =
      classify(
        leftBookId,
        rightBookId,
        left.size,
        right.size,
        matches,
        coverageLeft,
        coverageRight,
        longestMatchedRun,
        unmatchedLeft,
        unmatchedRight,
      )

    return PageAlignmentResult(
      relationType = classification.type,
      matches = matches,
      coverageLeft = coverageLeft,
      coverageRight = coverageRight,
      longestMatchedRun = longestMatchedRun,
      unmatchedLeft = unmatchedLeft,
      unmatchedRight = unmatchedRight,
      containedBookId = classification.containedBookId,
      containerBookId = classification.containerBookId,
    )
  }

  private fun matchKind(
    left: DedupPageFeature,
    right: DedupPageFeature,
    perceptualDistance: Int,
  ): MatchKind? {
    if (!left.exactHash.isNullOrBlank() && left.exactHash == right.exactHash) return MatchKind(exact = true, perceptualDistance = null)
    if (left.perceptualHash?.size != 32 || right.perceptualHash?.size != 32) return null
    val distance = perceptualHasher.distance(left.perceptualHash, right.perceptualHash)
    return distance.takeIf { it <= perceptualDistance }?.let { MatchKind(exact = false, perceptualDistance = it) }
  }

  private fun classify(
    leftBookId: String,
    rightBookId: String,
    leftSize: Int,
    rightSize: Int,
    matches: List<PageMatch>,
    coverageLeft: Double,
    coverageRight: Double,
    longestMatchedRun: Int,
    unmatchedLeft: UnmatchedPages,
    unmatchedRight: UnmatchedPages,
  ): Classification {
    val allExact = matches.all { it.exact }
    val completeOneToOne =
      leftSize == rightSize &&
        matches.size == leftSize &&
        matches.withIndex().all { (index, match) -> match.leftPage == index + 1 && match.rightPage == index + 1 } &&
        longestMatchedRun == leftSize &&
        unmatchedLeft.total == 0 &&
        unmatchedRight.total == 0
    if (completeOneToOne) return Classification(DedupRelationType.SAME_PAGE_SEQUENCE)
    if (matches.size == leftSize && allExact && leftSize < rightSize) {
      return Classification(DedupRelationType.CONTAINED_IN, leftBookId, rightBookId)
    }
    if (matches.size == rightSize && allExact && rightSize < leftSize) {
      return Classification(DedupRelationType.CONTAINED_IN, rightBookId, leftBookId)
    }
    if (coverageLeft >= 0.3 || coverageRight >= 0.3) return Classification(DedupRelationType.AMBIGUOUS)
    return Classification(DedupRelationType.NO_MATCH)
  }

  private fun longestRun(matches: List<PageMatch>): Int {
    var longest = 0
    var current = 0
    var previous: PageMatch? = null
    matches.forEach { match ->
      current = if (previous != null && match.leftPage == previous!!.leftPage + 1 && match.rightPage == previous!!.rightPage + 1) current + 1 else 1
      longest = maxOf(longest, current)
      previous = match
    }
    return longest
  }

  private fun unmatched(
    pageCount: Int,
    matched: Set<Int>,
  ): UnmatchedPages {
    val missing = (1..pageCount).filterNot(matched::contains)
    if (missing.isEmpty()) return UnmatchedPages(0, 0, 0, emptyList())
    val firstMatched = matched.minOrNull() ?: pageCount + 1
    val lastMatched = matched.maxOrNull() ?: 0
    val prefix = missing.count { it < firstMatched }
    val suffix = missing.count { it > lastMatched }
    return UnmatchedPages(prefix, suffix, missing.size - prefix - suffix, toRanges(missing))
  }

  private fun toRanges(pages: List<Int>): List<String> {
    if (pages.isEmpty()) return emptyList()
    val result = mutableListOf<String>()
    var start = pages.first()
    var end = start
    pages.drop(1).forEach { page ->
      if (page == end + 1) {
        end = page
      } else {
        result += if (start == end) "$start" else "$start-$end"
        start = page
        end = page
      }
    }
    result += if (start == end) "$start" else "$start-$end"
    return result
  }

  private data class Classification(
    val type: DedupRelationType,
    val containedBookId: String? = null,
    val containerBookId: String? = null,
  )

  private data class MatchKind(
    val exact: Boolean,
    val perceptualDistance: Int?,
  )
}
