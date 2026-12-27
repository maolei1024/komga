package org.gotson.komga.infrastructure.content

import org.gotson.komga.interfaces.api.rest.dto.GorsePreference
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class ContentMemory(
  private val db: DSLContext,
) {
  @Transactional
  fun preference(
    user: String,
    series: String,
    value: GorsePreference,
  ) {
    db.execute(
      """INSERT INTO CONTENT_USER_STATE(USER_ID,WORK_ID,PREFERENCE)
      SELECT DISTINCT ?,e.WORK_ID,? FROM BOOK b JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID
      JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID WHERE b.SERIES_ID=? AND b.DELETED_DATE IS NULL
      ON CONFLICT(USER_ID,WORK_ID) DO UPDATE SET PREFERENCE=excluded.PREFERENCE""",
      user,
      value.name,
      series,
    )
  }

  fun read(
    user: String,
    work: String,
    completed: Boolean,
  ) {
    check(
      db.execute(
        """INSERT INTO CONTENT_USER_STATE(USER_ID,WORK_ID,COMPLETED_AT)
     SELECT ?,ID,CASE WHEN ? THEN CURRENT_TIMESTAMP END FROM CONTENT_WORK WHERE ID=?
     ON CONFLICT(USER_ID,WORK_ID) DO UPDATE SET COMPLETED_AT=excluded.COMPLETED_AT""",
        user,
        completed,
        work,
      ) == 1,
    )
  }

  // Only fully equivalent editions share a work. Coverage is directional, never
  // a connected component: a hidden anthology cannot hide a third, unrelated book.
  @Transactional
  fun merge(
    edition: String,
    target: String,
    automatic: Boolean = false,
  ) {
    val old = work(edition)
    val existing = work(target)
    if (old == existing) return
    // An identical third upload must not reverse a correction between two
    // earlier versions. Only the operator can override an explicit decision.
    if (automatic && db.fetchOne(
        """SELECT 1 FROM CONTENT_RELATION r JOIN CONTENT_EDITION a ON a.ID=r.LEFT_ID
         JOIN CONTENT_EDITION b ON b.ID=r.RIGHT_ID WHERE r.DECISION IN ('DISTINCT','PARTIAL','PRESERVE')
         AND ((a.WORK_ID=? AND b.WORK_ID=?) OR (a.WORK_ID=? AND b.WORK_ID=?)) LIMIT 1""",
        old,
        existing,
        existing,
        old,
      ) != null
    )
      return
    db.execute(
      """INSERT INTO CONTENT_USER_STATE(USER_ID,WORK_ID,COMPLETED_AT,PREFERENCE)
      SELECT USER_ID,?,COMPLETED_AT,PREFERENCE FROM CONTENT_USER_STATE WHERE WORK_ID=?
      ON CONFLICT(USER_ID,WORK_ID) DO UPDATE SET
        COMPLETED_AT=coalesce(CONTENT_USER_STATE.COMPLETED_AT,excluded.COMPLETED_AT),
        PREFERENCE=CASE WHEN CONTENT_USER_STATE.PREFERENCE='NONE' THEN excluded.PREFERENCE ELSE CONTENT_USER_STATE.PREFERENCE END""",
      existing,
      old,
    )
    db.execute("UPDATE CONTENT_EDITION SET WORK_ID=? WHERE WORK_ID=?", existing, old)
    db.execute("DELETE FROM CONTENT_USER_STATE WHERE WORK_ID=?", old)
    db.execute("DELETE FROM CONTENT_WORK WHERE ID=?", old)
  }

  private fun work(edition: String) = checkNotNull(db.fetchOne("SELECT WORK_ID FROM CONTENT_EDITION WHERE ID=?", edition)).str("WORK_ID")

  @Transactional
  fun decide(
    first: String,
    second: String,
    decision: String,
    actor: String,
  ) {
    require(decision in setOf("SAME", "DISTINCT", "PARTIAL", "BOTH") && first != second)
    val (a, b) = listOf(first, second).sorted()
    val one = work(a)
    val two = work(b)
    if (decision == "SAME" || decision == "BOTH") {
      // Prefer the original owner of a reading record. If the decision
      // is corrected later its history stays attached to that edition.
      if (db.fetchOne("SELECT 1 FROM CONTENT_USER_STATE WHERE WORK_ID=? AND COMPLETED_AT IS NOT NULL LIMIT 1", two) != null)
        merge(a, b)
      else
        merge(b, a)
    } else if (one == two) {
      val newWork = UUID.randomUUID().toString()
      db.execute("INSERT INTO CONTENT_WORK(ID) VALUES(?)", newWork)
      val separate = if (one == b) a else b
      db.execute("UPDATE CONTENT_EDITION SET WORK_ID=? WHERE ID=?", newWork, separate)
      db.execute(
        """INSERT INTO CONTENT_USER_STATE(USER_ID,WORK_ID,COMPLETED_AT)
        SELECT p.USER_ID,?,max(coalesce(p.READ_DATE,CURRENT_TIMESTAMP)) FROM CONTENT_BOOK_LINK l
        JOIN READ_PROGRESS p ON p.BOOK_ID=l.BOOK_ID WHERE l.EDITION_ID=? AND p.COMPLETED=1 GROUP BY p.USER_ID""",
        newWork,
        separate,
      )
    }
    db.execute(
      """INSERT INTO CONTENT_RELATION(LEFT_ID,RIGHT_ID,LEFT_PAGES,RIGHT_PAGES,MATCHED,EVIDENCE,DECISION)
      VALUES(?,?,0,0,0,'{}',?) ON CONFLICT(LEFT_ID,RIGHT_ID) DO UPDATE SET DECISION=excluded.DECISION""",
      a,
      b,
      decision,
    )
    if (decision != "SAME") {
      // The physical review process consults this table when revalidating
      // a submitted cluster. Never replace its previous resolution audit.
      db.execute(
        """INSERT OR IGNORE INTO DEDUP_PAIR_DECISION(BOOK_LOW_ID,BOOK_HIGH_ID,DECISION,ACTOR_ID)
        SELECT min(l.BOOK_ID,r.BOOK_ID),max(l.BOOK_ID,r.BOOK_ID),'KEEP_BOTH',?
        FROM CONTENT_BOOK_LINK l,CONTENT_BOOK_LINK r WHERE l.EDITION_ID=? AND r.EDITION_ID=?""",
        actor,
        a,
        b,
      )
    } else {
      db.execute(
        """DELETE FROM DEDUP_PAIR_DECISION WHERE RESOLUTION_ID IS NULL AND (BOOK_LOW_ID,BOOK_HIGH_ID) IN
        (SELECT min(l.BOOK_ID,r.BOOK_ID),max(l.BOOK_ID,r.BOOK_ID)
        FROM CONTENT_BOOK_LINK l,CONTENT_BOOK_LINK r WHERE l.EDITION_ID=? AND r.EDITION_ID=?)""",
        a,
        b,
      )
    }
    if (decision == "DISTINCT" || decision == "PARTIAL") {
      db.execute("UPDATE CONTENT_MATCH_DECISION SET REVOKED=1 WHERE (EDITION_ID=? AND TARGET_ID=?) OR (EDITION_ID=? AND TARGET_ID=?)", a, b, b, a)
    }
  }

  private data class Copy(
    val series: String,
    val edition: String,
    val work: String,
    val hidden: Boolean,
    val pending: Boolean,
  )

  fun excludedSeries(user: String): Set<String> {
    val copies =
      db
        .fetch(
          """SELECT b.SERIES_ID,b.ID,e.ID AS EDITION,e.WORK_ID,
        u.COMPLETED_AT IS NOT NULL OR coalesce(u.PREFERENCE,'')='DISLIKE' AS HIDDEN,l.STATE
      FROM BOOK b LEFT JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID LEFT JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID
      LEFT JOIN CONTENT_USER_STATE u ON u.WORK_ID=e.WORK_ID AND u.USER_ID=?
      LEFT JOIN READ_PROGRESS p ON p.BOOK_ID=b.ID AND p.USER_ID=?
      WHERE b.DELETED_DATE IS NULL ORDER BY CASE WHEN p.COMPLETED=0 THEN 0 ELSE 1 END,b.CREATED_DATE,b.ID""",
          user,
          user,
        ).map { Copy(it.str("SERIES_ID"), it.str("EDITION"), it.str("WORK_ID"), it.num("HIDDEN") == 1, it.str("STATE") == "PENDING") }
    val seen =
      db
        .fetch(
          """SELECT e.ID FROM CONTENT_USER_STATE u JOIN CONTENT_EDITION e ON e.WORK_ID=u.WORK_ID
      WHERE u.USER_ID=? AND (u.COMPLETED_AT IS NOT NULL OR u.PREFERENCE='DISLIKE')""",
          user,
        ).mapTo(hashSetOf()) { it.str("ID") }
    val covered = mutableMapOf<String, MutableSet<String>>()
    db
      .fetch(
        """SELECT LEFT_ID,RIGHT_ID,LEFT_PAGES,RIGHT_PAGES,MATCHED FROM CONTENT_RELATION
      WHERE DECISION='AUTO' AND (2*MATCHED>LEFT_PAGES OR 2*MATCHED>RIGHT_PAGES)""",
      ).forEach {
        val left = it.str("LEFT_ID")
        val right = it.str("RIGHT_ID")
        if (it.num("MATCHED") * 2 > it.num("LEFT_PAGES")) covered.getOrPut(left) { hashSetOf() }.add(right)
        if (it.num("MATCHED") * 2 > it.num("RIGHT_PAGES")) covered.getOrPut(right) { hashSetOf() }.add(left)
      }
    val series = mutableSetOf<String>()
    val works = mutableSetOf<String>()
    for (copy in copies) {
      if (copy.hidden || copy.pending || covered[copy.edition]?.any { it in seen } == true) continue
      if (copy.work.isNotEmpty() && !works.add(copy.work)) continue
      series.add(copy.series)
      seen.add(copy.edition)
    }
    return copies.mapTo(hashSetOf()) { it.series } - series
  }
}
