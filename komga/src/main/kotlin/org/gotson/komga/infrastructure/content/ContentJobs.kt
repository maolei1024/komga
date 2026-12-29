package org.gotson.komga.infrastructure.content

import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.annotation.PreDestroy
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.service.DedupFilePrecheckStatus
import org.gotson.komga.domain.service.DedupPhysicalBookDeletionLifecycle
import org.gotson.komga.domain.service.DedupStrongFileIdentity
import org.jooq.DSLContext
import org.jooq.Record
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class CleanupChoice(
  val bookId: String,
  val editionId: String,
  val hash: String,
)

private val logger = KotlinLogging.logger {}

@Service
class ContentJobs(
  private val db: DSLContext,
  private val archive: ContentArchive,
  private val books: BookRepository,
  private val deletion: DedupPhysicalBookDeletionLifecycle,
) {
  @Transactional
  fun start(
    user: String,
    kind: String,
    items: List<CleanupChoice> = emptyList(),
  ): String {
    require(kind in setOf("INDEX", "REBUILD", "CLEANUP"))
    val cleanup = kind == "CLEANUP"
    require(db.fetchOne("SELECT ID FROM CONTENT_JOB WHERE STATE IN ('RUNNING','PAUSED') AND (KIND='CLEANUP')=? LIMIT 1", cleanup) == null) { "已有任务正在运行" }
    val id = UUID.randomUUID().toString()
    db.execute("INSERT INTO CONTENT_JOB(ID,KIND,USER_ID) VALUES(?,?,?)", id, kind, user)
    if (cleanup) {
      require(items.isNotEmpty() && items.size <= 10000 && items.distinctBy { it.bookId }.size == items.size)
      items.forEach { item ->
        val book = requireNotNull(books.findByIdOrNull(item.bookId))
        require(
          db.execute(
            """INSERT INTO CONTENT_JOB_ITEM(JOB_ID,BOOK_ID,EXPECTED_PATH,EXPECTED_SIZE,EXPECTED_HASH,EDITION_ID)
          SELECT ?,b.ID,?,b.FILE_SIZE,e.ARCHIVE_HASH,e.ID FROM BOOK b JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID
          JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID JOIN CONTENT_USER_STATE u ON u.WORK_ID=e.WORK_ID
          JOIN READ_PROGRESS p ON p.BOOK_ID=b.ID AND p.USER_ID=u.USER_ID
          WHERE b.ID=? AND b.DELETED_DATE IS NULL AND l.STATE='READY' AND e.ID=? AND e.ARCHIVE_HASH=? AND e.SCHEMA_VERSION=1
          AND p.COMPLETED=1 AND u.COMPLETED_AT IS NOT NULL AND u.USER_ID=?""",
            id,
            book.path
              .toAbsolutePath()
              .normalize()
              .toString(),
            item.bookId,
            item.editionId,
            item.hash,
            user,
          ) == 1,
        ) { "所选书籍已变化，请刷新" }
      }
    } else {
      db.execute(
        """INSERT INTO CONTENT_JOB_ITEM(JOB_ID,BOOK_ID)
        SELECT ?,b.ID FROM BOOK b LEFT JOIN READ_PROGRESS p ON p.BOOK_ID=b.ID AND p.USER_ID=?
         LEFT JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID
         WHERE b.DELETED_DATE IS NULL AND lower(b.URL) LIKE '%.cbz' AND (? OR coalesce(l.STATE,'')<>'READY')
         ORDER BY CASE WHEN p.COMPLETED=1 THEN 0 WHEN p.COMPLETED=0 THEN 1
         WHEN EXISTS(SELECT 1 FROM DEDUP_CLUSTER_MEMBER cm JOIN DEDUP_CLUSTER c ON c.ID=cm.CLUSTER_ID
           WHERE cm.BOOK_ID=b.ID AND cm.PRESENT=1 AND c.STATUS='UNPROCESSED') THEN 2 ELSE 3 END,b.CREATED_DATE,b.ID""",
        id,
        user,
        kind == "REBUILD",
      )
    }
    return id
  }

  @Transactional
  fun change(
    id: String,
    user: String,
    action: String,
  ) {
    val result =
      when (action) {
        "pause" -> db.execute("UPDATE CONTENT_JOB SET STATE='PAUSED' WHERE ID=? AND USER_ID=? AND KIND<>'CLEANUP' AND STATE='RUNNING'", id, user)
        "resume" -> db.execute("UPDATE CONTENT_JOB SET STATE='RUNNING' WHERE ID=? AND USER_ID=? AND KIND<>'CLEANUP' AND STATE='PAUSED'", id, user)
        "retry" -> {
          val n =
            db.execute(
              """UPDATE CONTENT_JOB SET STATE='RUNNING' WHERE ID=? AND USER_ID=? AND STATE='FAILED'
         AND NOT EXISTS (SELECT 1 FROM CONTENT_JOB_ITEM i WHERE i.JOB_ID=CONTENT_JOB.ID AND i.STATE='UNCERTAIN')
         AND NOT EXISTS (SELECT 1 FROM CONTENT_JOB j WHERE j.STATE IN ('RUNNING','PAUSED') AND (j.KIND='CLEANUP')=(CONTENT_JOB.KIND='CLEANUP'))""",
              id,
              user,
            )
          if (n == 1) db.execute("UPDATE CONTENT_JOB_ITEM SET STATE='PENDING',ERROR=NULL WHERE JOB_ID=? AND STATE='FAILED'", id)
          n
        }
        else -> 0
      }
    require(result == 1) { "任务状态已改变" }
  }

  private fun state(
    id: String,
    book: String,
    value: String,
    error: String? = null,
  ) {
    check(db.execute("UPDATE CONTENT_JOB_ITEM SET STATE=?,ERROR=? WHERE JOB_ID=? AND BOOK_ID=?", value, error, id, book) == 1)
  }

  private fun target(
    row: Record,
    user: String,
  ): Pair<Book, DedupStrongFileIdentity> {
    val book = checkNotNull(books.findByIdOrNull(row.str("BOOK_ID")))
    val expected = DedupStrongFileIdentity(row.str("EXPECTED_PATH"), row.longValue("EXPECTED_SIZE"), row.str("EXPECTED_HASH"))
    check(
      book.deletedDate == null && book.fileSize == expected.size && book.path
        .toAbsolutePath()
        .normalize()
        .toString() == expected.path,
    )
    check(!Files.isSymbolicLink(book.path) && !Files.isSymbolicLink(book.path.parent))
    check(
      db.fetchOne(
        """SELECT 1 FROM CONTENT_BOOK_LINK l JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID
       JOIN CONTENT_USER_STATE u ON u.WORK_ID=e.WORK_ID JOIN READ_PROGRESS p ON p.USER_ID=u.USER_ID AND p.BOOK_ID=l.BOOK_ID
       WHERE l.BOOK_ID=? AND l.EDITION_ID=? AND l.STATE='READY' AND e.ARCHIVE_HASH=? AND u.USER_ID=?
       AND p.COMPLETED=1 AND u.COMPLETED_AT IS NOT NULL AND e.PAGE_COUNT>0
       AND e.PAGE_COUNT=(SELECT count(*) FROM CONTENT_PAGE_FEATURE WHERE EDITION_ID=e.ID)""",
        book.id,
        row.str("EDITION_ID"),
        expected.archiveHash,
        user,
      ) != null,
    )
    return book to expected
  }

  private fun cleanup(
    id: String,
    user: String,
  ) {
    val rows = db.fetch("SELECT * FROM CONTENT_JOB_ITEM WHERE JOB_ID=? AND STATE<>'DONE' ORDER BY rowid", id)
    if (rows.any { it.str("STATE") == "FAILED" }) return
    // Only the post-unlink callback can write ABSENT. A missing path alone is
    // never enough to infer success or to approve deleting its replacement.
    for (row in rows.filter { it.str("STATE") == "ABSENT" }) {
      val book = books.findByIdOrNull(row.str("BOOK_ID"))
      if (book == null || book.deletedDate != null || (
          book.path
            .toAbsolutePath()
            .normalize()
            .toString() == row.str("EXPECTED_PATH") && deletion.confirmPathAbsentAndSoftDelete(book).databaseSoftDeleted
        )
      )
        state(id, row.str("BOOK_ID"), "DONE")
      else
        state(id, row.str("BOOK_ID"), "ABSENT", "文件已移除，待确认书库状态")
    }
    // A restart between unlink and its journal callback cannot tell whether a
    // file at the same path is the original. Require a fresh selection.
    val interrupted = rows.filter { it.str("STATE") == "DELETING" }
    for (row in interrupted) state(id, row.str("BOOK_ID"), "UNCERTAIN", "删除时中断，请刷新书库后重新选择")
    if (interrupted.isNotEmpty() || rows.any { it.str("STATE") == "UNCERTAIN" }) return
    val pending = rows.filter { it.str("STATE") == "PENDING" }
    for (row in pending) {
      try {
        val (book, expected) = target(row, user)
        check(deletion.precheck(book).status == DedupFilePrecheckStatus.AVAILABLE && Files.isWritable(book.path.parent))
        check(deletion.captureStrongIdentity(book).matches(expected))
      } catch (e: Exception) {
        state(id, row.str("BOOK_ID"), "FAILED", "删除前校验失败，请刷新文件和阅读状态")
        return
      }
    }
    for (row in pending) {
      val bookId = row.str("BOOK_ID")
      try {
        val (book, expected) = target(row, user)
        state(id, bookId, "DELETING")
        val result = deletion.deleteVerifiedBook(book, expected) { state(id, bookId, "ABSENT") }
        if (result.databaseSoftDeleted)
          state(id, bookId, "DONE")
        else if (result.pathAbsent)
          state(id, bookId, "ABSENT", "已删除，书库状态待同步")
        else
          state(id, bookId, "FAILED", result.code.name)
      } catch (e: Exception) {
        db.execute("UPDATE CONTENT_JOB_ITEM SET STATE='UNCERTAIN',ERROR='删除时中断，请刷新书库后重新选择' WHERE JOB_ID=? AND BOOK_ID=? AND STATE='DELETING'", id, bookId)
        db.execute("UPDATE CONTENT_JOB_ITEM SET STATE='FAILED',ERROR='文件或阅读状态有变化' WHERE JOB_ID=? AND BOOK_ID=? AND STATE='PENDING'", id, bookId)
      }
    }
  }

  private fun process(
    bookId: String,
    job: String?,
    rebuild: Boolean = false,
  ) {
    try {
      val book = books.findByIdOrNull(bookId)
      if (book != null && book.deletedDate == null) archive.index(book, refresh = rebuild)
      if (job != null) state(job, bookId, "DONE")
    } catch (e: Exception) {
      val reason = "生成失败 · " + e.javaClass.simpleName
      logger.warn { "Content index failed for " + bookId + ": " + e.javaClass.simpleName }
      db.execute(
        """UPDATE CONTENT_BOOK_LINK SET ERROR=?,ATTEMPTS=ATTEMPTS+1,
        STATE=CASE WHEN ATTEMPTS>=2 OR ? THEN 'FAILED' ELSE 'PENDING' END WHERE BOOK_ID=?""",
        reason,
        job != null,
        bookId,
      )
      if (job != null) state(job, bookId, "FAILED", reason)
    }
  }

  fun tick() {
    val job = db.fetchOne("SELECT * FROM CONTENT_JOB WHERE STATE='RUNNING' ORDER BY KIND='CLEANUP' DESC,rowid LIMIT 1")
    if (job?.str("KIND") != "CLEANUP") {
      val automatic =
        db.fetchOne(
          """SELECT l.BOOK_ID FROM CONTENT_BOOK_LINK l JOIN BOOK b ON b.ID=l.BOOK_ID
        LEFT JOIN MEDIA m ON m.BOOK_ID=b.ID WHERE l.STATE='PENDING' AND b.DELETED_DATE IS NULL
          AND (m.STATUS IN ('READY','ERROR','UNSUPPORTED') OR b.CREATED_DATE<datetime('now','-5 minutes'))
          ORDER BY l.ATTEMPTS,l.rowid LIMIT 1""",
        )
      if (automatic != null) {
        process(automatic.str("BOOK_ID"), null)
        return
      }
    }
    if (job == null) return
    val id = job.str("ID")
    if (job.str("KIND") == "CLEANUP") {
      synchronized(archive) { cleanup(id, job.str("USER_ID")) }
    } else {
      val items = db.fetch("SELECT BOOK_ID FROM CONTENT_JOB_ITEM WHERE JOB_ID=? AND STATE='PENDING' ORDER BY rowid LIMIT 50", id)
      for (item in items) {
        if (db.fetchOne("SELECT 1 FROM CONTENT_JOB WHERE ID=? AND STATE='RUNNING'", id) == null) return
        if (db.fetchOne("SELECT 1 FROM NHENTAI_ITEM WHERE STATE IN ('WORKING','PUBLISHED') LIMIT 1") != null) return
        process(item.str("BOOK_ID"), id, job.str("KIND") == "REBUILD")
      }
      if (items.size == 50) return
    }
    db.execute(
      """UPDATE CONTENT_JOB SET STATE=CASE WHEN EXISTS (SELECT 1 FROM CONTENT_JOB_ITEM WHERE JOB_ID=? AND STATE<>'DONE')
        THEN 'FAILED' ELSE 'DONE' END WHERE ID=? AND STATE='RUNNING'""",
      id,
      id,
    )
  }
}

@Component
@Profile("!test")
class ContentWorker(
  private val jobs: ContentJobs,
  private val automation: ContentAutomation,
) {
  private val executor =
    Executors.newSingleThreadScheduledExecutor {
      Thread(it, "content-index").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
      }
    }

  @EventListener(ApplicationReadyEvent::class)
  fun start() {
    executor.scheduleWithFixedDelay({
      try {
        jobs.tick()
        automation.tick()
      } catch (e: Exception) {
        logger.warn { "Content queue unavailable: " + e.javaClass.simpleName }
      }
    }, 3, 2, TimeUnit.SECONDS)
  }

  @PreDestroy
  fun stop() {
    executor.shutdownNow()
  }
}
