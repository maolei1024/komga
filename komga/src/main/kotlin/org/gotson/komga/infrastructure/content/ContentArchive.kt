package org.gotson.komga.infrastructure.content

import com.fasterxml.jackson.databind.ObjectMapper
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.infrastructure.nhentai.Gallery
import org.gotson.komga.infrastructure.nhentai.IntakeException
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.util.UUID

data class ContentHit(
  val edition: String,
  val comparison: ContentComparison,
  val sameFile: Boolean,
  val blocked: Boolean,
)

@Service
class ContentArchive(
  private val db: DSLContext,
  private val matcher: ContentMatcher,
  private val memory: ContentMemory,
  private val policy: ContentPolicy,
  private val journal: ContentJournal,
  private val fingerprints: ContentFingerprint,
  private val tx: TransactionTemplate,
  private val mapper: ObjectMapper,
) {
  fun pages(edition: String): List<DedupPageFeature> =
    db.fetch("SELECT * FROM CONTENT_PAGE_FEATURE WHERE EDITION_ID=? ORDER BY PAGE_NUMBER", edition).map {
      DedupPageFeature(edition, "", 1, it.num("PAGE_NUMBER"), it.str("EXACT_HASH"), it["PERCEPTUAL_HASH"] as ByteArray, it.num("QUALITY"))
    }

  fun reusable(
    bookId: String,
    hash: String,
  ): List<DedupPageFeature> {
    val id =
      db
        .fetchOne(
          """SELECT e.ID FROM CONTENT_EDITION e JOIN CONTENT_BOOK_LINK l ON l.EDITION_ID=e.ID
      WHERE l.BOOK_ID=? AND e.ARCHIVE_HASH=? AND e.SCHEMA_VERSION=1""",
          bookId,
          hash,
        )?.str("ID") ?: return emptyList()
    return pages(id)
  }

  fun edition(book: String) = db.fetchOne("SELECT EDITION_ID FROM CONTENT_BOOK_LINK WHERE BOOK_ID=?", book)?.str("EDITION_ID")

  fun reviewPairs(book: Book): Set<Pair<String, String>> =
    db
      .fetch(
        """SELECT other.BOOK_ID AS ID FROM CONTENT_BOOK_LINK self
       JOIN CONTENT_RELATION r ON (r.LEFT_ID=self.EDITION_ID OR r.RIGHT_ID=self.EDITION_ID)
       JOIN CONTENT_BOOK_LINK other ON other.EDITION_ID=CASE WHEN r.LEFT_ID=self.EDITION_ID THEN r.RIGHT_ID ELSE r.LEFT_ID END
       JOIN BOOK b ON b.ID=other.BOOK_ID AND b.DELETED_DATE IS NULL
       WHERE self.BOOK_ID=? AND b.LIBRARY_ID=? AND self.STATE='READY' AND other.STATE='READY'
         AND r.DECISION IN ('AUTO','SAME')""",
        book.id,
        book.libraryId,
      ).mapTo(linkedSetOf()) { minOf(book.id, it.str("ID")) to maxOf(book.id, it.str("ID")) }

  fun mayMatch(title: String): Boolean = db.fetchOne("SELECT 1 FROM CONTENT_EDITION WHERE TITLE_KEY=? AND COVER IS NOT NULL LIMIT 1", titleKey(title)) != null

  fun precheck(
    gallery: Gallery,
    cover: () -> ByteArray,
  ): Boolean {
    val key = titleKey(gallery.subtitle)
    val artists =
      gallery.tags
        .filter { it.type == "artist" }
        .map { it.raw.trim().lowercase() }
        .filter { it.isNotBlank() && it != "unknown" }
    if (key.isEmpty() || artists.isEmpty() || gallery.pages < 1) return false
    val candidates =
      db
        .fetch(
          """SELECT e.* FROM CONTENT_EDITION e JOIN CONTENT_BLOCKER t ON t.ID=e.ID
     WHERE TITLE_KEY=? AND COVER IS NOT NULL
       AND EXISTS(SELECT 1 FROM CONTENT_USER_STATE u WHERE u.WORK_ID=e.WORK_ID AND (u.COMPLETED_AT IS NOT NULL OR u.PREFERENCE='DISLIKE'))
       AND NOT EXISTS (SELECT 1 FROM CONTENT_BOOK_LINK l WHERE l.EDITION_ID=e.ID AND l.STATE<>'READY')
       AND 10*abs(PAGE_COUNT-?)<=max(PAGE_COUNT,?)
       AND NOT EXISTS(SELECT 1 FROM CONTENT_MATCH_DECISION d WHERE d.GALLERY_ID=? AND d.REVOKED=1)""",
          key,
          gallery.pages,
          gallery.pages,
          gallery.id,
        ).filter { row -> mapper.readTree(row.str("AUTHORS")).any { it.asText() in artists } }
    if (candidates.isEmpty()) return false
    val bytes =
      try {
        cover()
      } catch (e: IntakeException) {
        if (e.status == 401 || e.status == 429) throw e
        return false
      }
    val hash = runCatching { fingerprints.cover(bytes) }.getOrNull() ?: return false
    val hit = candidates.firstOrNull { matcher.coverMatches(it["COVER"] as ByteArray, hash) } ?: return false
    tx.executeWithoutResult {
      record(gallery, null, hit.str("ID"), "METADATA", "原题、作者、页数和封面高度相似")
      journal.skipped(gallery, null, EditionCopy(hit.str("ID"), hit.num("PAGE_COUNT"), title = hit.str("TITLE")), null, "METADATA")
    }
    return true
  }

  private fun record(
    gallery: Gallery,
    id: String?,
    target: String,
    reason: String,
    detail: String,
  ) {
    db.execute(
      """INSERT INTO CONTENT_MATCH_DECISION(GALLERY_ID,TITLE,EDITION_ID,TARGET_ID,REASON,DETAIL) VALUES(?,?,?,?,?,?)
     ON CONFLICT(GALLERY_ID) DO UPDATE SET TITLE=excluded.TITLE,EDITION_ID=excluded.EDITION_ID,TARGET_ID=excluded.TARGET_ID,
     REASON=excluded.REASON,DETAIL=excluded.DETAIL,REVOKED=0,UPDATED_AT=CURRENT_TIMESTAMP""",
      gallery.id,
      gallery.subtitle,
      id,
      target,
      reason,
      detail,
    )
  }

  private fun hits(
    fp: Fingerprint,
    current: String?,
  ): List<ContentHit> {
    val candidates = matcher.candidates(fp.pages, fp.hash, fp.title).toMutableSet()
    if (current != null) {
      // A previous match can fall outside the bounded nearest-neighbour list
      // when other editions are added. Still re-evaluate its evidence.
      candidates.remove(current)
      db
        .fetch(
          """SELECT RIGHT_ID AS ID FROM CONTENT_RELATION WHERE LEFT_ID=? AND DECISION='AUTO'
          UNION SELECT LEFT_ID FROM CONTENT_RELATION WHERE RIGHT_ID=? AND DECISION='AUTO'""",
          current,
          current,
        ).forEach { candidates.add(it.str("ID")) }
    }
    val ads = matcher.ads()
    val common = matcher.frequent(fp.pages)
    return candidates
      .chunked(300)
      .flatMap { ids ->
        db
          .fetch(
            """SELECT e.ID,e.ARCHIVE_HASH,t.ID IS NOT NULL AS BLOCKED FROM CONTENT_EDITION e
       LEFT JOIN CONTENT_BLOCKER t ON t.ID=e.ID WHERE e.SCHEMA_VERSION=1
           AND NOT EXISTS (SELECT 1 FROM CONTENT_BOOK_LINK l WHERE l.EDITION_ID=e.ID AND l.STATE<>'READY')
           AND e.ID IN (""" + placeholders(ids) + ")",
            *ids.toTypedArray(),
          ).mapNotNull { row ->
            val id = row.str("ID")
            val sameFile = row.str("ARCHIVE_HASH") == fp.hash
            if (current != null && db.fetchOne(
                """SELECT 1 FROM CONTENT_RELATION WHERE LEFT_ID=? AND RIGHT_ID=? AND DECISION<>'AUTO'
           UNION ALL SELECT 1 FROM DEDUP_PAIR_DECISION d JOIN CONTENT_BOOK_LINK a ON a.BOOK_ID=d.BOOK_LOW_ID
           JOIN CONTENT_BOOK_LINK b ON b.BOOK_ID=d.BOOK_HIGH_ID WHERE (a.EDITION_ID=? AND b.EDITION_ID=?) OR (a.EDITION_ID=? AND b.EDITION_ID=?) LIMIT 1""",
                minOf(current, id),
                maxOf(current, id),
                current,
                id,
                id,
                current,
              ) != null
            )
              return@mapNotNull null
            val c = matcher.compare(fp.pages, pages(id), ads, common)
            if (!sameFile && (!c.informative || maxOf(c.alignment.coverageLeft, c.alignment.coverageRight) < 0.3))
              null
            else
              ContentHit(id, c, sameFile, row.num("BLOCKED") == 1)
          }
      }.sortedWith(compareByDescending<ContentHit> { it.sameFile }.thenByDescending { it.comparison.matched }.thenBy { it.edition })
  }

  private fun store(
    id: String,
    fp: Fingerprint,
    comparisons: List<ContentHit>,
  ) {
    db.execute(
      """UPDATE CONTENT_EDITION SET TITLE=?,TITLE_KEY=?,AUTHORS=?,PAGE_COUNT=?,COVER=?,ARCHIVE_HASH=?,SCHEMA_VERSION=1 WHERE ID=?""",
      fp.title,
      titleKey(fp.title),
      mapper.writeValueAsString(fp.authors),
      fp.pages.size,
      fp.pages.first().perceptualHash,
      fp.hash,
      id,
    )
    fp.source?.let { db.execute("INSERT OR IGNORE INTO CONTENT_SOURCE(GALLERY_ID,EDITION_ID) VALUES(?,?)", it, id) }
    db.execute("DELETE FROM CONTENT_PAGE_FEATURE WHERE EDITION_ID=?", id)
    fp.pages.chunked(200).forEach { chunk ->
      db.batch(chunk.map { db.query("INSERT INTO CONTENT_PAGE_FEATURE(EDITION_ID,PAGE_NUMBER,EXACT_HASH,PERCEPTUAL_HASH,QUALITY) VALUES(?,?,?,?,?)", id, it.pageNumber, it.exactHash, it.perceptualHash, it.quality) }).execute()
    }
    db.execute("DELETE FROM CONTENT_RELATION WHERE (LEFT_ID=? OR RIGHT_ID=?) AND DECISION='AUTO'", id, id)
    for (hit in comparisons) {
      val c = hit.comparison
      val a = id < hit.edition
      val evidence = c.evidence() + mapOf("incoming" to id, "sameFile" to hit.sameFile)
      db.execute(
        """INSERT OR IGNORE INTO CONTENT_RELATION(LEFT_ID,RIGHT_ID,LEFT_PAGES,RIGHT_PAGES,MATCHED,EVIDENCE)
       VALUES(?,?,?,?,?,?)""",
        minOf(id, hit.edition),
        maxOf(id, hit.edition),
        if (a) c.leftPages.size else c.rightPages.size,
        if (a) c.rightPages.size else c.leftPages.size,
        c.matched,
        mapper.writeValueAsString(evidence),
      )
    }
    comparisons.firstOrNull { it.sameFile || it.comparison.equivalent }?.let { hit ->
      if (db.fetchOne("SELECT 1 FROM CONTENT_RELATION WHERE LEFT_ID=? AND RIGHT_ID=? AND DECISION='AUTO'", minOf(id, hit.edition), maxOf(id, hit.edition)) != null)
        memory.merge(id, hit.edition, automatic = true)
    }
  }

  private fun createEdition(title: String): String {
    val id = UUID.randomUUID().toString()
    db.execute("INSERT INTO CONTENT_WORK(ID) VALUES(?)", id)
    db.execute("INSERT INTO CONTENT_EDITION(ID,WORK_ID,TITLE) VALUES(?,?,?)", id, id, title)
    return id
  }

  // Staging is inspected before the library path is selected. If suppressed,
  // persist its evidence atomically, never a successful publication.
  fun inspect(
    file: Path,
    gallery: Gallery,
    checksum: String,
  ): Fingerprint = fingerprints.staged(file, gallery, checksum)

  @Synchronized
  fun suppress(
    gallery: Gallery,
    fp: Fingerprint,
  ): Boolean {
    if (revoked(gallery.id)) return false
    val matches = hits(fp, null)
    if (matches.none { it.blocked }) return false
    val id =
      tx.execute {
        val choice = policy.evaluate(null, fp, matches).filtered[ContentPolicy.STAGED] ?: return@execute null
        if (revoked(gallery.id)) return@execute null
        val edition = createEdition(fp.title)
        store(edition, fp, matches)
        val c = choice.evidence
        record(gallery, edition, choice.target.id, "CONTENT", if (c.sameFile) "文件完全相同" else "正文匹配 " + c.matched + " / " + c.pages + " 页")
        journal.skipped(gallery, edition, choice.target, c, choice.reason)
        edition
      } ?: return false
    matcher.indexed(id, fp.pages)
    return true
  }

  private fun revoked(id: Long) = db.fetchOne("SELECT 1 FROM CONTENT_MATCH_DECISION WHERE GALLERY_ID=? AND REVOKED=1", id) != null

  fun keepOnIntake(
    bookId: String,
    gallery: Long,
    force: Boolean,
  ) {
    if (force || revoked(gallery)) {
      journal.pin(checkNotNull(edition(bookId)))
      journal.revoke(gallery)
    }
  }

  @Synchronized
  fun index(
    book: Book,
    provided: Fingerprint? = null,
    expectedHash: String? = null,
    refresh: Boolean = false,
  ): String {
    val link = db.fetchOne("""SELECT l.*,e.ARCHIVE_HASH,e.SCHEMA_VERSION FROM CONTENT_BOOK_LINK l JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID WHERE BOOK_ID=?""", book.id)
    if (!refresh && link?.str("STATE") == "READY" && link.num("SCHEMA_VERSION") == 1 && (expectedHash == null || link.str("ARCHIVE_HASH") == expectedHash)) return link.str("ARCHIVE_HASH")
    val fp = provided ?: fingerprints.book(book) { hash -> if (refresh) emptyList() else reusable(book.id, hash) }
    check(expectedHash == null || expectedHash == fp.hash) { "文件已变更，请刷新书库" }
    val previous = link?.str("EDITION_ID")
    val same = link != null && (link.str("ARCHIVE_HASH").isEmpty() || link.str("ARCHIVE_HASH") == fp.hash)
    val current = previous?.takeIf { same }
    val comparisons = hits(fp, current)
    val id =
      tx.execute {
        val edition = current ?: createEdition(fp.title)
        if (link == null) {
          db.execute("INSERT INTO CONTENT_BOOK_LINK(BOOK_ID,EDITION_ID) VALUES(?,?)", book.id, edition)
          db.execute(
            """INSERT OR IGNORE INTO CONTENT_USER_STATE(USER_ID,WORK_ID,COMPLETED_AT)
         SELECT USER_ID,?,coalesce(READ_DATE,CURRENT_TIMESTAMP) FROM READ_PROGRESS WHERE BOOK_ID=? AND COMPLETED=1""",
            edition,
            book.id,
          )
        }
        check(
          db.execute(
            """UPDATE CONTENT_BOOK_LINK SET EDITION_ID=?,STATE='READY',ATTEMPTS=0,ERROR=NULL
       WHERE BOOK_ID=? AND REVISION=? AND EXISTS(SELECT 1 FROM BOOK WHERE ID=? AND DELETED_DATE IS NULL AND FILE_SIZE=?)""",
            edition,
            book.id,
            link?.num("REVISION") ?: 0,
            book.id,
            book.fileSize,
          ) == 1,
        ) { "生成期间书籍已变更" }
        store(edition, fp, comparisons)
        edition
      }!!
    matcher.indexed(id, fp.pages)
    return fp.hash
  }
}
