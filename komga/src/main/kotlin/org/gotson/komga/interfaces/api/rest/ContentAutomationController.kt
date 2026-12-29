package org.gotson.komga.interfaces.api.rest

import org.gotson.komga.infrastructure.content.AutomationSettings
import org.gotson.komga.infrastructure.content.ContentAutomation
import org.gotson.komga.infrastructure.content.ContentJournal
import org.gotson.komga.infrastructure.security.KomgaPrincipal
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
@RequestMapping("api/v1/dedup/automation")
@PreAuthorize("hasRole('ADMIN')")
class ContentAutomationController(
  private val automation: ContentAutomation,
  private val journal: ContentJournal,
) {
  data class Request(
    val libraryId: String,
    val dryRun: Boolean = true,
    val activate: Boolean = false,
  )

  @GetMapping("settings")
  fun settings() = automation.settings()

  @PutMapping("settings")
  fun configure(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody input: AutomationSettings,
  ) = checked {
    automation.configure(principal.user.id, input)
    settings()
  }

  @PostMapping("runs")
  fun run(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestBody input: Request,
  ) = checked {
    if (input.dryRun)
      automation.preview(principal.user.id, input.libraryId)
    else
      mapOf("id" to automation.run(principal.user.id, input.libraryId, input.activate))
  }

  @GetMapping("runs/{id}")
  fun status(
    @PathVariable id: String,
  ) = automation.status(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

  @GetMapping("records")
  fun records(
    @RequestParam(defaultValue = "ALL") filter: String,
    @RequestParam(defaultValue = "0") page: Int,
    @RequestParam(defaultValue = "40") size: Int,
  ) = journal.records(filter, page, size)

  @GetMapping("records/{id}")
  fun detail(
    @PathVariable id: String,
  ) = journal.detail(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

  @PostMapping("records/{id}/keep")
  fun keep(
    @PathVariable id: String,
  ) = checked { journal.keep(id) }

  @PostMapping("records/{id}/retry")
  fun retry(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @PathVariable id: String,
  ) = checked {
    mapOf("id" to automation.retry(principal.user.id, id))
  }

  private fun <T> checked(block: () -> T): T =
    try {
      block()
    } catch (e: IllegalStateException) {
      throw ResponseStatusException(HttpStatus.CONFLICT, "任务或书籍状态已变化，请刷新")
    } catch (e: IllegalArgumentException) {
      throw ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查书库和自动处理设置")
    }
}
