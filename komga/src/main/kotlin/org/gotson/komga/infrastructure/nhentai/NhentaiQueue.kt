package org.gotson.komga.infrastructure.nhentai

import org.gotson.komga.jooq.main.Tables
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class IntakeBatch(
  val id: String,
  val libraryId: String,
  val query: String,
  val state: String,
  val page: Int,
  val totalPages: Int,
  val total: Int,
  val pages: Long,
  val skipped: Int,
  val done: Int,
  val failed: Int,
  val error: String?,
  val retryAt: Long,
  val createdAt: Long,
) {
  // Selected batches always have items and never scan a page, even if every item is skipped.
  val allPages: Boolean get() = page > 0 || (total == 0 && skipped == 0)
}

data class IntakeBook(
  val id: Long,
  val title: String,
  val bookId: String?,
  val error: String?,
  val aiStatus: String?,
  val aiError: String?,
)

data class IntakeWork(
  val batch: String,
  val library: String,
  val mount: String,
  val query: String,
  val sort: String,
  val page: Int,
  val attempts: Int,
  val id: Long?,
  val published: Boolean,
  val target: String?,
  val checksum: String?,
  val pages: Int,
  val force: Boolean = false,
)

@Component
class NhentaiQueue(
  private val db: DSLContext,
) {
  fun excluded(ids: List<Long>): Set<Long> =
    ids
      .distinct()
      .chunked(300)
      .flatMap { chunk ->
        val params = chunk.joinToString { "?" }
        db
          .fetch(
            """SELECT GALLERY_ID FROM NHENTAI_HISTORY WHERE GALLERY_ID IN ($params)
           UNION SELECT GALLERY_ID FROM CONTENT_SKIPPED WHERE GALLERY_ID IN ($params)
           UNION SELECT GALLERY_ID FROM NHENTAI_ITEM WHERE GALLERY_ID IN ($params) AND STATE IN ('PENDING','WORKING','PUBLISHED')""",
            *(chunk + chunk + chunk).toTypedArray(),
          ).map { it.long("GALLERY_ID") }
      }.toSet()

  fun known(id: Long) = db.fetchOne("SELECT 1 FROM NHENTAI_HISTORY WHERE GALLERY_ID=? UNION SELECT 1 FROM CONTENT_SKIPPED WHERE GALLERY_ID=?", id, id) != null

  fun authors(
    bookId: String?,
    seriesId: String?,
  ): List<String> =
    db
      .fetch(
        """SELECT DISTINCT trim(json_extract(t.value,'$.value')) AS ARTIST
         FROM BOOK b JOIN BOOK_ENRICHMENT_SOURCE s ON s.BOOK_ID=b.ID, json_each(s.INPUT_JSON,'$.tags') t
         WHERE b.DELETED_DATE IS NULL AND (b.ID=? OR b.SERIES_ID=?) AND json_extract(t.value,'$.type')='artist'
         AND lower(trim(json_extract(t.value,'$.value'))) NOT IN ('','unknown') ORDER BY ARTIST""",
        bookId,
        seriesId,
      ).map { it.string("ARTIST") }

  @Transactional
  fun create(
    library: String,
    mount: String,
    query: String,
    sort: String,
    ids: List<Long>,
    force: Boolean = false,
  ): String {
    val batch = UUID.randomUUID().toString()
    db.execute(
      "INSERT INTO NHENTAI_BATCH(ID,LIBRARY_ID,MOUNT,QUERY,SORT,STATE,CREATED_AT) VALUES(?,?,?,?,?,?,?)",
      batch,
      library,
      mount,
      query,
      sort,
      if (ids.isEmpty()) "PREPARING" else "READY",
      System.currentTimeMillis(),
    )
    if (ids.isNotEmpty()) {
      add(batch, ids.distinct().map { Candidate(it, 0) }, force)
      confirm(batch)
    }
    return batch
  }

  private fun add(
    batch: String,
    rows: List<Candidate>,
    force: Boolean = false,
  ) {
    rows.forEach { row ->
      val reason =
        when {
          db.fetchOne("SELECT 1 FROM NHENTAI_ITEM WHERE GALLERY_ID=? AND STATE IN ('PENDING','WORKING','PUBLISHED')", row.id) != null -> "QUEUED"
          force -> null
          db.fetchOne("SELECT 1 FROM NHENTAI_HISTORY WHERE GALLERY_ID=?", row.id) != null -> "HISTORY"
          else -> db.fetchOne("SELECT REASON FROM CONTENT_SKIPPED WHERE GALLERY_ID=?", row.id)?.string("REASON")
        }
      db.execute(
        """INSERT OR IGNORE INTO NHENTAI_ITEM(BATCH_ID,GALLERY_ID,PAGES,STATE,FORCE_INTAKE,SKIP_REASON)
         VALUES(?,?,?,?,?,?)""",
        batch,
        row.id,
        row.pages,
        if (reason != null)"SKIPPED" else "PREVIEW",
        force,
        reason,
      )
    }
  }

  @Transactional
  fun append(
    work: IntakeWork,
    result: CandidatePage,
  ) {
    val page = work.page + 1
    val updated =
      db.execute(
        """UPDATE NHENTAI_BATCH SET PAGE=?,TOTAL_PAGES=?,STATE=?,ERROR=NULL,ATTEMPTS=0,RETRY_AT=0
         WHERE ID=? AND PAGE=? AND STATE='PREPARING'""",
        page,
        result.totalPages,
        if (page >= result.totalPages || result.results.isEmpty()) "READY" else "PREPARING",
        work.batch,
        work.page,
      )
    if (updated == 1) add(work.batch, result.results)
  }

  @Transactional
  fun confirm(batch: String) {
    transition(batch, "READY", "RUNNING")
    enqueue(batch)
  }

  private fun enqueue(batch: String) {
    // The partial unique index arbitrates simultaneous confirmations, including overlapping previews.
    db.execute(
      """UPDATE OR IGNORE NHENTAI_ITEM SET STATE='PENDING',ERROR=NULL WHERE BATCH_ID=? AND STATE='PREVIEW'
         AND (FORCE_INTAKE=1 OR (NOT EXISTS (SELECT 1 FROM NHENTAI_HISTORY h WHERE h.GALLERY_ID=NHENTAI_ITEM.GALLERY_ID)
           AND NOT EXISTS (SELECT 1 FROM CONTENT_SKIPPED d WHERE d.GALLERY_ID=NHENTAI_ITEM.GALLERY_ID)))""",
      batch,
    )
    db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED',SKIP_REASON='KNOWN' WHERE BATCH_ID=? AND STATE='PREVIEW'", batch)
    settle(batch)
  }

  private fun transition(
    batch: String,
    from: String,
    to: String,
  ) {
    if (db.execute("UPDATE NHENTAI_BATCH SET STATE=?,ATTEMPTS=0,RETRY_AT=0,ERROR=NULL WHERE ID=? AND STATE=?", to, batch, from) == 0) {
      throw IntakeException("任务已变更，请刷新", 409)
    }
  }

  @Transactional
  fun cancel(batch: String) {
    // Finish a file already being published, but never start another one.
    db.execute("UPDATE NHENTAI_BATCH SET STATE='CANCELLED',ERROR=NULL,RETRY_AT=0 WHERE ID=? AND STATE IN ('RUNNING','READY','PREPARING','PREVIEW_FAILED')", batch)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED' WHERE BATCH_ID=? AND STATE IN ('PREVIEW','PENDING')", batch)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED' WHERE BATCH_ID=? AND STATE='WORKING' AND TARGET IS NULL", batch)
  }

  @Transactional
  fun retry(batch: String) {
    if (db.execute("UPDATE NHENTAI_BATCH SET STATE='PREPARING',ERROR=NULL,RETRY_AT=0,ATTEMPTS=0 WHERE ID=? AND STATE='PREVIEW_FAILED'", batch) > 0) return
    if (db.execute(
        """UPDATE NHENTAI_BATCH SET STATE='RUNNING',ERROR=NULL,RETRY_AT=0,ATTEMPTS=0
           WHERE ID=? AND STATE IN ('COMPLETED','CANCELLED') AND EXISTS
           (SELECT 1 FROM NHENTAI_ITEM WHERE BATCH_ID=? AND STATE IN ('FAILED','REGISTRATION_FAILED'))""",
        batch,
        batch,
      ) == 0
    )
      throw IntakeException("没有可重试的任务", 409)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='PUBLISHED',ERROR=NULL WHERE BATCH_ID=? AND STATE='REGISTRATION_FAILED'", batch)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='PREVIEW',ERROR=NULL WHERE BATCH_ID=? AND STATE='FAILED'", batch)
    enqueue(batch)
  }

  @Transactional(readOnly = true)
  fun list(id: String? = null): List<IntakeBatch> {
    val b = Tables.NHENTAI_BATCH
    // SQLite stores 64-bit epoch millis, but jOOQ reads declared INTEGER columns as Int by default.
    val retryAt = b.RETRY_AT.coerce(SQLDataType.BIGINT)
    val createdAt = b.CREATED_AT.coerce(SQLDataType.BIGINT)
    val filter =
      if (id == null) {
        val recent =
          db
            .select(b.ID)
            .from(b)
            .orderBy(b.CREATED_AT.desc())
            .limit(20)
        val active = b.STATE.`in`("RUNNING", "PREPARING", "READY", "PREVIEW_FAILED")
        active.or(b.ID.`in`(recent))
      } else {
        b.ID.eq(id)
      }
    val rows =
      db
        .select(b.ID, b.LIBRARY_ID, b.QUERY, b.STATE, b.PAGE, b.TOTAL_PAGES, b.ERROR, retryAt, createdAt)
        .from(b)
        .where(filter)
        .orderBy(b.CREATED_AT.desc())
        .fetch()
    return rows.map { row ->
      val count =
        db.fetchOne(
          """SELECT count(*) AS N, sum(STATE='SKIPPED') AS SKIPPED, sum(STATE='DONE') AS DONE,
           sum(STATE IN ('FAILED','REGISTRATION_FAILED')) AS FAILED,
           sum(CASE WHEN STATE!='SKIPPED' THEN PAGES ELSE 0 END) AS PAGES, max(ERROR) AS ERROR
           FROM NHENTAI_ITEM WHERE BATCH_ID=?""",
          row[b.ID],
        )!!
      IntakeBatch(
        row[b.ID],
        row[b.LIBRARY_ID],
        row[b.QUERY],
        row[b.STATE],
        row[b.PAGE],
        row[b.TOTAL_PAGES],
        count.int("N") - count.int("SKIPPED"),
        count.long("PAGES"),
        count.int("SKIPPED"),
        count.int("DONE"),
        count.int("FAILED"),
        row[b.ERROR] ?: count.get("ERROR") as String?,
        row[retryAt],
        row[createdAt],
      )
    }
  }

  fun books(batch: String): List<IntakeBook> =
    db
      .fetch(
        """SELECT i.GALLERY_ID,COALESCE(NULLIF(m.TITLE,''),i.TITLE) AS TITLE,b.ID AS BOOK_ID,i.ERROR,
           CASE WHEN e.STATUS='STALE' AND e.RESULT_JSON IS NOT NULL THEN NULL ELSE e.STATUS END AS AI_STATUS,
           e.LAST_ERROR AS AI_ERROR FROM NHENTAI_ITEM i
         LEFT JOIN BOOK b ON i.BOOK_ID=b.ID AND b.DELETED_DATE IS NULL
         LEFT JOIN NHENTAI_LIBRARY_SOURCE s ON s.BOOK_ID=b.ID AND s.GALLERY_ID=i.GALLERY_ID
         LEFT JOIN BOOK_METADATA m ON m.BOOK_ID=s.BOOK_ID
         LEFT JOIN BOOK_ENRICHMENT_STATE e ON e.BOOK_ID=s.BOOK_ID AND e.PROCESSOR='AI_TITLE'
         WHERE i.BATCH_ID=? AND i.STATE IN ('DONE','FAILED','REGISTRATION_FAILED') ORDER BY i.rowid""",
        batch,
      ).map {
        IntakeBook(
          it.long("GALLERY_ID"),
          it.string("TITLE"),
          it.get("BOOK_ID") as String?,
          it.get("ERROR") as String?,
          it.get("AI_STATUS") as String?,
          it.get("AI_ERROR") as String?,
        )
      }

  fun skipped(batch: String) =
    db
      .fetch(
        """SELECT i.GALLERY_ID AS galleryId,coalesce(i.SKIP_REASON,'CANCELLED') AS reason, d.TITLE AS title, d.DETAIL AS detail
    FROM NHENTAI_ITEM i LEFT JOIN CONTENT_MATCH_DECISION d ON d.GALLERY_ID=i.GALLERY_ID
    WHERE BATCH_ID=? AND STATE='SKIPPED' ORDER BY i.rowid""",
        batch,
      ).intoMaps()

  fun hasWork(): Boolean =
    db.fetchOne(
      """SELECT 1 FROM NHENTAI_BATCH WHERE STATE IN ('RUNNING','PREPARING')
         OR (STATE='CANCELLED' AND EXISTS (SELECT 1 FROM NHENTAI_ITEM
         WHERE BATCH_ID=NHENTAI_BATCH.ID AND STATE IN ('WORKING','PUBLISHED'))) LIMIT 1""",
    ) != null

  @Transactional
  fun next(
    now: Long,
    canRequest: Boolean,
    canDownload: Boolean,
  ): IntakeWork? {
    val row =
      db.fetchOne(
        """SELECT b.*,i.GALLERY_ID,i.STATE AS PHASE,i.TARGET,i.CHECKSUM,i.PAGES,i.FORCE_INTAKE
         FROM NHENTAI_BATCH b LEFT JOIN NHENTAI_ITEM i ON i.BATCH_ID=b.ID AND i.STATE IN ('WORKING','PUBLISHED','PENDING')
         WHERE b.RETRY_AT<=? AND (
            (b.STATE='PREPARING' AND ?)
            OR (b.STATE IN ('RUNNING','CANCELLED') AND i.GALLERY_ID IS NOT NULL AND (i.STATE='PUBLISHED' OR i.TARGET IS NOT NULL OR ?)))
         ORDER BY i.TARGET IS NOT NULL DESC,b.STATE='PREPARING' ASC,b.CREATED_AT,i.rowid LIMIT 1""",
        now,
        canRequest,
        canDownload,
      ) ?: return null
    // A preview has no item yet. A primitive Long converts SQL NULL to 0.
    val id = row.get("GALLERY_ID", Long::class.javaObjectType)
    val batch = row.string("ID")
    if (id != null && row.string("PHASE") == "PENDING") {
      db.execute("UPDATE NHENTAI_ITEM SET STATE='WORKING' WHERE BATCH_ID=? AND GALLERY_ID=?", batch, id)
    }
    return IntakeWork(
      batch,
      row.string("LIBRARY_ID"),
      row.string("MOUNT"),
      row.string("QUERY"),
      row.string("SORT"),
      row.int("PAGE"),
      row.int("ATTEMPTS"),
      id,
      row.string("PHASE") == "PUBLISHED",
      row.get("TARGET") as String?,
      row.get("CHECKSUM") as String?,
      row.int("PAGES"),
      row.int("FORCE_INTAKE") == 1,
    )
  }

  fun active(work: IntakeWork) =
    db.fetchOne(
      "SELECT 1 FROM NHENTAI_ITEM WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE='WORKING'",
      work.batch,
      work.id,
    ) != null

  fun prepared(
    work: IntakeWork,
    gallery: Gallery,
    target: String,
    checksum: String,
  ): Boolean =
    db.execute(
      "UPDATE NHENTAI_ITEM SET TARGET=?,CHECKSUM=?,TITLE=?,PAGES=? WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE='WORKING'",
      target,
      checksum,
      gallery.subtitle,
      gallery.pages,
      work.batch,
      work.id,
    ) == 1

  fun remember(id: Long) {
    db.execute("INSERT OR IGNORE INTO NHENTAI_HISTORY(GALLERY_ID) VALUES(?)", id)
  }

  fun resetTarget(work: IntakeWork) {
    db.execute(
      """UPDATE NHENTAI_ITEM SET TARGET=NULL,CHECKSUM=NULL,
         STATE=CASE WHEN (SELECT STATE FROM NHENTAI_BATCH WHERE ID=?)='CANCELLED' THEN 'SKIPPED' ELSE 'PENDING' END
         WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE='WORKING'""",
      work.batch,
      work.batch,
      work.id,
    )
  }

  @Transactional
  fun published(work: IntakeWork) {
    remember(checkNotNull(work.id))
    db.execute("UPDATE NHENTAI_ITEM SET STATE='PUBLISHED' WHERE BATCH_ID=? AND GALLERY_ID=?", work.batch, work.id)
  }

  @Transactional
  fun finish(
    work: IntakeWork,
    bookId: String? = null,
    error: String? = null,
    reason: String? = null,
  ) {
    db.execute(
      """UPDATE NHENTAI_ITEM SET STATE=CASE WHEN ? IS NOT NULL THEN 'DONE' WHEN ? IS NULL THEN 'SKIPPED'
         WHEN STATE='PUBLISHED' THEN 'REGISTRATION_FAILED' ELSE 'FAILED' END,BOOK_ID=?,ERROR=?,SKIP_REASON=?
         WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE IN ('WORKING','PUBLISHED')""",
      bookId,
      error,
      bookId,
      error,
      reason,
      work.batch,
      work.id,
    )
    db.execute("UPDATE NHENTAI_BATCH SET ATTEMPTS=0,ERROR=NULL,RETRY_AT=0 WHERE ID=?", work.batch)
    settle(work.batch)
  }

  private fun settle(batch: String) {
    db.execute(
      """UPDATE NHENTAI_BATCH SET STATE='COMPLETED' WHERE ID=? AND STATE='RUNNING'
         AND NOT EXISTS (SELECT 1 FROM NHENTAI_ITEM WHERE BATCH_ID=? AND STATE IN ('PENDING','WORKING','PUBLISHED'))""",
      batch,
      batch,
    )
  }

  @Transactional
  fun failed(
    work: IntakeWork,
    failure: IntakeException,
  ) {
    val wait = failure.status == 429 || failure.status == 401
    if (wait || (failure.status >= 500 && work.attempts < 2)) {
      val retryAt = if (wait) failure.retryAt else System.currentTimeMillis() + 30000L * (work.attempts + 1)
      db.execute(
        "UPDATE NHENTAI_BATCH SET ERROR=?,RETRY_AT=?,ATTEMPTS=ATTEMPTS+? WHERE ID=?",
        failure.message,
        retryAt,
        if (wait) 0 else 1,
        work.batch,
      )
    } else if (work.id == null) {
      db.execute("UPDATE NHENTAI_BATCH SET STATE='PREVIEW_FAILED',ERROR=? WHERE ID=? AND STATE='PREPARING'", failure.message, work.batch)
    } else {
      finish(work, error = failure.message)
    }
  }

  private fun Record.string(name: String) = get(name, String::class.java).orEmpty()

  private fun Record.int(name: String) = get(name, Int::class.java) ?: 0

  private fun Record.long(name: String) = get(name, Long::class.java) ?: 0L
}
