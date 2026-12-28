/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.ws

import java.nio.charset.StandardCharsets

import scala.util.Random

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import akka.http.scaladsl.model.EntityStreamException
import akka.util.ByteString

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

  "ToStrictLimit.TextCollector" should {
    "count the UTF-8 length over all parts" in {
      new ToStrictLimit.TextCollector(7).add("a\u20ac").add("\u20ac").result() should be("a\u20ac\u20ac")
      an[EntityStreamException] should be thrownBy new ToStrictLimit.TextCollector(6).add("a\u20ac").add("\u20ac")
    }
    "fail for a part with more chars than the remaining bytes" in {
      an[EntityStreamException] should be thrownBy new ToStrictLimit.TextCollector(5).add("abc").add("def")
    }
    "not count when unbounded" in {
      val collector = new ToStrictLimit.TextCollector(Long.MaxValue).add("\u20ac" * 10)
      collector.result() should be("\u20ac" * 10)
      collector.remainingBytes should be(Long.MaxValue)
    }
  }

  "ToStrictLimit.BinaryCollector" should {
    "count the bytes over all parts" in {
      new ToStrictLimit.BinaryCollector(6).add(ByteString("abc")).add(ByteString("def")).result() should be(ByteString("abcdef"))
      an[EntityStreamException] should be thrownBy new ToStrictLimit.BinaryCollector(5).add(ByteString("abc")).add(ByteString("def"))
    }
  }
}
