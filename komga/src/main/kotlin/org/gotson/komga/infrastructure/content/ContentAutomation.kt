package org.gotson.komga.infrastructure.content

import org.gotson.komga.infrastructure.nhentai.NhentaiSettings
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

data class AutomationSettings(
  val libraryId: String,
  val enabled: Boolean = false,
  val physical: Boolean = false,
)

@Service
class ContentAutomation(
  private val db: DSLContext,
  private val tx: TransactionTemplate,
  private val settings: NhentaiSettings,
  private val policy: ContentPolicy,
  private val journal: ContentJournal,
  private val removal: ContentRemoval,
) {
  private fun config() = db.fetchOne("SELECT USER_ID,LIBRARY_ID,MOUNT,ENABLED,PHYSICAL,DIRTY,CAST(LAST_CHECK AS TEXT) AS LAST_CHECK FROM CONTENT_AUTOMATION WHERE ID=1")

  fun settings(): AutomationSettings {
    val row = config() ?: return AutomationSettings(settings.read().libraryId)
    return AutomationSettings(row.str("LIBRARY_ID"), row.num("ENABLED") == 1, row.num("PHYSICAL") == 1)
  }

  fun configured() = config() != null

  fun configure(
    user: String,
    value: AutomationSettings,
  ) {
    val mount = if (value.enabled) settings.mount(settings.library(value.libraryId)) else ""
    tx.executeWithoutResult {
      val old = config()
      require(old == null || old.str("LIBRARY_ID") == value.libraryId)
      check(db.fetchOne("SELECT 1 FROM DEDUP_RESOLUTION WHERE STATE='PROCESSING' LIMIT 1") == null)
      db.execute("UPDATE DEDUP_LIBRARY_SETTINGS SET ENABLED=0,PAUSED=1,AUTO_RESOLVE_SUGGESTIONS=0 WHERE LIBRARY_ID=?", value.libraryId)
      db.execute(
        """INSERT INTO CONTENT_AUTOMATION(ID,USER_ID,LIBRARY_ID,MOUNT,ENABLED,PHYSICAL,DIRTY,LAST_CHECK)
       VALUES(1,?,?,?,?,?,1,?) ON CONFLICT(ID) DO UPDATE SET USER_ID=excluded.USER_ID, MOUNT=excluded.MOUNT,
       ENABLED=excluded.ENABLED,PHYSICAL=excluded.PHYSICAL,DIRTY=1""",
        user,
        value.libraryId,
        mount,
        value.enabled,
        value.enabled && value.physical,
        System.currentTimeMillis(),
      )
      if (!value.enabled || !value.physical) {
        db.execute("UPDATE CONTENT_ACTION SET STATE='FILTERED',UPDATED_AT=CURRENT_TIMESTAMP WHERE STATE='QUEUED'")
        settle()
      }
    }
  }

  private fun choices(
    user: String,
    library: String,
  ) = policy
    .evaluate(user)
    .filtered.values
    .filter { it.candidate.library == library }

  fun preview(
    user: String,
    library: String,
  ): Map<String, Any> {
    val all = choices(user, library)
    val candidates = all.filter { it.deletable(library) }
    return mapOf(
      "filtered" to all.size,
      "candidates" to candidates.size,
      "bytes" to candidates.sumOf { it.candidate.size },
      "items" to
        candidates.map { choice ->
          mapOf(
            "bookId" to choice.candidate.book,
            "targetBook" to choice.target.book,
            "galleryId" to choice.candidate.source,
            "targetGalleryId" to choice.target.source,
            "matched" to choice.evidence.matched,
            "pages" to choice.evidence.pages,
            "targetPages" to choice.evidence.targetPages,
            "exact" to choice.evidence.exact,
            "bytes" to choice.candidate.size,
          )
        },
    )
  }

  fun run(
    user: String,
    library: String,
    activate: Boolean = false,
  ): String =
    tx.execute {
      if (activate) configure(user, AutomationSettings(library, true, true))
      val config = checkNotNull(config())
      check(config.num("ENABLED") == 1 && user == config.str("USER_ID") && library == config.str("LIBRARY_ID"))
      check(db.fetchOne("SELECT 1 FROM CONTENT_RUN WHERE STATE='RUNNING' LIMIT 1") == null)
      val id = UUID.randomUUID().toString()
      db.execute("UPDATE CONTENT_AUTOMATION SET DIRTY=0,LAST_CHECK=? WHERE ID=1", System.currentTimeMillis())
      val all = choices(user, library)
      val eligible = all.filter { it.deletable(library) }
      val deletes = if (config.num("PHYSICAL") == 1) eligible.mapTo(hashSetOf()) { it.candidate.book } else emptySet()
      check(eligible.none { it.target.book in deletes })
      db.execute(
        """INSERT INTO CONTENT_RUN(ID,USER_ID,LIBRARY_ID,STATE,FILTERED,CANDIDATES,BYTES)
         VALUES(?,?,?,'RUNNING',?,?,?)""",
        id,
        user,
        library,
        all.size,
        eligible.size,
        eligible.sumOf { it.candidate.size },
      )
      journal.record(id, all, deletes)
      settle()
      id
    }!!

  fun status(id: String) =
    db
      .fetchOne(
        """SELECT r.ID AS id,r.STATE AS state,strftime('%Y-%m-%dT%H:%M:%SZ',r.CREATED_AT) AS createdAt,r.FILTERED AS filtered,
    r.CANDIDATES AS candidates,CAST(r.BYTES AS TEXT) AS bytes,coalesce(sum(a.STATE IN ('QUEUED','DELETING')),0) AS pending,
    coalesce(sum(a.STATE='DELETED'),0) AS deleted,
    CAST(sum(CASE WHEN a.STATE='DELETED' THEN a.BYTES ELSE 0 END) AS TEXT) AS freed,
    coalesce(sum(a.STATE IN ('ABSENT','ERROR','UNCERTAIN')),0) AS errors
    FROM CONTENT_RUN r LEFT JOIN CONTENT_ACTION a ON a.RUN_ID=r.ID WHERE r.ID=? GROUP BY r.ID""",
        id,
      )?.withLongs("bytes", "freed")

  fun retry(
    user: String,
    id: String,
  ): String =
    tx.execute {
      val config = checkNotNull(config())
      check(config.num("PHYSICAL") == 1)
      journal.state(id, "ERROR", "RELEASED")
      run(user, config.str("LIBRARY_ID"))
    }!!

  private fun settle() {
    db.execute(
      """UPDATE CONTENT_RUN SET STATE=CASE WHEN EXISTS(
      SELECT 1 FROM CONTENT_ACTION a WHERE a.RUN_ID=CONTENT_RUN.ID AND STATE IN ('ERROR','ABSENT','UNCERTAIN')) THEN 'ERROR' ELSE 'DONE' END
      WHERE STATE='RUNNING' AND NOT EXISTS(SELECT 1 FROM CONTENT_ACTION a WHERE a.RUN_ID=CONTENT_RUN.ID AND STATE IN ('QUEUED','DELETING'))""",
    )
  }

  private fun busy() =
    db.fetchOne(
      """SELECT 1 FROM CONTENT_JOB WHERE STATE='RUNNING'
     UNION ALL SELECT 1 FROM NHENTAI_ITEM WHERE STATE IN ('WORKING','PUBLISHED')
     UNION ALL SELECT 1 FROM NHENTAI_ITEM WHERE OUTCOME='VERIFYING' LIMIT 1""",
    ) != null

  // Called on the content worker, serialized with indexing and explicit read cleanup.
  fun tick() {
    val cfg = config() ?: return
    if (cfg.num("ENABLED") != 1 || busy()) return
    val sweep = cfg.num("DIRTY") == 1 || System.currentTimeMillis() - cfg.longValue("LAST_CHECK") >= 300000L
    if (db.fetchOne("SELECT 1 FROM CONTENT_ACTION WHERE STATE IN ('ABSENT','DELETING') LIMIT 1") != null) removal.recover(cfg)
    if (db.fetchOne("SELECT 1 FROM CONTENT_ACTION WHERE STATE='QUEUED' LIMIT 1") == null) {
      // No idle write transactions. A worker restart can leave only the final run state to reconcile.
      if (!sweep) return
      settle()
      run(cfg.str("USER_ID"), cfg.str("LIBRARY_ID"))
    }
    if (cfg.num("PHYSICAL") != 1) return
    val batch = db.fetch("$ACTION_SELECT WHERE STATE='QUEUED' ORDER BY rowid LIMIT 8")
    for (row in batch) {
      if (Thread.currentThread().isInterrupted || busy() || !removal.process(cfg, row)) break
    }
    if (batch.isNotEmpty()) settle()
  }
}
