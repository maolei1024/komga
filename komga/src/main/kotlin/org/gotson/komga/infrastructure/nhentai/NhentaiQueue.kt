package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.databind.ObjectMapper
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
  val sort: String,
  val goal: Int,
  val maxDownloads: Int,
  val downloads: Int,
  val paused: Boolean,
  val phase: String?,
  val endReason: String?,
  val added: Int,
  val bytes: Long,
  val addedBytes: Long,
  val skipCounts: Map<String, Int>,
  val currentId: Long?,
  val planId: String?,
  val verified: Boolean,
) {
  // Selected batches always have items and never scan a page, even if every item is skipped.
  val allPages: Boolean get() = goal == 0 && (page > 0 || (total == 0 && skipped == 0))
}

data class IntakeBook(
  val id: Long,
  val title: String,
  val bookId: String?,
  val error: String?,
  val aiStatus: String?,
  val aiError: String?,
  val outcome: String?,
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
  val filters: IntakeFilters = IntakeFilters(),
)

@Component
class NhentaiQueue(
  private val db: DSLContext,
  private val mapper: ObjectMapper,
  private val inventory: NhentaiInventory,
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
    owner: String? = null,
    goal: Int = 0,
    maxDownloads: Int = 0,
    filters: IntakeFilters = IntakeFilters(),
    planId: String? = null,
  ): String {
    filters.validate()
    if (goal != 0) {
      if (owner.isNullOrBlank() || ids.isNotEmpty() || force) throw IntakeException("请使用独立的按量任务")
      IntakePlan("", query, sort, goal, maxDownloads, filters).validate()
    } else if (maxDownloads != 0 || planId != null)
      throw IntakeException("请指定补书目标")
    val batch = UUID.randomUUID().toString()
    db.execute(
      """INSERT INTO NHENTAI_BATCH(ID,LIBRARY_ID,MOUNT,QUERY,SORT,STATE,CREATED_AT,OWNER_ID,GOAL,MAX_DOWNLOADS,FILTERS,PLAN_ID)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
      batch,
      library,
      mount,
      query,
      sort,
      when {
        goal > 0 -> "RUNNING"
        ids.isEmpty() -> "PREPARING"
        else -> "READY"
      },
      System.currentTimeMillis(),
      owner,
      goal,
      maxDownloads,
      mapper.writeValueAsString(filters),
      planId,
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
          row.filtered -> "FILTER"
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
    val exhausted = page >= result.totalPages || result.results.isEmpty()
    val updated =
      db.execute(
        """UPDATE NHENTAI_BATCH SET PAGE=?,TOTAL_PAGES=?,EXHAUSTED=?,PHASE=NULL,PAUSED=CASE WHEN GOAL=0 AND ? THEN 0 ELSE PAUSED END,STATE=CASE WHEN GOAL>0 THEN 'RUNNING' WHEN ? THEN 'READY' ELSE 'PREPARING' END,
         ERROR=NULL,ATTEMPTS=0,RETRY_AT=0 WHERE ID=? AND PAGE=? AND (STATE='PREPARING' OR (GOAL>0 AND STATE='RUNNING' AND EXHAUSTED=0))""",
        page,
        result.totalPages,
        exhausted,
        exhausted,
        exhausted,
        work.batch,
        work.page,
      )
    if (updated == 1) {
      add(work.batch, result.results)
      settle(work.batch)
    }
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
    if (db.execute("UPDATE NHENTAI_BATCH SET STATE=?,PAUSED=0,ATTEMPTS=0,RETRY_AT=0,ERROR=NULL WHERE ID=? AND STATE=?", to, batch, from) == 0) {
      throw IntakeException("任务已变更，请刷新", 409)
    }
  }

  fun pause(
    batch: String,
    paused: Boolean,
  ) {
    if (db.execute("UPDATE NHENTAI_BATCH SET PAUSED=? WHERE ID=? AND STATE IN ('RUNNING','PREPARING') AND PAUSED<>?", paused, batch, paused) != 1)
      throw IntakeException("任务已变更，请刷新", 409)
  }

  @Transactional
  fun cancel(batch: String) {
    // Finish a file already being published, but never start another one.
    db.execute("UPDATE NHENTAI_BATCH SET STATE='CANCELLED',PAUSED=0,PHASE=NULL,ERROR=NULL,RETRY_AT=0 WHERE ID=? AND STATE IN ('RUNNING','READY','PREPARING','PREVIEW_FAILED')", batch)
    db.execute("UPDATE NHENTAI_ITEM SET OUTCOME='UNVERIFIED' WHERE BATCH_ID=? AND OUTCOME='VERIFYING'", batch)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED',SKIP_REASON='CANCELLED' WHERE BATCH_ID=? AND STATE IN ('PREVIEW','PENDING')", batch)
    db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED',SKIP_REASON='CANCELLED' WHERE BATCH_ID=? AND STATE='WORKING' AND TARGET IS NULL", batch)
  }

  @Transactional
  fun retry(
    batch: String,
    galleryId: Long? = null,
  ) {
    if (galleryId == null && db.execute("UPDATE NHENTAI_BATCH SET STATE=CASE WHEN GOAL>0 THEN 'RUNNING' ELSE 'PREPARING' END,PAUSED=0,PHASE=NULL,ERROR=NULL,RETRY_AT=0,ATTEMPTS=0 WHERE ID=? AND STATE='PREVIEW_FAILED'", batch) > 0) return
    // A user retry after a goal run is a new selection, never an extension of
    // the original target or download budget. Published files only need registration.
    val retryId = UUID.randomUUID().toString()
    if (db.execute(
        """INSERT INTO NHENTAI_BATCH(ID,LIBRARY_ID,MOUNT,QUERY,SORT,STATE,CREATED_AT,OWNER_ID,FILTERS)
        SELECT ?,LIBRARY_ID,MOUNT,QUERY,SORT,'RUNNING',?,OWNER_ID,FILTERS FROM NHENTAI_BATCH
        WHERE ID=? AND GOAL>0 AND STATE IN ('COMPLETED','CANCELLED')""",
        retryId,
        System.currentTimeMillis(),
        batch,
      ) == 1
    ) {
      val copied =
        db.execute(
          """INSERT OR IGNORE INTO NHENTAI_ITEM(BATCH_ID,GALLERY_ID,PAGES,STATE,TITLE,TARGET,CHECKSUM)
        SELECT ?,GALLERY_ID,PAGES,CASE WHEN STATE='REGISTRATION_FAILED' THEN 'PUBLISHED' ELSE 'PREVIEW' END,TITLE,
        CASE WHEN STATE='REGISTRATION_FAILED' THEN TARGET END,CASE WHEN STATE='REGISTRATION_FAILED' THEN CHECKSUM END
        FROM NHENTAI_ITEM WHERE BATCH_ID=? AND STATE IN ('FAILED','REGISTRATION_FAILED') AND (? IS NULL OR GALLERY_ID=?)
        AND NOT EXISTS (SELECT 1 FROM NHENTAI_ITEM other WHERE other.GALLERY_ID=NHENTAI_ITEM.GALLERY_ID AND other.STATE IN ('DONE','PENDING','WORKING','PUBLISHED'))""",
          retryId,
          batch,
          galleryId,
          galleryId,
        )
      if (copied == 0) throw IntakeException("失败项已处理或正在重试", 409)
      enqueue(retryId)
      return
    }
    if (db.execute(
        """UPDATE NHENTAI_BATCH SET STATE='RUNNING',PAUSED=0,PHASE=NULL,ERROR=NULL,RETRY_AT=0,ATTEMPTS=0,
      EXHAUSTED=1,END_REASON='RETRY' WHERE ID=? AND STATE IN ('COMPLETED','CANCELLED')""",
        batch,
      ) != 1
    )
      throw IntakeException("没有可重试的任务", 409)
    val updated =
      db.execute(
        """UPDATE NHENTAI_ITEM SET STATE=CASE WHEN STATE='REGISTRATION_FAILED' THEN 'PUBLISHED' ELSE 'PREVIEW' END,ERROR=NULL
      WHERE BATCH_ID=? AND STATE IN ('FAILED','REGISTRATION_FAILED') AND (? IS NULL OR GALLERY_ID=?)""",
        batch,
        galleryId,
        galleryId,
      )
    if (updated == 0) throw IntakeException("没有可重试的作品", 409)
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
        .select(b.ID, b.LIBRARY_ID, b.QUERY, b.STATE, b.PAGE, b.TOTAL_PAGES, b.ERROR, retryAt, createdAt, b.SORT, b.GOAL, b.MAX_DOWNLOADS, b.DOWNLOADS, b.PAUSED, b.PHASE, b.END_REASON, b.PLAN_ID, b.OWNER_ID)
        .from(b)
        .where(filter)
        .orderBy(b.CREATED_AT.desc())
        .fetch()
    return rows.map { row ->
      val count =
        db.fetchOne(
          """SELECT count(*) AS N, sum(STATE='SKIPPED') AS SKIPPED, sum(STATE='DONE') AS DONE,
           sum(STATE IN ('FAILED','REGISTRATION_FAILED')) AS FAILED,
           sum(CASE WHEN STATE!='SKIPPED' THEN PAGES ELSE 0 END) AS PAGES, max(ERROR) AS ERROR,
           sum(OUTCOME='ADDED') AS ADDED,CAST(sum(FILE_BYTES) AS TEXT) AS BYTES,
           CAST(sum(CASE WHEN OUTCOME='ADDED' THEN FILE_BYTES ELSE 0 END) AS TEXT) AS ADDED_BYTES,
           max(CASE WHEN STATE IN ('WORKING','PUBLISHED') OR OUTCOME='VERIFYING' THEN GALLERY_ID END) AS CURRENT_ID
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
        row[b.SORT],
        row[b.GOAL],
        row[b.MAX_DOWNLOADS],
        row[b.DOWNLOADS],
        row[b.PAUSED] == 1,
        row[b.PHASE],
        row[b.END_REASON],
        count.int("ADDED"),
        count.long("BYTES"),
        count.long("ADDED_BYTES"),
        db
          .fetch(
            """SELECT coalesce(SKIP_REASON,'CANCELLED') AS REASON,count(*) AS N
        FROM NHENTAI_ITEM WHERE BATCH_ID=? AND STATE='SKIPPED' GROUP BY 1""",
            row[b.ID],
          ).associate { it.string("REASON") to it.int("N") },
        count.get("CURRENT_ID", Long::class.javaObjectType),
        row[b.PLAN_ID],
        row[b.OWNER_ID] != null,
      )
    }
  }

  fun books(batch: String): List<IntakeBook> =
    db
      .fetch(
        """SELECT i.GALLERY_ID,COALESCE(NULLIF(m.TITLE,''),i.TITLE) AS TITLE,b.ID AS BOOK_ID,i.ERROR,i.OUTCOME,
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
          it.get("OUTCOME") as String?,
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
      """SELECT 1 FROM NHENTAI_BATCH WHERE (STATE IN ('RUNNING','PREPARING') AND PAUSED=0)
         OR PHASE='VERIFYING'
         OR ((STATE='CANCELLED' OR PAUSED=1) AND EXISTS (SELECT 1 FROM NHENTAI_ITEM
         WHERE BATCH_ID=NHENTAI_BATCH.ID AND STATE IN ('WORKING','PUBLISHED') AND TARGET IS NOT NULL)) LIMIT 1""",
    ) != null

  @Transactional
  fun next(
    now: Long,
    canRequest: Boolean,
    canDownload: Boolean,
  ): IntakeWork? {
    val waiting = db.fetch("SELECT ID,OWNER_ID FROM NHENTAI_BATCH WHERE PHASE='VERIFYING' AND STATE='RUNNING' ORDER BY CREATED_AT")
    for (row in waiting) {
      val batch = row.string("ID")
      if (!inventory.verify(batch, row.string("OWNER_ID"))) continue
      db.execute("UPDATE NHENTAI_BATCH SET PHASE=NULL WHERE ID=?", batch)
      settle(batch)
      break
    }
    val row =
      db.fetchOne(
        """SELECT b.*,i.GALLERY_ID,i.STATE AS ITEM_PHASE,i.TARGET,i.CHECKSUM,i.PAGES,i.FORCE_INTAKE
         FROM NHENTAI_BATCH b LEFT JOIN NHENTAI_ITEM i ON i.BATCH_ID=b.ID AND i.STATE IN ('WORKING','PUBLISHED','PENDING')
         WHERE b.RETRY_AT<=? AND (b.PAUSED=0 OR i.TARGET IS NOT NULL) AND coalesce(b.PHASE,'')<>'VERIFYING' AND (
            ((b.STATE='PREPARING' OR (b.STATE='RUNNING' AND b.GOAL>0 AND b.EXHAUSTED=0 AND i.GALLERY_ID IS NULL)) AND ?)
            OR (b.STATE IN ('RUNNING','CANCELLED') AND i.GALLERY_ID IS NOT NULL AND (i.STATE='PUBLISHED' OR i.TARGET IS NOT NULL OR ?)))
         ORDER BY i.TARGET IS NOT NULL DESC,b.STATE='PREPARING' ASC,b.CREATED_AT,i.rowid LIMIT 1""",
        now,
        canRequest,
        canDownload,
      ) ?: return null
    // A preview has no item yet. A primitive Long converts SQL NULL to 0.
    val id = row.get("GALLERY_ID", Long::class.javaObjectType)
    val batch = row.string("ID")
    if (id != null && row.string("ITEM_PHASE") == "PENDING") {
      db.execute("UPDATE NHENTAI_ITEM SET STATE='WORKING' WHERE BATCH_ID=? AND GALLERY_ID=?", batch, id)
    }
    db.execute(
      "UPDATE NHENTAI_BATCH SET PHASE=? WHERE ID=?",
      when {
        id == null -> "SCANNING"
        row["TARGET"] != null -> "REGISTERING"
        else -> "DETAIL"
      },
      batch,
    )
    return IntakeWork(
      batch,
      row.string("LIBRARY_ID"),
      row.string("MOUNT"),
      row.string("QUERY"),
      row.string("SORT"),
      row.int("PAGE"),
      row.int("ATTEMPTS"),
      id,
      row.string("ITEM_PHASE") == "PUBLISHED",
      row.get("TARGET") as String?,
      row.get("CHECKSUM") as String?,
      row.int("PAGES"),
      row.int("FORCE_INTAKE") == 1,
      mapper.readValue(row.string("FILTERS"), IntakeFilters::class.java),
    )
  }

  fun stage(
    work: IntakeWork,
    phase: String,
  ) {
    db.execute("UPDATE NHENTAI_BATCH SET PHASE=? WHERE ID=? AND STATE='RUNNING'", phase, work.batch)
  }

  @Transactional
  fun startDownload(work: IntakeWork): Boolean {
    if (!active(work)) return false
    val updated =
      db.execute(
        """UPDATE NHENTAI_BATCH SET PHASE='DOWNLOADING',DOWNLOADS=DOWNLOADS+1
      WHERE ID=? AND STATE='RUNNING' AND PAUSED=0 AND (MAX_DOWNLOADS=0 OR DOWNLOADS<MAX_DOWNLOADS)""",
        work.batch,
      )
    if (updated == 0) {
      db.execute("UPDATE NHENTAI_BATCH SET PHASE=NULL WHERE ID=?", work.batch)
      db.execute("UPDATE NHENTAI_ITEM SET STATE='PENDING' WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE='WORKING' AND TARGET IS NULL", work.batch, work.id)
      settle(work.batch)
    }
    return updated == 1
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

  @Transactional
  fun resetTarget(work: IntakeWork) {
    db.execute(
      """UPDATE NHENTAI_ITEM SET TARGET=NULL,CHECKSUM=NULL,
         STATE=CASE WHEN (SELECT STATE FROM NHENTAI_BATCH WHERE ID=?)='CANCELLED' THEN 'SKIPPED' ELSE 'PENDING' END
         WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE='WORKING'""",
      work.batch,
      work.batch,
      work.id,
    )
    settle(work.batch)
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
    bytes: Long = 0L,
  ) {
    db.execute(
      """UPDATE NHENTAI_ITEM SET STATE=CASE WHEN ? IS NOT NULL THEN 'DONE' WHEN ? IS NULL THEN 'SKIPPED'
         WHEN STATE='PUBLISHED' THEN 'REGISTRATION_FAILED' ELSE 'FAILED' END,BOOK_ID=?,ERROR=?,SKIP_REASON=?,FILE_BYTES=?,FINISHED_AT=CURRENT_TIMESTAMP,
         OUTCOME=CASE WHEN ? IS NOT NULL AND EXISTS (SELECT 1 FROM NHENTAI_BATCH b WHERE b.ID=BATCH_ID AND b.OWNER_ID IS NOT NULL AND b.STATE='RUNNING') THEN 'VERIFYING' END
         WHERE BATCH_ID=? AND GALLERY_ID=? AND STATE IN ('WORKING','PUBLISHED')""",
      bookId,
      error,
      bookId,
      error,
      reason,
      bytes,
      bookId,
      work.batch,
      work.id,
    )
    db.execute("UPDATE NHENTAI_BATCH SET PHASE=NULL,ATTEMPTS=0,ERROR=NULL,RETRY_AT=0 WHERE ID=?", work.batch)
    settle(work.batch)
  }

  // Keep the rest of a source page as a private buffer. Reserve only the next
  // ID, so a small target never monopolizes the whole page across batches.
  private fun settle(batch: String) {
    val row = db.fetchOne("SELECT GOAL,EXHAUSTED,MAX_DOWNLOADS,DOWNLOADS,END_REASON FROM NHENTAI_BATCH WHERE ID=? AND STATE='RUNNING'", batch) ?: return
    if (db.fetchOne("SELECT 1 FROM NHENTAI_ITEM WHERE BATCH_ID=? AND OUTCOME='VERIFYING' LIMIT 1", batch) != null) {
      stageVerification(batch)
      return
    }
    val goal = row.int("GOAL")
    val added = if (goal > 0) db.fetchOne("SELECT count(*) AS N FROM NHENTAI_ITEM WHERE BATCH_ID=? AND OUTCOME='ADDED'", batch)!!.int("N") else 0
    val reason =
      when {
        row.string("END_REASON") == "RETRY" -> "RETRY"
        goal > 0 && added >= goal -> "GOAL"
        row.int("MAX_DOWNLOADS") > 0 && row.int("DOWNLOADS") >= row.int("MAX_DOWNLOADS") -> "LIMIT"
        else -> null
      }
    if (reason == "LIMIT" || reason == "GOAL") {
      db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED',SKIP_REASON=? WHERE BATCH_ID=? AND STATE IN ('PENDING','PREVIEW')", reason, batch)
    }
    if (db.fetchOne("SELECT 1 FROM NHENTAI_ITEM WHERE BATCH_ID=? AND STATE IN ('PENDING','WORKING','PUBLISHED') LIMIT 1", batch) != null) return
    if (goal > 0 && reason == null) {
      while (true) {
        val candidate = db.fetchOne("SELECT GALLERY_ID FROM NHENTAI_ITEM WHERE BATCH_ID=? AND STATE='PREVIEW' ORDER BY rowid LIMIT 1", batch) ?: break
        val id = candidate.long("GALLERY_ID")
        if (!known(id) && db.execute("UPDATE OR IGNORE NHENTAI_ITEM SET STATE='PENDING' WHERE BATCH_ID=? AND GALLERY_ID=?", batch, id) == 1) return
        db.execute("UPDATE NHENTAI_ITEM SET STATE='SKIPPED',SKIP_REASON='KNOWN' WHERE BATCH_ID=? AND GALLERY_ID=?", batch, id)
      }
      if (row.int("EXHAUSTED") == 0) return
    }
    db.execute("UPDATE NHENTAI_BATCH SET STATE='COMPLETED',PHASE=NULL,PAUSED=0,END_REASON=? WHERE ID=?", reason ?: if (goal > 0)"EXHAUSTED" else "DONE", batch)
  }

  private fun stageVerification(batch: String) {
    db.execute("UPDATE NHENTAI_BATCH SET PHASE='VERIFYING' WHERE ID=?", batch)
  }

  @Transactional
  fun failed(
    work: IntakeWork,
    failure: IntakeException,
  ) {
    if (work.id != null && work.target == null && db.fetchOne(
        "SELECT 1 FROM NHENTAI_BATCH WHERE ID=? AND MAX_DOWNLOADS>0 AND DOWNLOADS>=MAX_DOWNLOADS AND PHASE='DOWNLOADING'",
        work.batch,
      ) != null
    )
      return finish(work, error = failure.message)
    val wait = failure.status == 429 || failure.status == 401
    if (wait || (failure.status >= 500 && work.attempts < 2)) {
      val retryAt = if (wait) failure.retryAt else System.currentTimeMillis() + 30000L * (work.attempts + 1)
      db.execute(
        "UPDATE NHENTAI_BATCH SET ERROR=?,PHASE=NULL,RETRY_AT=?,ATTEMPTS=ATTEMPTS+? WHERE ID=? AND STATE IN ('RUNNING','PREPARING','CANCELLED')",
        failure.message,
        retryAt,
        if (wait) 0 else 1,
        work.batch,
      )
    } else if (work.id == null) {
      db.execute("UPDATE NHENTAI_BATCH SET STATE='PREVIEW_FAILED',PAUSED=0,PHASE=NULL,ERROR=? WHERE ID=? AND STATE IN ('PREPARING','RUNNING')", failure.message, work.batch)
    } else {
      finish(work, error = failure.message)
    }
  }

  private fun Record.string(name: String) = get(name, String::class.java).orEmpty()

  private fun Record.int(name: String) = get(name, Int::class.java) ?: 0

  private fun Record.long(name: String) = get(name, Long::class.java) ?: 0L
}
