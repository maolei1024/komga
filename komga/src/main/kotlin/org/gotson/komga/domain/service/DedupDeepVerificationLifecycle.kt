package org.gotson.komga.domain.service

import com.fasterxml.jackson.databind.ObjectMapper
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.DedupFeatureState
import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.model.DedupRelation
import org.gotson.komga.domain.model.DedupRelationType
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.DedupRepository
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.infrastructure.content.ContentArchive
import org.gotson.komga.infrastructure.content.ContentFingerprint
import org.gotson.komga.infrastructure.content.ContentMatcher
import org.springframework.stereotype.Service
import java.time.LocalDateTime

@Service
class DedupDeepVerificationLifecycle(
  private val dedupRepository: DedupRepository,
  private val bookRepository: BookRepository,
  private val mediaRepository: MediaRepository,
  private val bookLifecycle: BookLifecycle,
  private val fingerprints: ContentFingerprint,
  private val content: ContentArchive,
  private val matcher: ContentMatcher,
  private val coverLifecycle: DedupCoverLifecycle,
  private val physicalDeletionLifecycle: DedupPhysicalBookDeletionLifecycle,
  private val aligner: PageSequenceAligner,
  private val objectMapper: ObjectMapper,
) {
  companion object {
    const val PAGE_FEATURE_SCHEMA_VERSION = 1
    const val CLASSIFIER_RULE_VERSION = 3
  }

  fun contentCandidates(book: Book) = content.reviewPairs(book)

  fun verifyRelation(
    firstBookId: String,
    secondBookId: String,
  ) {
    val memberIds = listOf(firstBookId, secondBookId).sorted()
    require(memberIds[0] != memberIds[1]) { "Deep verification requires two different Books" }
    memberIds.forEach(::ensureArchiveIdentity)
    val lowIdentity = requireNotNull(coverLifecycle.currentSourceIdentity(memberIds[0]))
    val highIdentity = requireNotNull(coverLifecycle.currentSourceIdentity(memberIds[1]))
    require(lowIdentity.libraryId == highIdentity.libraryId) { "Deep verification Books must be in one Library" }
    val currentRelation = dedupRepository.findRelation(memberIds[0], memberIds[1])
    if (currentRelation?.type == DedupRelationType.EXACT_FILE && lowIdentity.archiveHash != null && lowIdentity.archiveHash == highIdentity.archiveHash) {
      dedupRepository.saveRelation(
        currentRelation.copy(
          lowContentGeneration = lowIdentity.contentGeneration,
          highContentGeneration = highIdentity.contentGeneration,
          evidenceJson =
            objectMapper.writeValueAsString(
              mapOf(
                "archiveHash" to lowIdentity.archiveHash,
                "fileSize" to bookRepository.findByIdOrNull(memberIds[0])?.fileSize,
                "identity" to "PERSISTED_ARCHIVE_HASH_AND_SIZE",
              ),
            ),
          lastModifiedDate = LocalDateTime.now(),
        ),
      )
      return
    }
    val settings = requireNotNull(dedupRepository.findLibrarySettings(lowIdentity.libraryId))
    val deadline = LocalDateTime.now().plusSeconds(settings.maxDurationSeconds.toLong())
    val left = loadPageFeatures(memberIds[0], deadline)
    val right = loadPageFeatures(memberIds[1], deadline)
    // Keep the stricter raw alignment for physical deletion suggestions.
    val coverage = matcher.compare(left, right, common = matcher.frequent(left))
    val alignment = aligner.align(memberIds[0], left, memberIds[1], right)
    val lowGeneration = requireNotNull(coverLifecycle.currentContentGeneration(memberIds[0]))
    val highGeneration = requireNotNull(coverLifecycle.currentContentGeneration(memberIds[1]))
    val now = LocalDateTime.now()
    val relation =
      DedupRelation(
        id = currentRelation?.id ?: "verified-${memberIds[0]}-${memberIds[1]}",
        libraryId = lowIdentity.libraryId,
        bookLowId = memberIds[0],
        bookHighId = memberIds[1],
        lowContentGeneration = lowGeneration,
        highContentGeneration = highGeneration,
        type =
          if (alignment.relationType == DedupRelationType.NO_MATCH && coverage.informative &&
            maxOf(coverage.alignment.coverageLeft, coverage.alignment.coverageRight) >= 0.3
          )
            DedupRelationType.AMBIGUOUS
          else
            alignment.relationType,
        coverDistance = currentRelation?.coverDistance,
        containedBookId = alignment.containedBookId,
        containerBookId = alignment.containerBookId,
        evidenceJson =
          objectMapper.writeValueAsString(
            mapOf(
              "content" to coverage.evidence(),
              "leftPageCount" to left.size,
              "rightPageCount" to right.size,
              "coverageLeft" to alignment.coverageLeft,
              "coverageRight" to alignment.coverageRight,
              "leftUnmatchedRanges" to alignment.unmatchedLeft.ranges,
              "rightUnmatchedRanges" to alignment.unmatchedRight.ranges,
              "matchedPages" to alignment.matches.size,
              "exactMatches" to alignment.matches.count { it.exact },
              "perceptualMatches" to alignment.matches.count { !it.exact },
              "longestMatchedRun" to alignment.longestMatchedRun,
              "matches" to
                alignment.matches.map {
                  mapOf(
                    "leftPage" to it.leftPage,
                    "rightPage" to it.rightPage,
                    "exact" to it.exact,
                    "perceptualDistance" to it.perceptualDistance,
                  )
                },
              "leftArchiveHash" to lowIdentity.archiveHash,
              "rightArchiveHash" to highIdentity.archiveHash,
            ),
          ),
        featureSchemaVersion = PAGE_FEATURE_SCHEMA_VERSION,
        classifierRuleVersion = CLASSIFIER_RULE_VERSION,
        createdDate = currentRelation?.createdDate ?: now,
        lastModifiedDate = now,
      )
    dedupRepository.saveRelation(relation)
  }

  private fun ensureArchiveIdentity(bookId: String) {
    val book = requireNotNull(bookRepository.findByIdOrNull(bookId))
    coverLifecycle.persistArchiveIdentity(bookId, physicalDeletionLifecycle.captureStrongIdentity(book))
  }

  private fun loadPageFeatures(
    bookId: String,
    deadline: LocalDateTime,
  ): List<DedupPageFeature> {
    val book = requireNotNull(bookRepository.findByIdOrNull(bookId))
    val generation = requireNotNull(coverLifecycle.currentContentGeneration(bookId))
    val media = mediaRepository.findById(bookId)
    val existing = dedupRepository.findPageFeatures(bookId, generation, PAGE_FEATURE_SCHEMA_VERSION)
    if (existing.size == media.pageCount && existing.map { it.pageNumber } == (1..media.pageCount).toList()) return existing

    val archived =
      coverLifecycle
        .currentSourceIdentity(bookId)
        ?.archiveHash
        ?.let { content.reusable(bookId, it) }
        .orEmpty()
    val features =
      if (archived.isNotEmpty() && archived.size == media.pageCount)
        archived.map { it.copy(bookId = bookId, sourceContentGeneration = generation) }
      else
        (1..media.pageCount).map { pageNumber ->
          check(LocalDateTime.now().isBefore(deadline)) { "Deep verification exceeded the configured run budget" }
          val content = bookLifecycle.getBookPage(book, pageNumber).bytes
          val page = media.pages[pageNumber - 1]
          fingerprints.hashPage(bookId, generation, pageNumber, page, content)
        }
    check(coverLifecycle.currentContentGeneration(bookId) == generation) { "Book changed during page analysis" }
    dedupRepository.replacePageFeatures(bookId, generation, PAGE_FEATURE_SCHEMA_VERSION, features)
    dedupRepository.findFeature(bookId)?.let { feature ->
      dedupRepository.saveFeature(
        feature.copy(
          sourceContentGeneration = generation,
          pageState = DedupFeatureState.READY,
          pageCount = media.pageCount,
          analyzedDate = LocalDateTime.now(),
          lastModifiedDate = LocalDateTime.now(),
        ),
      )
    }
    return features
  }
}
