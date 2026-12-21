/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.util

import java.nio.charset.StandardCharsets

import scala.util.Random

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class Utf8LengthSpec extends AnyWordSpec with Matchers {
  "Utf8Length" should {
    "match the length of String.getBytes for random strings of valid code points" in {
      val random = new Random(42)
      (1 to 2000).foreach { _ =>
        val sb = new java.lang.StringBuilder
        (1 to random.nextInt(50)).foreach { _ =>
          val cp = random.nextInt(4) match {
            case 0 => random.nextInt(0x80)
            case 1 => 0x80 + random.nextInt(0x800 - 0x80)
            case 2 => 0x800 + random.nextInt(0x10000 - 0x800)
            case _ => 0x10000 + random.nextInt(0x110000 - 0x10000)
          }
          if (cp < 0xD800 || cp > 0xDFFF) sb.appendCodePoint(cp)
        }
        val text = sb.toString
        Utf8Length.of(text) should be(text.getBytes(StandardCharsets.UTF_8).length.toLong)
      }
    }
    "count each type of character" in {
      Utf8Length.of("") should be(0)
      Utf8Length.of("a") should be(1)
      Utf8Length.of("\u00e4") should be(2)
      Utf8Length.of("\u20ac") should be(3)
      Utf8Length.of("\uD83D\uDE00") should be(4)
    }
    "count an unpaired surrogate as 3 bytes" in {
      Utf8Length.of("\uD83D") should be(3)
      Utf8Length.of("\uDE00") should be(3)
      Utf8Length.of("\uDE00\uD83D") should be(6)
      Utf8Length.of("\uD83D") + Utf8Length.of("\uDE00") should be >= 4L
    }
    "work on any CharSequence" in {
      Utf8Length.of(new java.lang.StringBuilder("a\u20ac")) should be(4)
    }
  }
}
