package org.gotson.komga.infrastructure.content

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ContentPolicyTest {
  private fun copy(
    id: String,
    pages: Int,
  ) = EditionCopy(id, pages, id, id, "library", hash = id, url = id)

  private val full = Overlap(20, 40, 20, 0, true)

  @Test
  fun `directional thresholds protect short books and admit translated pages`() {
    assertThat(Overlap(100, 50, 29, 0, true).covers(false)).isFalse()
    assertThat(Overlap(100, 50, 30, 0, true).covers(false)).isTrue()
    assertThat(Overlap(8, 40, 4, 0, true).covers(false)).isFalse()
    assertThat(Overlap(7, 40, 4, 0, true).covers(false)).isTrue()
    assertThat(Overlap(99, 10, 7, 0, true).covers(true)).isFalse()
    assertThat(Overlap(99, 10, 8, 0, true).covers(true)).isTrue()
    assertThat(Overlap(99, 10, 8, 0, true).covers(false)).isFalse()
    assertThat(Overlap(100, 120, 99, 99, true).full).isFalse()
    assertThat(Overlap(4, 4, 4, 4, true).full).isFalse()
    assertThat(Overlap(40, 40, 40, 40, false).full).isFalse()
    assertThat(full.full).isTrue()
  }

  @Test
  fun `new complete version wins and a hidden edition cannot suppress a third`() {
    val small = copy("first", 20).copy(order = 1)
    val large = copy("second", 40)
    val third = copy("third", 16)
    val links = mapOf(small.id to mapOf(large.id to full), large.id to mapOf(small.id to full.reverse()), third.id to mapOf(small.id to full.copy(pages = 16, matched = 15)))
    val result = EditionSelector.select(listOf(small, large, third), links)
    assertThat(result.excludedSeries).containsExactly(small.series)
    assertThat(EditionSelector.select(listOf(small.copy(pinned = true), large), links).filtered).isEmpty()
    assertThat(result.filtered.getValue(small.id).deletable("library")).isTrue()
    for (protected in listOf(small.copy(reading = true), small.copy(liked = true), small.copy(saved = true), small.copy(manual = true), small.copy(pinned = true))) {
      assertThat(EditionSelector.select(listOf(protected, large), links).filtered).doesNotContainKey(small.id)
      assertThat(ContentChoice(protected, large, full, "OVERLAP").deletable("library")).isFalse()
    }
    assertThat(EditionSelector.select(listOf(small, large, third.copy(series = small.series)), links).excludedSeries).isEmpty()
  }

  @Test
  fun `archived read short edition filters anthology but is never a physical keeper`() {
    val old = copy("read", 35).copy(book = "", completed = true)
    val long = copy("anthology", 265)
    val links = mapOf(long.id to mapOf(old.id to Overlap(265, 35, 32, 1, true)))
    val decision = EditionSelector.select(listOf(old, long), links).filtered.getValue(long.id)
    assertThat(decision.reason).isEqualTo("HISTORY_CONTAINS")
    assertThat(decision.copy(evidence = full).deletable("library")).isFalse()
    assertThat(EditionSelector.select(listOf(old, long.copy(pinned = true)), links).filtered).isEmpty()
  }
}
