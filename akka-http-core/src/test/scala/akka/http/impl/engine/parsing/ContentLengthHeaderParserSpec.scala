/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.parsing

import akka.util.ByteString
import akka.http.scaladsl.model.headers.`Content-Length`
import akka.http.impl.engine.parsing.SpecializedHeaderValueParsers.ContentLengthParser
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

abstract class ContentLengthHeaderParserSpec(mode: String, newLine: String) extends AnyWordSpec with Matchers {

  s"specialized ContentLength parser (mode: $mode)" should {
    "accept zero" in {
      parse("0") shouldEqual 0L
    }
    "accept positive value" in {
      parse("43234398") shouldEqual 43234398L
    }
    "accept positive value > Int.MaxValue <= Long.MaxValue" in {
      parse("274877906944") shouldEqual 274877906944L
      parse("9223372036854775807") shouldEqual 9223372036854775807L // Long.MaxValue
    }
    "don't accept positive value > Long.MaxValue" in {
      a[ParsingException] should be thrownBy parse("9223372036854775808") // Long.MaxValue + 1
      a[ParsingException] should be thrownBy parse("92233720368547758070") // Long.MaxValue * 10 which is 0 taken overflow into account
      a[ParsingException] should be thrownBy parse("92233720368547758080") // (Long.MaxValue + 1) * 10 which is 0 taken overflow into account
    }
    "don't accept values wrapping a full 64-bit range" in {
      a[ParsingException] should be thrownBy parse("18446744073709551616") // 2^64, wraps to 0
      a[ParsingException] should be thrownBy parse("18446744073709551620") // 2^64 + 4, wraps to 4
      a[ParsingException] should be thrownBy parse("18446744073709551700") // 2^64 + 84, wraps to 84
      a[ParsingException] should be thrownBy parse("1844674407370955161642") // 100 * 2^64 + 42, wraps to 42
    }
  }

  s"specialized ContentLength parser strictness (mode: $mode)" should {
    "accept surrounding whitespace" in {
      parse(" 42") shouldEqual 42L
      parse("42 ") shouldEqual 42L
    }
    "reject interior whitespace" in {
      a[ParsingException] should be thrownBy parse("42 42")
      a[ParsingException] should be thrownBy parse("4\t2")
    }
    "reject empty and whitespace-only values" in {
      a[ParsingException] should be thrownBy parse("")
      a[ParsingException] should be thrownBy parse("  ")
    }
  }

  s"specialized ContentLength parser length limit (mode: $mode)" should {
    // same count as scanHeaderValue: at most maxHeaderValueLength + 1 characters after the colon
    "accept a value of exactly the limit after the leading space" in {
      parse(" " + "0".repeat(99) + "7") shouldEqual 7L
      parse(" " + "0".repeat(98) + "42") shouldEqual 42L
      parse(" " + "0".repeat(10) + "7" + " ".repeat(89)) shouldEqual 7L
    }
    "reject a value one character over the limit" in {
      val e = the[ParsingException] thrownBy parse(" " + "0".repeat(100) + "7")
      e.status shouldEqual akka.http.scaladsl.model.StatusCodes.RequestHeaderFieldsTooLarge
      e.info.summary shouldEqual "HTTP header value exceeds the configured limit of 100 characters"
      a[ParsingException] should be thrownBy parse(" " + "7" + " ".repeat(100))
    }
    "accept normal values when the limit is Int.MaxValue" in {
      parse(" 42", maxLength = Int.MaxValue) shouldEqual 42L
      parse(" " + "0".repeat(500) + "7", maxLength = Int.MaxValue) shouldEqual 7L
    }
    "reject much longer values" in {
      a[ParsingException] should be thrownBy parse(" " + "0".repeat(5000))
      a[ParsingException] should be thrownBy parse(" " + "4" + " ".repeat(200))
    }
    "reject an over-long value before reaching its end" in {
      a[ParsingException] should be thrownBy
        new ContentLengthParser(100)(null, ByteString(" " + "0".repeat(200)), 0, _ => ())
    }
  }

  def parse(bigint: String, maxLength: Int = 100): Long = {
    val (`Content-Length`(length), _) = new ContentLengthParser(maxLength)(null, ByteString(bigint + newLine).compact, 0, _ => ())
    length
  }

}

class ContentLengthHeaderParserCRLFSpec extends ContentLengthHeaderParserSpec("CRLF", "\r\n")

class ContentLengthHeaderParserLFSpec extends ContentLengthHeaderParserSpec("LF", "\n")
