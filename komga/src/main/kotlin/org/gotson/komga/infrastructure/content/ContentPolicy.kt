package org.gotson.komga.infrastructure.content

import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal data class EditionCopy(
  val id: String,
  val pages: Int,
  val book: String = "",
  val series: String = "",
  val library: String = "",
  val work: String = id,
  val title: String = "",
  val url: String = "",
  val hash: String = "",
  val size: Long = 0,
  val revision: Int = 0,
  val order: Int = Int.MAX_VALUE,
  val width: Int = 0,
  val completed: Boolean = false,
  val disliked: Boolean = false,
  val reading: Boolean = false,
  val liked: Boolean = false,
  val manual: Boolean = false,
  val saved: Boolean = false,
  val pinned: Boolean = false,
  val ready: Boolean = true,
  val mediaReady: Boolean = true,
  val source: Long? = null,
) {
  val history get() = completed || disliked
  val protected get() = reading || liked || saved || manual || pinned
}

internal data class Overlap(
  val pages: Int,
  val targetPages: Int,
  val matched: Int,
  val exact: Int,
  val informative: Boolean,
  val sameFile: Boolean = false,
) {
  fun reverse() = copy(pages = targetPages, targetPages = pages)

  fun covers(history: Boolean): Boolean =
    sameFile || (
      informative && matched in 1..minOf(pages, targetPages) &&
        (matched * 2 > pages || (matched >= 5 && (matched * 10 >= 3 * pages || (history && matched * 5 >= 4 * targetPages))))
    )

  val full get() = informative && matched >= 5 && matched == pages && matched <= targetPages

  companion object {
    fun from(
      c: ContentComparison,
      sameFile: Boolean = false,
    ) = Overlap(c.leftPages.size, c.rightPages.size, c.matched, c.alignment.matches.count { it.exact }, c.informative, sameFile)
  }
}

internal data class ContentChoice(
  val candidate: EditionCopy,
  val target: EditionCopy,
  val evidence: Overlap,
  val reason: String,
) {
  fun deletable(library: String): Boolean =
    evidence.full && reason != "WORK" && !candidate.protected && !candidate.history &&
      candidate.ready && target.ready && candidate.mediaReady && target.mediaReady && candidate.book.isNotEmpty() && target.book.isNotEmpty() &&
      candidate.library == library && target.library == library && candidate.book != target.book &&
      candidate.url != target.url && candidate.hash.isNotEmpty() && target.hash.isNotEmpty()
}

internal data class ContentSelection(
  val filtered: Map<String, ContentChoice>,
  val excludedSeries: Set<String>,
  val visibleBooks: List<EditionCopy>,
  val upgrades: Set<String> = emptySet(),
)

internal object EditionSelector {
  private val priority =
    compareByDescending<EditionCopy> { it.reading }
      .thenByDescending { it.liked }
      .thenByDescending { it.manual }
      .thenByDescending { it.saved }
      .thenByDescending { it.pages }
      .thenByDescending { it.width }
      .thenBy { it.order }
      .thenBy { it.id }

  private val best =
    compareByDescending<ContentChoice> { it.evidence.matched }
      .thenByDescending { it.target.completed }
      .thenByDescending { it.target.pages }
      .thenBy { it.target.order }
      .thenBy { it.target.id }

  // Discarded editions do not participate in later decisions, even when they
  // have another direct match. Historical editions can outlive their files.
  fun select(
    copies: Collection<EditionCopy>,
    links: Map<String, Map<String, Overlap>>,
  ): ContentSelection {
    val visible = mutableListOf<EditionCopy>()
    val excluded = copies.mapTo(hashSetOf()) { it.series }
    val references = copies.filter { it.history }.associateByTo(hashMapOf()) { it.id }
    val works = hashMapOf<String, EditionCopy>()
    val filtered = linkedMapOf<String, ContentChoice>()
    for (book in copies.sortedWith(priority)) {
      if (book.history || !book.ready || book.book.isEmpty()) continue
      // Restoring a hidden copy should not turn its former keeper into a deletion candidate.
      if (book.pinned) {
        visible.add(book)
        continue
      }
      val choice =
        links[book.id]
          .orEmpty()
          .mapNotNull { (id, match) ->
            val other = references[id] ?: return@mapNotNull null
            if (book.protected && !other.history || !match.covers(other.history)) return@mapNotNull null
            val reason =
              when {
                other.history && !match.covers(false) -> "HISTORY_CONTAINS"
                other.completed -> "READ"
                other.disliked -> "DISLIKE"
                match.sameFile -> "IDENTICAL"
                else -> "OVERLAP"
              }
            ContentChoice(book, other, match, reason)
          }.minWithOrNull(best)
      val same = works[book.work]
      when {
        choice != null -> filtered[book.id] = choice
        same != null -> filtered[book.id] = ContentChoice(book, same, Overlap(book.pages, same.pages, 0, 0, false), "WORK")
        else -> {
          visible.add(book)
          works.putIfAbsent(book.work, book)
          references[book.id] = book
        }
      }
    }
    return ContentSelection(filtered, excluded - visible.map { it.series }.toSet() - "", visible)
  }
}

@Service
class ContentPolicy(
  private val db: DSLContext,
) {
  @Transactional(readOnly = true)
  internal fun evaluate(
    user: String?,
    incoming: Fingerprint? = null,
    hits: List<ContentHit> = emptyList(),
    intakeBooks: Set<String> = emptySet(),
    priorUpgrades: Set<String> = emptySet(),
  ): ContentSelection {
    val links = hashMapOf<String, MutableMap<String, Overlap>>()
    val manual = hashSetOf<String>()
    val counts = hashMapOf<String, Int>()

    fun pair(
      a: String,
      b: String,
      match: Overlap,
    ) {
      counts[a] = match.pages
      counts[b] = match.targetPages
      links.getOrPut(a) { hashMapOf() }[b] = match
      links.getOrPut(b) { hashMapOf() }[a] = match.reverse()
    }

    db
      .fetch(
        """SELECT LEFT_ID,RIGHT_ID,LEFT_PAGES,RIGHT_PAGES,MATCHED,DECISION,
      json_extract(EVIDENCE,'$.exact') AS N, json_extract(EVIDENCE,'$.informative') AS USEFUL,
      json_extract(EVIDENCE,'$.sameFile') AS IDENTICAL FROM CONTENT_RELATION""",
      ).forEach {
        val a = it.str("LEFT_ID")
        val b = it.str("RIGHT_ID")
        when (it.str("DECISION")) {
          "AUTO" -> pair(a, b, Overlap(it.num("LEFT_PAGES"), it.num("RIGHT_PAGES"), it.num("MATCHED"), it.num("N"), it.num("USEFUL") == 1, it.num("IDENTICAL") == 1))
          "SAME" -> Unit
          else -> {
            manual.add(a)
            manual.add(b)
          }
        }
      }
    for (hit in hits) pair(STAGED, hit.edition, Overlap.from(hit.comparison, hit.sameFile))
    db
      .fetch(
        """SELECT a.EDITION_ID AS A,b.EDITION_ID AS B FROM DEDUP_PAIR_DECISION d
     JOIN CONTENT_BOOK_LINK a ON a.BOOK_ID=d.BOOK_LOW_ID JOIN CONTENT_BOOK_LINK b ON b.BOOK_ID=d.BOOK_HIGH_ID""",
      ).forEach {
        val a = it.str("A")
        val b = it.str("B")
        links[a]?.remove(b)
        links[b]?.remove(a)
        manual.add(a)
        manual.add(b)
      }

    val history =
      db
        .fetch(
          """SELECT e.ID,e.WORK_ID,e.TITLE,e.PAGE_COUNT,max(u.COMPLETED_AT IS NOT NULL) AS SEEN,max(u.PREFERENCE='DISLIKE') AS DISLIKED
       FROM CONTENT_USER_STATE u JOIN CONTENT_EDITION e ON e.WORK_ID=u.WORK_ID
       WHERE (u.USER_ID=? OR ? IS NULL) AND (u.COMPLETED_AT IS NOT NULL OR u.PREFERENCE='DISLIKE') GROUP BY e.ID""",
          user,
          user,
        ).associate { row ->
          val id = row.str("ID")
          id to EditionCopy(id, counts[id] ?: row.num("PAGE_COUNT"), work = row.str("WORK_ID"), title = row.str("TITLE"), completed = row.num("SEEN") == 1, disliked = row.num("DISLIKED") == 1)
        }.toMutableMap()
    val widths =
      counts.keys
        .chunked(400)
        .flatMap { ids ->
          db.fetch(
            """SELECT l.EDITION_ID,round(avg(min(p.WIDTH,p.HEIGHT))) AS WIDTH
        FROM CONTENT_BOOK_LINK l JOIN MEDIA_PAGE p ON p.BOOK_ID=l.BOOK_ID
        WHERE l.EDITION_ID IN (""" + placeholders(ids) + ") GROUP BY l.EDITION_ID",
            *ids.toTypedArray(),
          )
        }.associate { it.str("EDITION_ID") to it.num("WIDTH") }

    val copies =
      db
        .fetch(
          """SELECT b.ID,b.SERIES_ID,b.LIBRARY_ID,b.URL,CAST(b.FILE_SIZE AS TEXT) AS FILE_SIZE,l.STATE,l.REVISION,e.ID AS EDITION,e.WORK_ID,
        e.TITLE,e.PAGE_COUNT,e.ARCHIVE_HASH,k.EDITION_ID IS NOT NULL AS PINNED,
        (l.STATE='READY' AND e.SCHEMA_VERSION=1 AND m.STATUS='READY' AND m.PAGE_COUNT=e.PAGE_COUNT) AS ANALYZED,
        (SELECT min(GALLERY_ID) FROM CONTENT_SOURCE WHERE EDITION_ID=e.ID) AS GALLERY,
        EXISTS(SELECT 1 FROM READ_PROGRESS p WHERE p.BOOK_ID=b.ID AND p.COMPLETED=0 AND (p.USER_ID=? OR ? IS NULL)) AS READING,
        EXISTS(SELECT 1 FROM CONTENT_USER_STATE u WHERE u.WORK_ID=e.WORK_ID AND u.PREFERENCE='LIKE' AND (u.USER_ID=? OR ? IS NULL)) AS LIKED,
        (EXISTS(SELECT 1 FROM READLIST_BOOK WHERE BOOK_ID=b.ID) OR EXISTS(SELECT 1 FROM COLLECTION_SERIES WHERE SERIES_ID=b.SERIES_ID)
         OR bm.TITLE_LOCK OR bm.AUTHORS_LOCK OR bm.TAGS_LOCK OR sm.TITLE_LOCK OR sm.TAGS_LOCK) AS SAVED
        FROM BOOK b LEFT JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID LEFT JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID
        LEFT JOIN MEDIA m ON m.BOOK_ID=b.ID LEFT JOIN CONTENT_KEEP k ON k.EDITION_ID=e.ID LEFT JOIN BOOK_METADATA bm ON bm.BOOK_ID=b.ID
        LEFT JOIN SERIES_METADATA sm ON sm.SERIES_ID=b.SERIES_ID WHERE b.DELETED_DATE IS NULL ORDER BY b.CREATED_DATE,b.ID""",
          user,
          user,
          user,
          user,
        ).mapIndexed { index, row ->
          val id = row.str("EDITION").ifEmpty { row.str("ID") }
          val state = history.remove(id)
          EditionCopy(
            id = id,
            pages = counts[id] ?: row.num("PAGE_COUNT"),
            book = row.str("ID"),
            series = row.str("SERIES_ID"),
            library = row.str("LIBRARY_ID"),
            work = row.str("WORK_ID").ifEmpty { id },
            title = row.str("TITLE"),
            url = row.str("URL"),
            hash = row.str("ARCHIVE_HASH"),
            size = row.longValue("FILE_SIZE"),
            revision = row.num("REVISION"),
            order = index,
            width = widths[id] ?: 0,
            completed = state?.completed == true,
            disliked = state?.disliked == true,
            reading = row.num("READING") == 1,
            liked = row.num("LIKED") == 1,
            manual = id in manual,
            saved = row.num("SAVED") == 1,
            pinned = row.num("PINNED") == 1,
            ready = row.str("STATE") !in setOf("PENDING", "FAILED"),
            source = row.get("GALLERY", Long::class.java),
            mediaReady = row.num("ANALYZED") == 1,
          )
        }.toMutableList()
    copies.addAll(history.values)
    if (incoming != null) copies.add(EditionCopy(STAGED, counts[STAGED] ?: incoming.pages.size, book = STAGED, title = incoming.title, width = incoming.width, source = incoming.source))
    val current = EditionSelector.select(copies, links)
    if (intakeBooks.isEmpty()) return current
    // Compare the same snapshot with and without this batch. Replacing an already
    // visible translation does not add a recommendation slot.
    val before = EditionSelector.select(copies.filterNot { it.book in intakeBooks }, links)
    val existing = before.visibleBooks.filter { it.mediaReady && !it.reading }
    val existingIds = existing.mapTo(hashSetOf()) { it.id }
    val existingSeries = existing.mapTo(hashSetOf()) { it.series }
    val upgrades =
      current.filtered.values
        .filter { (it.candidate.id in existingIds || it.candidate.book in priorUpgrades) && it.target.book in intakeBooks }
        .mapTo(hashSetOf()) { it.target.book }
    current.visibleBooks.filter { it.book in intakeBooks && it.series in existingSeries }.mapTo(upgrades) { it.book }
    return current.copy(upgrades = upgrades)
  }

  companion object {
    const val STAGED = ":intake:"
  }
}
