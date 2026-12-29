package org.gotson.komga.infrastructure.content

import org.gotson.komga.infrastructure.nhentai.Gallery
import org.jooq.DSLContext
import org.jooq.Record
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

// SQLite INTEGER is signed 64-bit. jOOQ infers Int for declared INTEGER in
// plain SQL, so project wide values as text before converting to Long.
internal const val ACTION_SELECT = """SELECT ID,STATE,EDITION_ID,TARGET_ID,BOOK_ID,TARGET_BOOK,REASON,URL,HASH,REVISION,
  TARGET_URL,TARGET_HASH,TARGET_REVISION,MATCHED,PAGES,TARGET_PAGES,EXACT,CAST(GALLERY_ID AS TEXT) AS GALLERY_ID,
  CAST(BYTES AS TEXT) AS BYTES,CAST(TARGET_BYTES AS TEXT) AS TARGET_BYTES FROM CONTENT_ACTION"""

internal fun Record.withLongs(vararg fields: String): Map<String, Any?> = intoMap().apply { fields.forEach { field -> if (get(field) != null) put(field, longValue(field)) } }

@Service
class ContentJournal(
  private val db: DSLContext,
) {
  fun pin(edition: String) {
    db.execute("INSERT OR IGNORE INTO CONTENT_KEEP(EDITION_ID) VALUES(?)", edition)
  }

  @Transactional
  fun revoke(gallery: Long) {
    db.execute("UPDATE CONTENT_MATCH_DECISION SET REVOKED=1 WHERE GALLERY_ID=?", gallery)
    db.execute("UPDATE CONTENT_ACTION SET STATE='KEPT',UPDATED_AT=CURRENT_TIMESTAMP WHERE GALLERY_ID=? AND STATE='SKIPPED'", gallery)
  }

  @Transactional
  fun keep(id: String) {
    val row = checkNotNull(db.fetchOne("$ACTION_SELECT WHERE ID=?", id))
    if (row.str("STATE") == "SKIPPED") return revoke(row.longValue("GALLERY_ID"))
    check(
      db.execute(
        """UPDATE CONTENT_ACTION SET STATE='KEPT',ERROR=NULL,UPDATED_AT=CURRENT_TIMESTAMP WHERE ID=?
      AND STATE IN ('FILTERED','QUEUED','ERROR') AND EXISTS (
      SELECT 1 FROM CONTENT_BOOK_LINK l JOIN BOOK b ON b.ID=l.BOOK_ID
      WHERE l.BOOK_ID=CONTENT_ACTION.BOOK_ID AND l.EDITION_ID=CONTENT_ACTION.EDITION_ID AND b.DELETED_DATE IS NULL)""",
        id,
      ) == 1,
    )
    pin(row.str("EDITION_ID"))
  }

  internal fun skipped(
    gallery: Gallery,
    edition: String?,
    target: EditionCopy,
    evidence: Overlap?,
    reason: String,
  ) {
    db.execute(
      """UPDATE CONTENT_ACTION SET STATE='RELEASED',UPDATED_AT=CURRENT_TIMESTAMP
       WHERE STATE='SKIPPED' AND GALLERY_ID=?""",
      gallery.id,
    )
    db.execute(
      """INSERT INTO CONTENT_ACTION(ID,EDITION_ID,TARGET_ID,TARGET_BOOK,GALLERY_ID,TITLE,TARGET_TITLE,
      REASON,STATE,MATCHED,PAGES,TARGET_PAGES,EXACT,BYTES) VALUES(?,?,?,?,?,?,?,?,'SKIPPED',?,?,?,?,0)""",
      UUID.randomUUID().toString(),
      edition,
      target.id,
      target.book,
      gallery.id,
      gallery.subtitle,
      target.title,
      reason,
      evidence?.matched ?: 0,
      evidence?.pages ?: gallery.pages,
      evidence?.targetPages ?: target.pages,
      evidence?.exact ?: 0,
    )
  }

  internal fun same(
    row: Record,
    choice: ContentChoice,
  ): Boolean {
    val a = choice.candidate
    val b = choice.target
    val c = choice.evidence
    return row.str("BOOK_ID") == a.book && row.str("EDITION_ID") == a.id && row.str("TARGET_ID") == b.id &&
      row.str("TARGET_BOOK") == b.book && row.str("HASH") == a.hash && row.str("TARGET_HASH") == b.hash &&
      row.str("URL") == a.url && row.str("TARGET_URL") == b.url && row.longValue("BYTES") == a.size &&
      row.longValue("TARGET_BYTES") == b.size && row.num("REVISION") == a.revision && row.num("TARGET_REVISION") == b.revision &&
      row.num("MATCHED") == c.matched && row.num("PAGES") == c.pages && row.num("TARGET_PAGES") == c.targetPages &&
      row.num("EXACT") == c.exact && row.str("REASON") == choice.reason
  }

  internal fun state(
    id: String,
    from: String,
    to: String,
    error: String? = null,
  ) {
    check(db.execute("UPDATE CONTENT_ACTION SET STATE=?,ERROR=?,UPDATED_AT=CURRENT_TIMESTAMP WHERE ID=? AND STATE=?", to, error, id, from) == 1)
  }

  // Write only transitions. An unchanged failure cannot auto-retry on the five-minute sweep.
  internal fun record(
    run: String,
    choices: List<ContentChoice>,
    deletes: Set<String>,
  ) {
    val active = db.fetch("$ACTION_SELECT WHERE STATE IN ('QUEUED','FILTERED','ERROR','UNCERTAIN','ABSENT','DELETING')").associateBy { it.str("BOOK_ID") }.toMutableMap()
    for (choice in choices) {
      val a = choice.candidate
      val b = choice.target
      val c = choice.evidence
      val status = if (a.book in deletes) "QUEUED" else "FILTERED"
      val previous = active.remove(a.book)
      if (previous != null) {
        val old = previous.str("STATE")
        if (old in setOf("DELETING", "ABSENT", "UNCERTAIN")) continue
        if (same(previous, choice)) {
          if (old == status || old == "ERROR") continue
          db.execute("UPDATE CONTENT_ACTION SET STATE=?,RUN_ID=?,UPDATED_AT=CURRENT_TIMESTAMP WHERE ID=? AND STATE=?", status, run, previous.str("ID"), old)
          continue
        }
        state(previous.str("ID"), old, "RELEASED")
      }
      db.execute(
        """INSERT INTO CONTENT_ACTION(ID,RUN_ID,EDITION_ID,TARGET_ID,BOOK_ID,TARGET_BOOK,GALLERY_ID,TITLE,TARGET_TITLE,REASON,STATE,
        MATCHED,PAGES,TARGET_PAGES,EXACT,BYTES,URL,HASH,REVISION,TARGET_URL,TARGET_HASH,TARGET_BYTES,TARGET_REVISION)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        UUID.randomUUID().toString(),
        run,
        a.id,
        b.id,
        a.book,
        b.book,
        a.source,
        a.title,
        b.title,
        choice.reason,
        status,
        c.matched,
        c.pages,
        c.targetPages,
        c.exact,
        a.size,
        a.url,
        a.hash,
        a.revision,
        b.url,
        b.hash,
        b.size,
        b.revision,
      )
    }
    active.values.filter { it.str("STATE") in setOf("FILTERED", "QUEUED", "ERROR") }.forEach { state(it.str("ID"), it.str("STATE"), "RELEASED") }
    db.execute(
      """UPDATE CONTENT_ACTION SET STATE='RELEASED',UPDATED_AT=CURRENT_TIMESTAMP WHERE STATE='SKIPPED'
      AND NOT EXISTS(SELECT 1 FROM CONTENT_SKIPPED s WHERE s.GALLERY_ID=CONTENT_ACTION.GALLERY_ID)""",
    )
  }

  private val fields = """ID AS id, RUN_ID AS runId, BOOK_ID AS bookId, TARGET_BOOK AS targetBook, CAST(GALLERY_ID AS TEXT) AS galleryId, TITLE AS title,
    TARGET_TITLE AS targetTitle, STATE AS state, REASON AS reason, MATCHED AS matched, PAGES AS pages, TARGET_PAGES AS targetPages,
    EXACT AS exact, CAST(BYTES AS TEXT) AS bytes, ERROR AS error,
    strftime('%Y-%m-%dT%H:%M:%SZ',CREATED_AT) AS createdAt,strftime('%Y-%m-%dT%H:%M:%SZ',UPDATED_AT) AS updatedAt"""

  fun detail(id: String) = db.fetchOne("SELECT " + fields + " FROM CONTENT_ACTION WHERE ID=?", id)?.withLongs("bytes", "galleryId")

  fun records(
    filter: String,
    page: Int,
    size: Int,
  ): Map<String, Any> {
    val where =
      when (filter) {
        "FILTERED" -> "STATE IN ('FILTERED','QUEUED','DELETING')"
        "ERROR" -> "STATE IN ('ABSENT','ERROR','UNCERTAIN')"
        "ALL" -> "1"
        else -> "STATE=?"
      }
    val params = if (where == "STATE=?") arrayOf(filter) else emptyArray()
    val limit = size.coerceIn(1, 100)
    val counts =
      db.fetchOne(
        """SELECT count(*) AS total,
      coalesce(sum(BOOK_ID IS NOT NULL),0) AS filtered,
      coalesce(sum(BOOK_ID IS NULL),0) AS skipped,
      coalesce(sum(STATE='DELETED'),0) AS deleted,
      CAST(coalesce(sum(CASE WHEN STATE='DELETED' THEN BYTES ELSE 0 END),0) AS TEXT) AS bytes,
      coalesce(sum(STATE IN ('ABSENT','ERROR','UNCERTAIN')),0) AS errors,
      coalesce(sum(STATE IN ('QUEUED','DELETING')),0) AS pending FROM CONTENT_ACTION""",
      )!!
    val data = db.fetch("SELECT " + fields + " FROM CONTENT_ACTION WHERE " + where + " ORDER BY UPDATED_AT DESC,rowid DESC LIMIT ? OFFSET ?", *params, limit, page.coerceAtLeast(0).toLong() * limit)
    return mapOf("items" to data.map { it.withLongs("bytes", "galleryId") }, "stats" to counts.withLongs("bytes"), "total" to db.fetchOne("SELECT count(*) AS N FROM CONTENT_ACTION WHERE " + where, *params)!!.num("N"))
  }
}
