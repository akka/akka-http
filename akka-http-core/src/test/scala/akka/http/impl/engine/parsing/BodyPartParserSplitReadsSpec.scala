/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.parsing

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import akka.event.NoLogging
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.model._
import akka.http.scaladsl.settings.ParserSettings
import akka.stream.scaladsl.{ Sink, Source }
import akka.util.ByteString

class BodyPartParserSplitReadsSpec extends AkkaSpecWithMaterializer {
  private val settings = ParserSettings(system)

  private def render(boundary: String, reads: Seq[ByteString]): String = {
    val parser = new BodyPartParser(ContentTypes.`text/plain(UTF-8)`, boundary, NoLogging, settings)
    val out =
      try Await.result(Source(reads.toVector).via(parser).runWith(Sink.seq), 5.seconds)
      catch { case e: Throwable => return s"EXC $e" }
    out.map {
      case BodyPartParser.BodyPartStart(_, create) =>
        create(Source.empty) match {
          case e: HttpEntity.Strict => s"[part ${e.data.utf8String.replace("\r", "\\r").replace("\n", "\\n")}]"
          case _                    => "[part]"
        }
      case BodyPartParser.EntityPart(d) => s"<${d.utf8String}>"
      case BodyPartParser.ParseError(i) => s"[error ${i.summary}]"
    }.mkString
  }

  private def reads(input: String, sizes: Seq[Int]): Seq[ByteString] = {
    val bytes = ByteString(input, "ISO-8859-1")
    val sizesIt = Iterator.continually(sizes).flatten
    Iterator.unfold(bytes) { rest =>
      if (rest.isEmpty) None else { val (a, b) = rest.splitAt(sizesIt.next()); Some((a, b)) }
    }.toVector
  }

  // whole read, every two-way split, every three-way split and one-byte reads must give the same output
  private def checkSplitIndependent(boundary: String, input: String, expected: String): Unit = {
    render(boundary, Seq(ByteString(input, "ISO-8859-1"))) shouldEqual expected
    render(boundary, reads(input, Seq(1))) shouldEqual expected
    for {
      i <- 1 until input.length
      j <- i to input.length
    } {
      val sizes = Seq(i, j - i, input.length - j).filter(_ > 0)
      withClue(s"reads $sizes: ") { render(boundary, reads(input, sizes)) shouldEqual expected }
    }
  }

  "The BodyPartParser" should {
    "find an LF close delimiter in the preamble before the line ending is known (1)" in {
      checkSplitIndependent("a", "J+mB3?(Eb\n--a--\n--a\n--a zGCC", "")
      render("a", reads("J+mB3?(Eb\n--a--\n--a\n--a zGCC", Seq(2))) shouldEqual ""
    }
    "find an LF close delimiter in the preamble before the line ending is known (2)" in {
      checkSplitIndependent("a", "mfr?5Z\n--a--\n\r--a\n. wOE,sTfj", "")
      render("a", reads("mfr?5Z\n--a--\n\r--a\n. wOE,sTfj", Seq(4))) shouldEqual ""
    }
    "ignore an LF close delimiter in the preamble when the line ending turns out to be CRLF" in {
      val input = "xy\n--a--\r\n--a\r\n\r\nbody\r\n--a--"
      render("a", Seq(ByteString(input, "ISO-8859-1"))) shouldEqual "[part body]"
      // entity chunks depend on the reads, so join them
      render("a", reads(input, Seq(1))).replace("><", "") shouldEqual "[part]<body>"
      render("a", reads(input, Seq(3))).replace("><", "") shouldEqual "[part]<body>"
    }
    "emit an empty first part once when the next delimiter is split (boundary -)" in {
      checkSplitIndependent("-", "\r\n---\r\n-----", "[part ]")
    }
    "emit an empty first part once when the next delimiter is split (boundary b)" in {
      checkSplitIndependent("b", "--b\n--b--\nF", "[part ]")
      render("b", reads("--b\n--b--\nF", Seq(2))) shouldEqual "[part ]"
    }
    "emit an empty first part once when the next delimiter is split (boundary aaaa)" in {
      checkSplitIndependent("aaaa", "--aaaa\n--aaaa--", "[part ]")
      render("aaaa", reads("--aaaa\n--aaaa--", Seq(3, 1, 3, 4, 1, 2, 1))) shouldEqual "[part ]"
    }
    "not emit an empty part twice when it follows a preamble and the next delimiter is split" in {
      checkSplitIndependent("a", "JI\r\n--a\r\n--a--", "[part ]")
      render("a", reads("JI\r\n--a\r\n--a--", Seq(1, 2, 9, 2))) shouldEqual "[part ]"
    }
    "retain only a bounded tail of a preamble without delimiter or boundary text" in {
      val chunkSize = 8192
      val rt = Runtime.getRuntime
      def usedBytes(): Long = {
        (1 to 3).foreach { _ => System.gc(); Thread.sleep(50) }
        rt.totalMemory - rt.freeMemory
      }
      // Memory still held while the parser waits for more data after it has taken `chunkCount` chunks.
      def retainedBytes(chunkCount: Int): Long = {
        val allRead = Promise[Unit]()
        val measured = new CountDownLatch(1)
        // Asking for the next chunk after the last one means the parser has finished the last chunk.
        // The iterator blocks there until the test has measured. It creates fresh arrays, so no one else holds the data.
        val chunks = new Iterator[ByteString] {
          private var remaining = chunkCount
          def hasNext: Boolean = {
            if (remaining == 0) {
              allRead.trySuccess(())
              measured.await(60, TimeUnit.SECONDS)
            }
            remaining > 0
          }
          def next(): ByteString = {
            remaining -= 1
            ByteString(Array.fill[Byte](chunkSize)('x'))
          }
        }
        val parser = new BodyPartParser(ContentTypes.`text/plain(UTF-8)`, "BOUNDARY", NoLogging, settings)
        val before = usedBytes()
        val done = Source.fromIterator(() => chunks).via(parser).runWith(Sink.ignore)
        Await.result(allRead.future, 60.seconds)
        val retained = usedBytes() - before
        measured.countDown()
        Await.result(done, 10.seconds)
        retained
      }
      retainedBytes(100) // loads classes and starts the stream machinery
      val chunkCount = 12288 // 96 MiB in total
      val retained = retainedBytes(chunkCount)
      system.log.info("retained {} KiB after {} MiB of preamble", retained / 1024, chunkSize.toLong * chunkCount / 1048576)
      retained should be < 16L * 1024 * 1024
    }
    "parse many consecutive empty parts in one read without overflowing the stack" in {
      val input = "--b\n" * 50000 + "--b--"
      render("b", Seq(ByteString(input))) shouldEqual "[part ]" * 50000
    }
  }
}
