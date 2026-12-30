package org.gotson.komga.infrastructure.nhentai

import com.fasterxml.jackson.databind.ObjectMapper
import org.gotson.komga.infrastructure.content.ContentPolicy
import org.gotson.komga.infrastructure.content.longValue
import org.gotson.komga.infrastructure.content.num
import org.gotson.komga.infrastructure.content.str
import org.gotson.komga.language.toUTC
import org.jooq.DSLContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

data class IntakeFilters(
  val minPages: Int = 0,
  val maxPages: Int = 0,
  val minFavorites: Int = 0,
  val chineseOnly: Boolean = false,
  val excludeTags: String = "",
) {
  fun validate() {
    if (minPages !in 0..10000 || maxPages !in 0..10000 || (maxPages > 0 && maxPages < minPages) || minFavorites < 0 || excludeTags.length > 500) {
      throw IntakeException("请检查页数范围、收藏数和排除标签")
    }
  }

  fun rejected(gallery: Gallery): Boolean {
    if (gallery.pages < minPages || (maxPages > 0 && gallery.pages > maxPages) || gallery.favorites < minFavorites) return true
    if (chineseOnly && gallery.tags.none { it.type == "language" && it.raw.equals("chinese", true) }) return true
    if (excludeTags.isBlank()) return false
    val excluded =
      excludeTags
        .split(',', '，')
        .map { it.trim().lowercase() }
        .filter(String::isNotEmpty)
        .toSet()
    return gallery.tagCount == null || gallery.tags.any { it.type == "tag" && (it.raw.lowercase() in excluded || it.label.lowercase() in excluded) }
  }
}

data class IntakePlan(
  val name: String,
  val query: String,
  val sort: String = "date",
  val goal: Int = 25,
  val maxDownloads: Int = 0,
  val filters: IntakeFilters = IntakeFilters(),
  val id: String? = null,
  val lastRun: Long? = null,
  val lastAdded: Int? = null,
) {
  fun validate() {
    if (query.isBlank() || query.length > 500 || sort !in setOf("popular", "date")) throw IntakeException("请检查搜索条件")
    if (goal !in 1..10000 || maxDownloads !in 0..100000 || (maxDownloads > 0 && maxDownloads < goal)) {
      throw IntakeException("目标须为 1 至 10,000 本，下载次数上限应留空或不小于目标")
    }
    filters.validate()
  }
}

@Service
class NhentaiPlans(
  private val db: DSLContext,
  private val mapper: ObjectMapper,
) {
  fun list(
    user: String,
    library: String,
  ) = db
    .fetch(
      """SELECT p.*,CAST(b.CREATED_AT AS TEXT) AS LAST_RUN,
    (SELECT count(*) FROM NHENTAI_ITEM i WHERE i.BATCH_ID=b.ID AND i.OUTCOME='ADDED') AS ADDED
    FROM NHENTAI_PLAN p LEFT JOIN NHENTAI_BATCH b ON b.ID=(
      SELECT ID FROM NHENTAI_BATCH WHERE PLAN_ID=p.ID AND OWNER_ID=p.OWNER_ID ORDER BY CREATED_AT DESC,rowid DESC LIMIT 1)
    WHERE p.OWNER_ID=? AND p.LIBRARY_ID=? ORDER BY p.UPDATED_AT DESC,p.rowid DESC""",
      user,
      library,
    ).map { row ->
      IntakePlan(
        row.str("NAME"),
        row.str("QUERY"),
        row.str("SORT"),
        row.num("GOAL"),
        row.num("MAX_DOWNLOADS"),
        mapper.readValue(row.str("FILTERS"), IntakeFilters::class.java),
        row.str("ID"),
        row.get("LAST_RUN", Long::class.javaObjectType),
        if (row["LAST_RUN"] == null) null else row.num("ADDED"),
      )
    }

  @Transactional
  fun save(
    user: String,
    library: String,
    plan: IntakePlan,
  ): String {
    plan.validate()
    if (plan.name.isBlank() || plan.name.length > 64) throw IntakeException("方案名须为 1 至 64 个字符")
    val id = plan.id ?: UUID.randomUUID().toString()
    val values = arrayOf(plan.name.trim(), plan.query.trim(), plan.sort, mapper.writeValueAsString(plan.filters), plan.goal, plan.maxDownloads, id, user, library)
    val sql =
      if (plan.id == null) {
        "INSERT INTO NHENTAI_PLAN(NAME,QUERY,SORT,FILTERS,GOAL,MAX_DOWNLOADS,ID,OWNER_ID,LIBRARY_ID) VALUES(?,?,?,?,?,?,?,?,?)"
      } else {
        "UPDATE NHENTAI_PLAN SET NAME=?,QUERY=?,SORT=?,FILTERS=?,GOAL=?,MAX_DOWNLOADS=?,UPDATED_AT=CURRENT_TIMESTAMP WHERE ID=? AND OWNER_ID=? AND LIBRARY_ID=?"
      }
    if (db.execute(sql, *values) != 1) throw IntakeException("方案已变更，请刷新", 409)
    return id
  }

  fun delete(
    user: String,
    library: String,
    id: String,
  ) {
    if (db.execute("DELETE FROM NHENTAI_PLAN WHERE ID=? AND OWNER_ID=? AND LIBRARY_ID=?", id, user, library) != 1) throw IntakeException("方案不存在", 404)
  }
}

@Service
class NhentaiInventory(
  private val db: DSLContext,
  private val policy: ContentPolicy,
) {
  @Transactional(readOnly = true)
  fun summary(
    user: String,
    library: String,
  ): Map<String, Any> {
    val books =
      db.fetch(
        """SELECT b.ID, b.CREATED_DATE>=? AS RECENT,
      CAST(CASE WHEN u.COMPLETED_AT IS NOT NULL AND p.COMPLETED=1 AND l.STATE='READY' AND e.SCHEMA_VERSION=1 THEN b.FILE_SIZE ELSE 0 END AS TEXT) AS CLEAN
      FROM BOOK b LEFT JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID LEFT JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID
      LEFT JOIN CONTENT_USER_STATE u ON u.WORK_ID=e.WORK_ID AND u.USER_ID=? LEFT JOIN READ_PROGRESS p ON p.BOOK_ID=b.ID AND p.USER_ID=u.USER_ID
      WHERE b.LIBRARY_ID=? AND b.DELETED_DATE IS NULL""",
        LocalDate.now().atStartOfDay().toUTC(),
        user,
        library,
      )
    val eligible =
      policy
        .evaluate(user)
        .visibleBooks
        .filter { it.library == library && it.mediaReady && !it.reading }
        .mapTo(hashSetOf()) { it.book }
    return mapOf("total" to books.size, "unread" to eligible.size, "today" to books.count { it.num("RECENT") == 1 && it.str("ID") in eligible }, "cleanBytes" to books.sumOf { it.longValue("CLEAN") })
  }

  // Wait for the analyzer and the durable fingerprint before crediting an item.
  // Re-evaluate the whole batch so a later winner can displace an earlier one.
  internal fun verify(
    batch: String,
    user: String,
  ): Boolean {
    val rows =
      db.fetch(
        """SELECT i.BOOK_ID,i.OUTCOME,i.CHECKSUM,e.ARCHIVE_HASH,l.STATE,m.STATUS,
       b.ID IS NOT NULL AND b.DELETED_DATE IS NULL AS LIVE, i.FINISHED_AT < datetime('now','-10 minutes') AS TIMEOUT
       FROM NHENTAI_ITEM i LEFT JOIN BOOK b ON b.ID=i.BOOK_ID LEFT JOIN CONTENT_BOOK_LINK l ON l.BOOK_ID=b.ID
       LEFT JOIN CONTENT_EDITION e ON e.ID=l.EDITION_ID LEFT JOIN MEDIA m ON m.BOOK_ID=b.ID
       WHERE i.BATCH_ID=? AND i.STATE='DONE' ORDER BY i.rowid""",
        batch,
      )
    if (rows.any {
        it.str("OUTCOME") == "VERIFYING" && it.num("LIVE") == 1 && it.num("TIMEOUT") == 0 &&
          it.str("STATE") != "FAILED" && it.str("STATUS") !in setOf("ERROR", "UNSUPPORTED") &&
          (it.str("STATE") != "READY" || it.str("STATUS") != "READY")
      }
    )
      return false
    val ids = rows.mapTo(hashSetOf()) { it.str("BOOK_ID") }
    val upgrades = rows.filter { it.str("OUTCOME") == "UPGRADE" }.mapTo(hashSetOf()) { it.str("BOOK_ID") }
    val selection = policy.evaluate(user, intakeBooks = ids, priorUpgrades = upgrades)
    val visible = selection.visibleBooks.associateBy { it.book }
    val seen = hashSetOf<String>()
    for (row in rows) {
      val id = row.str("BOOK_ID")
      val copy = visible[id]
      val result =
        when {
          row.num("LIVE") != 1 -> "REMOVED"
          row.str("STATE") != "READY" || row.str("STATUS") != "READY" -> "UNVERIFIED"
          row.str("CHECKSUM") != row.str("ARCHIVE_HASH") -> "REMOVED"
          copy == null || copy.reading || !copy.mediaReady || !seen.add(copy.series) -> "HIDDEN"
          id in selection.upgrades || row.str("OUTCOME") == "UPGRADE" -> "UPGRADE"
          else -> "ADDED"
        }
      if (row.str("OUTCOME") != result) db.execute("UPDATE NHENTAI_ITEM SET OUTCOME=? WHERE BATCH_ID=? AND BOOK_ID=? AND STATE='DONE'", result, batch, id)
    }
    return true
  }
}
