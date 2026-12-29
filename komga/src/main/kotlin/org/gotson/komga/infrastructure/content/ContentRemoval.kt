package org.gotson.komga.infrastructure.content

import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.service.DedupFilePrecheckStatus
import org.gotson.komga.domain.service.DedupPhysicalBookDeletionLifecycle
import org.gotson.komga.domain.service.DedupStrongFileIdentity
import org.gotson.komga.infrastructure.nhentai.NhentaiSettings
import org.jooq.DSLContext
import org.jooq.Record
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path

@Service
class ContentRemoval(
  private val db: DSLContext,
  private val tx: TransactionTemplate,
  private val archive: ContentArchive,
  private val policy: ContentPolicy,
  private val journal: ContentJournal,
  private val matcher: ContentMatcher,
  private val settings: NhentaiSettings,
  private val books: BookRepository,
  private val deletion: DedupPhysicalBookDeletionLifecycle,
) {
  private fun root(cfg: Record): Path {
    val library = settings.library(cfg.str("LIBRARY_ID"))
    check(settings.mount(library) == cfg.str("MOUNT"))
    return library.path.toRealPath()
  }

  private fun file(
    r: Record,
    root: Path,
    keeper: Boolean,
  ): Pair<Book, DedupStrongFileIdentity> {
    val prefix = if (keeper) "TARGET_" else ""
    val book = checkNotNull(books.findByIdOrNull(r.str(if (keeper) "TARGET_BOOK" else "BOOK_ID")))
    val path = book.path.toAbsolutePath().normalize()
    check(book.deletedDate == null && book.url.toString() == r.str(prefix + "URL"))
    check(path.startsWith(root) && path.toRealPath() == path && !Files.isSymbolicLink(path) && Files.isReadable(path))
    check(book.fileSize > 0 && book.fileSize == r.longValue(prefix + "BYTES"))
    return book to DedupStrongFileIdentity(path.toString(), book.fileSize, r.str(prefix + "HASH"))
  }

  private fun verifiedPages(copy: EditionCopy): List<DedupPageFeature> {
    val record =
      checkNotNull(
        db.fetchOne(
          """SELECT e.PAGE_COUNT FROM CONTENT_BOOK_LINK l JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID
       JOIN MEDIA m ON m.BOOK_ID=l.BOOK_ID
       WHERE l.BOOK_ID=? AND l.EDITION_ID=? AND l.STATE='READY' AND l.REVISION=? AND e.SCHEMA_VERSION=1
       AND e.ARCHIVE_HASH=? AND m.STATUS='READY' AND m.PAGE_COUNT=e.PAGE_COUNT""",
          copy.book,
          copy.id,
          copy.revision,
          copy.hash,
        ),
      )
    val pages = archive.pages(copy.id)
    check(
      pages.isNotEmpty() && pages.size == record.num("PAGE_COUNT") &&
        pages.withIndex().all { (i, p) ->
          p.pageNumber == i + 1 && !p.exactHash.isNullOrEmpty() && p.perceptualHash?.size == 32
        },
    )
    return pages
  }

  // Re-evaluate the whole selection after both remote reads. A new better keeper, a pin,
  // or an in-progress read must invalidate the journal entry before the unlink.
  private fun claim(
    cfg: Record,
    row: Record,
  ) {
    tx.executeWithoutResult {
      val library = cfg.str("LIBRARY_ID")
      check(
        db.fetchOne(
          """SELECT 1 FROM CONTENT_AUTOMATION WHERE ID=1 AND ENABLED=1 AND PHYSICAL=1 AND LIBRARY_ID=? AND USER_ID=? AND MOUNT=?""",
          library,
          cfg.str("USER_ID"),
          cfg.str("MOUNT"),
        ) != null,
      )
      val choice = checkNotNull(policy.evaluate(cfg.str("USER_ID")).filtered[row.str("EDITION_ID")])
      check(choice.deletable(library) && journal.same(row, choice))
      check(
        db.fetchOne(
          """SELECT 1 FROM CONTENT_ACTION WHERE BOOK_ID IN (?,?) AND STATE IN ('QUEUED','DELETING','ABSENT','UNCERTAIN') AND ID<>?
        UNION ALL SELECT 1 FROM READ_PROGRESS WHERE BOOK_ID=?
        UNION ALL SELECT 1 FROM CONTENT_EDITION e JOIN CONTENT_USER_STATE u ON e.WORK_ID=u.WORK_ID
         WHERE e.ID=? AND (u.PREFERENCE='LIKE' OR u.COMPLETED_AT IS NOT NULL)
        UNION ALL SELECT 1 FROM CONTENT_JOB_ITEM i JOIN CONTENT_JOB j ON j.ID=i.JOB_ID
         WHERE j.KIND='CLEANUP' AND j.STATE='RUNNING' AND i.BOOK_ID IN (?,?) LIMIT 1""",
          choice.candidate.book,
          choice.target.book,
          row.str("ID"),
          choice.candidate.book,
          choice.candidate.id,
          choice.candidate.book,
          choice.target.book,
        ) == null,
      )
      val a = verifiedPages(choice.candidate)
      val b = verifiedPages(choice.target)
      val match = Overlap.from(matcher.compare(a, b, matcher.ads(), matcher.frequent(a)), choice.evidence.sameFile)
      check(match.full && match == choice.evidence)
      journal.state(row.str("ID"), "QUEUED", "DELETING")
    }
  }

  private fun pause(reason: String) {
    db.execute("UPDATE CONTENT_AUTOMATION SET PHYSICAL=0 WHERE ID=1")
    db.execute("UPDATE CONTENT_ACTION SET STATE='ERROR',ERROR=?,UPDATED_AT=CURRENT_TIMESTAMP WHERE STATE='QUEUED'", reason)
  }

  fun process(
    cfg: Record,
    row: Record,
  ): Boolean =
    synchronized(archive) {
      val id = row.str("ID")
      if (db.fetchOne("SELECT 1 FROM CONTENT_ACTION WHERE ID=? AND STATE='QUEUED'", id) == null) return true
      val root =
        runCatching { root(cfg) }.getOrElse {
          pause("挂载不可用，物理清理已暂停")
          return false
        }
      try {
        val (candidate, expected) = file(row, root, false)
        val (keeper, identity) = file(row, root, true)
        check(!Files.isSameFile(candidate.path, keeper.path))
        check(deletion.precheck(candidate).status == DedupFilePrecheckStatus.AVAILABLE && Files.isWritable(candidate.path.parent))
        check(deletion.captureStrongIdentity(keeper).matches(identity))
        val result =
          deletion.deleteGuardedBook(candidate, expected, {
            check(root(cfg) == root && keeper.path.toRealPath() == keeper.path && Files.isReadable(keeper.path) && Files.size(keeper.path) == identity.size)
            check(candidate.path.toRealPath() == candidate.path)
            claim(cfg, row)
          }) { journal.state(id, "DELETING", "ABSENT") }
        when {
          result.databaseSoftDeleted -> journal.state(id, "ABSENT", "DELETED")
          result.pathAbsent -> db.execute("UPDATE CONTENT_ACTION SET ERROR='文件已移除，等待同步书库' WHERE ID=?", id)
          else -> db.execute("UPDATE CONTENT_ACTION SET STATE='ERROR',ERROR=?,UPDATED_AT=CURRENT_TIMESTAMP WHERE ID=? AND STATE IN ('DELETING','QUEUED')", result.code.name, id)
        }
      } catch (e: Exception) {
        db.execute(
          """UPDATE CONTENT_ACTION SET STATE='ERROR',ERROR='文件、阅读状态或匹配依据变化，未删除',UPDATED_AT=CURRENT_TIMESTAMP
        WHERE ID=? AND STATE='QUEUED'""",
          id,
        )
        db.execute("UPDATE CONTENT_ACTION SET STATE='UNCERTAIN',ERROR='删除中断，需核对文件' WHERE ID=? AND STATE='DELETING'", id)
        if (runCatching { root(cfg) }.isFailure) {
          pause("挂载不可用，物理清理已暂停")
          return false
        }
      }
      true
    }

  fun recover(cfg: Record) =
    synchronized(archive) {
      db.execute("UPDATE CONTENT_ACTION SET STATE='UNCERTAIN',ERROR='删除中断，需核对文件' WHERE STATE='DELETING'")
      // Only the post-unlink callback can write ABSENT. Never unlink during recovery.
      for (row in db.fetch("SELECT * FROM CONTENT_ACTION WHERE STATE='ABSENT'")) {
        val book = books.findByIdOrNull(row.str("BOOK_ID"))
        if (book == null || book.deletedDate != null ||
          (
            book.url.toString() == row.str("URL") && book.path.startsWith(root(cfg)) &&
              db.fetchOne("SELECT 1 FROM CONTENT_BOOK_LINK WHERE BOOK_ID=? AND EDITION_ID=? AND REVISION=?", book.id, row.str("EDITION_ID"), row.num("REVISION")) != null &&
              deletion.confirmPathAbsentAndSoftDelete(book).databaseSoftDeleted
          )
        )
          journal.state(row.str("ID"), "ABSENT", "DELETED")
      }
    }
}
