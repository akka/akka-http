/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.collection.immutable.VectorBuilder
import scala.util.Random

class DeclaredContentLengthSpec extends AnyWordSpec with Matchers {
  type Pairs = Seq[(String, AnyRef)]

  def oldDeclaredContentLength(keyValuePairs: Pairs, isServer: Boolean, headResponse: Boolean): Long = {
    val lengths = keyValuePairs.collect { case ("content-length", v: String) => v }
    def noBody = headResponse || keyValuePairs.exists {
      case (":status", status: String) => status.startsWith("1") || status == "204" || status == "304"
      case _                           => false
    }
    if (lengths.size != 1 || (!isServer && noBody)) -1L
    else lengths.head.toLongOption.filter(_ >= 0).getOrElse(-1L)
  }

  def oldIsHeadRequest(keyValuePairs: Pairs): Boolean =
    keyValuePairs.exists { case (":method", "HEAD") => true; case _ => false }

  def cl(v: String): (String, AnyRef) = "content-length" -> v

  // the same pairs as Vector (HPACK decoder), List and Array-backed Seq
  def variants(pairs: Pairs): Seq[Pairs] = Seq(pairs.toVector, pairs.toList, pairs.toArray.toIndexedSeq, pairs.to(LazyList))

  def check(pairs: Pairs): Unit =
    for {
      p <- variants(pairs)
      isServer <- Seq(true, false)
      head <- Seq(true, false)
    } {
      val expected = oldDeclaredContentLength(pairs, isServer, head)
      withClue(s"pairs=$pairs seq=${p.getClass} isServer=$isServer head=$head: ") {
        Http2StreamHandling.declaredContentLength(p, isServer, head) shouldEqual expected
        Http2StreamHandling.hasHeadMethod(p) shouldEqual oldIsHeadRequest(pairs)
      }
    }

  "declaredContentLength" should {
    "match the previous implementation for hand-written cases" in {
      val values = Seq("0", "5", "+5", "٣", "-1", "", " 5", "5 ", "99999999999999999999", "9223372036854775807",
        "9223372036854775808", "999999999999999999", "1000000000000000000", "0000000000000000005", "-0", "5x", "1_0")
      val statuses = Seq("100", "101", "199", "204", "304", "200", "20", "2", "1", "", "404", "104", "2040", "١", "214", "294", "314", "2x4", "3x4")
      values.foreach { v =>
        check(Seq(cl(v)))
        check(Seq(":status" -> "200", cl(v)))
        statuses.foreach(s => check(Seq(":status" -> s, cl(v))))
      }
      check(Nil)
      check(Seq(":status" -> "200"))
      check(Seq(cl("1"), cl("1")))
      check(Seq(cl("1"), cl("2"), cl("3")))
      check(Seq("Content-Length" -> "5"))
      check(Seq(("content-length", Integer.valueOf(5))))
      check(Seq(("content-length", Integer.valueOf(5)), cl("7")))
      check(Seq(("content-length", Integer.valueOf(5)), cl("7"), cl("7")))
      check(Seq(":status" -> Integer.valueOf(204), cl("5")))
      check(Seq(":method" -> "HEAD"))
      check(Seq(":method" -> "GET", ":method" -> "HEAD"))
      check(Seq(":method" -> "head"))
      check(Seq(":method" -> Integer.valueOf(1)))
      check(Seq("x-method" -> "HEAD"))
    }

    "parse the expected values" in {
      def len(v: String) = Http2StreamHandling.declaredContentLength(Seq(cl(v)), isServer = true, headResponse = false)
      len("0") shouldEqual 0L
      len("+5") shouldEqual 5L
      len("٣") shouldEqual 3L
      len("-1") shouldEqual -1L
      len("9223372036854775807") shouldEqual Long.MaxValue
      len("9223372036854775808") shouldEqual -1L
      len("") shouldEqual -1L
    }

    "match the previous implementation for random header lists" in {
      val random = new Random(42)
      val keys = Seq("content-length", "content-length", "Content-Length", ":status", ":method", ":path", "x-other", "content-type")
      val strings = Seq("0", "5", "+5", "٣", "-1", "", " 5", "5 ", "99999999999999999999", "9223372036854775807",
        "9223372036854775808", "100", "101", "204", "304", "214", "294", "314", "2x4", "3x4", "200", "20", "2", "HEAD", "GET", "123456789012345678", "1234567890123456789")
      val cases = 100000
      var i = 0
      while (i < cases) {
        val n = random.nextInt(6)
        val b = new VectorBuilder[(String, AnyRef)]
        (0 until n).foreach { _ =>
          val value: AnyRef =
            if (random.nextInt(10) == 0) Integer.valueOf(random.nextInt(300))
            else if (random.nextInt(4) == 0) random.nextLong().toString
            else strings(random.nextInt(strings.size))
          b += keys(random.nextInt(keys.size)) -> value
        }
        check(b.result())
        i += 1
      }
    }
  }
}
