package org.gotson.komga.interfaces.api.rest

import org.gotson.komga.infrastructure.content.CleanupChoice
import org.gotson.komga.infrastructure.content.ContentJobs
import org.gotson.komga.infrastructure.content.ContentJournal
import org.gotson.komga.infrastructure.content.ContentMemory
import org.gotson.komga.infrastructure.content.longValue
import org.gotson.komga.infrastructure.content.num
import org.gotson.komga.infrastructure.content.withLongs
import org.gotson.komga.infrastructure.security.KomgaPrincipal
import org.jooq.DSLContext
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("api/v1/works")
@PreAuthorize("hasRole('ADMIN')")
class WorkController(
  private val db: DSLContext,
  private val jobs: ContentJobs,
  private val memory: ContentMemory,
  private val journal: ContentJournal,
) {
  data class State(
    val completed: Boolean,
  )

  data class Selection(
    val items: List<CleanupChoice>,
  )

  data class Decision(
    val first: String,
    val second: String,
    val decision: String,
  )

  data class IndexRequest(
    val rebuild: Boolean = false,
  )

  @GetMapping("", "cleanup")
  fun list(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestParam(defaultValue = "") query: String,
    @RequestParam(defaultValue = "0") page: Int,
    @RequestParam(defaultValue = "40") size: Int,
    @RequestParam(defaultValue = "date") sort: String,
    request: jakarta.servlet.http.HttpServletRequest,
  ): Map<String, Any> {
    val cleanup =
      request.requestURI
        .substringBefore(";")
        .trimEnd('/')
        .endsWith("/cleanup")
    val order =
      when (sort) {
        "size" -> "coalesce(b.FILE_SIZE,0) DESC"
        "oldest" -> "u.COMPLETED_AT ASC"
        else -> "u.COMPLETED_AT DESC"
      }
    val from =
      """ FROM CONTENT_EDITION e JOIN CONTENT_WORK w ON w.ID=e.WORK_ID
      LEFT JOIN CONTENT_USER_STATE u ON u.WORK_ID=w.ID AND u.USER_ID=?
      LEFT JOIN CONTENT_BOOK_LINK l ON l.EDITION_ID=e.ID LEFT JOIN BOOK b ON b.ID=l.BOOK_ID AND b.DELETED_DATE IS NULL
      LEFT JOIN BOOK_METADATA m ON m.BOOK_ID=b.ID LEFT JOIN READ_PROGRESS p ON p.BOOK_ID=b.ID AND p.USER_ID=u.USER_ID
      WHERE (instr(lower(e.TITLE),lower(?))>0 OR instr(lower(e.AUTHORS),lower(?))>0 OR instr(lower(m.TITLE),lower(?))>0
         OR EXISTS(SELECT 1 FROM CONTENT_SOURCE s WHERE s.EDITION_ID=e.ID AND s.GALLERY_ID=?)) """ +
        if (cleanup) " AND b.ID IS NOT NULL AND u.COMPLETED_AT IS NOT NULL AND p.COMPLETED=1 AND l.STATE='READY' AND e.SCHEMA_VERSION=1 " else ""
    val columns = """SELECT w.ID AS workId,e.ID AS editionId,b.ID AS bookId,coalesce(nullif(m.TITLE,''),e.TITLE) AS title,
      e.AUTHORS AS authors,e.PAGE_COUNT AS pages,CAST(coalesce(b.FILE_SIZE,0) AS TEXT) AS bytes,e.ARCHIVE_HASH AS hash,
      strftime('%Y-%m-%dT%H:%M:%fZ',u.COMPLETED_AT) AS completedAt,u.PREFERENCE AS preference,coalesce(l.STATE,'ARCHIVED') AS status,
      (SELECT group_concat(GALLERY_ID) FROM CONTENT_SOURCE s WHERE s.EDITION_ID=e.ID) AS sources """
    val args = arrayOf<Any>(principal.user.id, query, query, query, query.toLongOrNull() ?: -1L)
    val limit = size.coerceIn(1, 100)
    val total = db.fetchOne("SELECT count(*) AS N,CAST(coalesce(sum(b.FILE_SIZE),0) AS TEXT) AS BYTES" + from, *args)!!
    val data = db.fetch(columns + from + " ORDER BY " + order + ",e.CREATED_AT DESC,e.ID LIMIT ? OFFSET ?", *args, limit, page.coerceAtLeast(0).toLong() * limit)
    return mapOf("items" to data.map { it.withLongs("bytes") }, "total" to total.num("N"), "bytes" to total.longValue("BYTES"))
  }

  @GetMapping("{id}")
  fun detail(
    @PathVariable id: String,
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ): Map<String, Any> {
    val versions =
      db.fetch(
        """SELECT e.ID AS editionId,e.TITLE AS title,e.PAGE_COUNT AS pages,b.ID AS bookId,strftime('%Y-%m-%dT%H:%M:%fZ',u.COMPLETED_AT) AS completedAt,
      (SELECT group_concat(GALLERY_ID) FROM CONTENT_SOURCE s WHERE s.EDITION_ID=e.ID) AS sources
      FROM CONTENT_EDITION e LEFT JOIN CONTENT_BOOK_LINK l ON l.EDITION_ID=e.ID LEFT JOIN BOOK b ON b.ID=l.BOOK_ID AND b.DELETED_DATE IS NULL
      LEFT JOIN CONTENT_USER_STATE u ON u.USER_ID=? AND u.WORK_ID=e.WORK_ID WHERE e.WORK_ID=?""",
        principal.user.id,
        id,
      )
    if (versions.isEmpty()) throw ResponseStatusException(HttpStatus.NOT_FOUND)
    return mapOf(
      "versions" to versions.intoMaps(),
      "relations" to relations(id, "ALL", 0)["items"]!!,
      "skips" to
        db
          .fetch(
            """SELECT d.GALLERY_ID AS galleryId,d.REASON AS reason,d.DETAIL AS detail,d.TITLE AS title,d.REVOKED AS revoked
        FROM CONTENT_MATCH_DECISION d JOIN CONTENT_EDITION e ON e.ID=d.TARGET_ID WHERE e.WORK_ID=? ORDER BY d.UPDATED_AT DESC""",
            id,
          ).intoMaps(),
    )
  }

  @GetMapping("relations")
  fun relations(
    @RequestParam(defaultValue = "") work: String,
    @RequestParam(defaultValue = "AUTO") filter: String,
    @RequestParam(defaultValue = "0") page: Int,
  ): Map<String, Any> {
    val from = """ FROM CONTENT_RELATION r JOIN CONTENT_EDITION a ON a.ID=r.LEFT_ID JOIN CONTENT_EDITION b ON b.ID=r.RIGHT_ID
       WHERE (?='' OR a.WORK_ID=? OR b.WORK_ID=?) AND (?='ALL' OR r.DECISION=?)"""
    val args = arrayOf(work, work, work, filter, filter)
    val data =
      db.fetch(
        """SELECT r.LEFT_ID AS first,r.RIGHT_ID AS second,a.TITLE AS leftTitle,b.TITLE AS rightTitle,
      (SELECT l.BOOK_ID FROM CONTENT_BOOK_LINK l JOIN BOOK k ON k.ID=l.BOOK_ID WHERE l.EDITION_ID=a.ID AND k.DELETED_DATE IS NULL LIMIT 1) AS leftBook,
      (SELECT l.BOOK_ID FROM CONTENT_BOOK_LINK l JOIN BOOK k ON k.ID=l.BOOK_ID WHERE l.EDITION_ID=b.ID AND k.DELETED_DATE IS NULL LIMIT 1) AS rightBook,
      r.MATCHED AS matched,r.LEFT_PAGES AS leftPages,r.RIGHT_PAGES AS rightPages,r.DECISION AS decision,r.EVIDENCE AS evidence""" +
          from + " ORDER BY r.rowid DESC LIMIT 40 OFFSET ?",
        *args,
        page.coerceAtLeast(0) * 40L,
      )
    return mapOf("items" to data.intoMaps(), "total" to db.fetchOne("SELECT count(*) AS N" + from, *args)!!.num("N"))
  }

  @PutMapping("relations")
  fun decide(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody input: Decision,
  ) = checked { memory.decide(input.first, input.second, input.decision, principal.user.id) }

  @PutMapping("{id}/state")
  fun state(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable id: String,
    @RequestBody input: State,
  ) = checked { memory.read(principal.user.id, id, input.completed) }

  @GetMapping("decisions")
  fun decisions(
    @RequestParam(defaultValue = "0") page: Int,
  ) = mapOf(
    "items" to
      db
        .fetch(
          """SELECT d.GALLERY_ID AS galleryId,d.TITLE AS title,d.REASON AS reason,d.DETAIL AS detail,
    d.REVOKED AS revoked,e.TITLE AS target,e.WORK_ID AS workId FROM CONTENT_MATCH_DECISION d
    JOIN CONTENT_EDITION e ON d.TARGET_ID=e.ID ORDER BY d.UPDATED_AT DESC,d.GALLERY_ID DESC LIMIT 40 OFFSET ?""",
          page.coerceAtLeast(0) * 40L,
        ).intoMaps(),
    "total" to db.fetchOne("SELECT count(*) AS N FROM CONTENT_MATCH_DECISION")!!.num("N"),
  )

  @PostMapping("decisions/{id}/revoke")
  fun revoke(
    @PathVariable id: Long,
  ) {
    journal.revoke(id)
  }

  @PostMapping("index-jobs")
  fun index(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody(required = false) input: IndexRequest?,
  ) = checked { mapOf("id" to jobs.start(principal.user.id, if (input?.rebuild == true)"REBUILD" else "INDEX")) }

  @PostMapping("cleanup")
  fun cleanup(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody input: Selection,
  ) = checked { mapOf("id" to jobs.start(principal.user.id, "CLEANUP", input.items)) }

  private val jobQuery = """SELECT j.ID AS id,j.KIND AS kind,j.STATE AS state,j.CREATED_AT AS createdAt,
    count(i.BOOK_ID) AS total,coalesce(sum(i.STATE='DONE'),0) AS done,coalesce(sum(i.ERROR IS NOT NULL),0) AS failed
    FROM CONTENT_JOB j LEFT JOIN CONTENT_JOB_ITEM i ON i.JOB_ID=j.ID WHERE j.USER_ID=? """

  @GetMapping("jobs")
  fun recent(
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ) = db.fetch(jobQuery + " GROUP BY j.ID ORDER BY j.rowid DESC LIMIT 10", principal.user.id).intoMaps()

  @GetMapping("index-jobs/{id}", "cleanup/{id}")
  fun status(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable id: String,
  ): Map<String, Any?> {
    val result = db.fetchOne(jobQuery + " AND j.ID=? GROUP BY j.ID", principal.user.id, id)?.intoMap() ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    return result +
      mapOf(
        "errors" to
          db
            .fetch(
              """SELECT i.BOOK_ID AS bookId,b.NAME AS title,i.ERROR AS error FROM CONTENT_JOB_ITEM i
      LEFT JOIN BOOK b ON b.ID=i.BOOK_ID WHERE i.JOB_ID=? AND i.ERROR IS NOT NULL""",
              id,
            ).intoMaps(),
      )
  }

  @PostMapping("index-jobs/{id}/{action}", "cleanup/{id}/{action}")
  fun change(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable id: String,
    @PathVariable action: String,
  ) = checked { jobs.change(id, principal.user.id, action) }

  private fun <T> checked(block: () -> T): T =
    try {
      block()
    } catch (e: IllegalArgumentException) {
      throw ResponseStatusException(HttpStatus.CONFLICT, e.message)
    } catch (e: IllegalStateException) {
      throw ResponseStatusException(HttpStatus.CONFLICT, "状态已改变，请刷新")
    }
}
