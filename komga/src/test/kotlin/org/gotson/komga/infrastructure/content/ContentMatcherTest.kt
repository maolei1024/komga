package org.gotson.komga.infrastructure.content

import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.domain.model.DedupPageFeature
import org.gotson.komga.domain.service.PageSequenceAligner
import org.gotson.komga.infrastructure.dedup.CoverPerceptualHasher
import org.junit.jupiter.api.Test
import kotlin.random.Random

class ContentMatcherTest {
  private val hasher = CoverPerceptualHasher()
  private val matcher = ContentMatcher(mockk(), PageSequenceAligner(hasher), hasher)

  private fun pages(range: IntRange) =
    range.mapIndexed { index, number ->
      DedupPageFeature("edition", "hash", 1, index + 1, "p" + number, Random(number).nextBytes(32), 100)
    }

  @Test
  fun `majority is strictly directional without counting ads or matching a page twice`() {
    val incoming = pages(1..100)
    for (count in 49..51) assertThat(matcher.compare(incoming, pages(1..count), emptySet()).duplicate).isEqualTo(count > 50)
    assertThat(matcher.compare(pages(1..20), incoming, emptySet()).duplicate).isTrue()
    assertThat(matcher.compare(incoming, pages(1..20), emptySet()).duplicate).isFalse()
    assertThat(matcher.compare(incoming, pages(1..50), setOf("p72")).duplicate).isTrue()
    assertThat(matcher.compare(List(5) { incoming.first() }, incoming, emptySet()).duplicate).isFalse()
    assertThat(matcher.compare(incoming, incoming.reversed(), emptySet()).duplicate).isFalse()
  }

  @Test
  fun `allows retouching and inserted pages without merging partial works`() {
    val original = pages(1..40)
    val edited = original.map { it.copy(exactHash = "other", perceptualHash = it.perceptualHash!!.copyOf().apply { fill(0, 0, 2) }) }
    val result = matcher.compare(edited.take(19) + pages(80..84) + edited.drop(19), original, emptySet())
    assertThat(result.duplicate).isTrue()
    assertThat(result.matched).isEqualTo(40)
    assertThat(result.equivalent).isFalse()
    val common = pages(1..3)
    assertThat(matcher.compare(common, original, emptySet(), setOf("p1", "p2", "p3")).duplicate).isFalse()
    assertThat(matcher.coverMatches(ByteArray(32), ByteArray(32))).isFalse()
    val blank = pages(1..4).map { it.copy(perceptualHash = ByteArray(32)) }
    assertThat(matcher.compare(blank, blank, emptySet()).duplicate).isFalse()
  }

  @Test
  fun `titles keep volume numbers`() {
    assertThat(titleKey("[汉化组] My Book 2")).isEqualTo(titleKey("Ｍｙ Book ２"))
    assertThat(titleKey("My Book 2")).isNotEqualTo(titleKey("My Book 3"))
  }
}
