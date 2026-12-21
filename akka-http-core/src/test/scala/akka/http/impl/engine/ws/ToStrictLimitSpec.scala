/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.ws

import java.nio.charset.StandardCharsets

import scala.util.Random

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import akka.stream.StreamLimitReachedException

class ToStrictLimitSpec extends AnyWordSpec with Matchers {
  private def bytes(text: String): Long = text.getBytes(StandardCharsets.UTF_8).length.toLong

  "ToStrictLimit.exceeds" should {
    "agree with the UTF-8 length around every bound for random strings" in {
      val random = new Random(7)
      val chars = Array("a", "\u00e4", "\u20ac", "\uD83D\uDE00")
      (1 to 2000).foreach { _ =>
        val text = Seq.fill(random.nextInt(30))(chars(random.nextInt(chars.length))).mkString
        val len = bytes(text)
        val bounds = Seq(0L, len - 1, len, len + 1, text.length.toLong - 1, text.length.toLong, text.length * 3L, text.length * 3L + 1, Long.MaxValue)
        bounds.filter(_ >= 0).foreach { max =>
          withClue(s"text=$text max=$max: ")(ToStrictLimit.exceeds(text, max) should be(len > max))
        }
      }
    }
  }

  "ToStrictLimit.textWeight" should {
    "be the UTF-8 length for a bounded part within the bound" in {
      ToStrictLimit.textWeight(100)("a\u20ac") should be(4)
    }
    "exceed the bound for a part with more chars than the bound" in {
      ToStrictLimit.textWeight(3)("abcd") should be > 3L
    }
    "be 0 when unbounded" in {
      ToStrictLimit.textWeight(Long.MaxValue)("\u20ac" * 10) should be(0)
    }
  }

  "ToStrictLimit.mapLimitFailure" should {
    "rewrite only a limit failure with the same limit" in {
      val f = ToStrictLimit.mapLimitFailure(5)
      f.isDefinedAt(new StreamLimitReachedException(5)) should be(true)
      f.isDefinedAt(new StreamLimitReachedException(6)) should be(false)
      f.isDefinedAt(new RuntimeException) should be(false)
    }
  }
}
