/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.unmarshalling

import akka.actor.ActorSystem
import akka.http.scaladsl.model._
import akka.http.scaladsl.testkit.ScalatestUtils
import akka.stream.scaladsl.{ Flow, Source }
import akka.testkit._
import akka.util.ByteString
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration._

class UnmarshallingSizeLimitSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll with ScalatestUtils {
  // a small limit keeps the test cheap; the production default is akka.http.parsing.max-to-strict-bytes = 8m
  override val testConfig =
    ConfigFactory.parseString("akka.http.parsing.max-to-strict-bytes = 16").withFallback(ConfigFactory.load())
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName, testConfig)
  import system.dispatcher

  // 100 bytes in 10 elements
  def chunked = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source(List.fill(10)(ByteString("0123456789"))))
  def default = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 100, Source(List.fill(10)(ByteString("0123456789"))))
  def closeDelimited = HttpEntity.CloseDelimited(ContentTypes.`text/plain(UTF-8)`, Source(List.fill(10)(ByteString("0123456789"))))

  def collect(entity: HttpEntity): ByteString = Await.result(Unmarshal(entity).to[ByteString], 3.seconds.dilated)
  def collectFailure(entity: HttpEntity): Throwable = Await.result(Unmarshal(entity).to[ByteString].failed, 3.seconds.dilated)

  "The collecting FromEntityUnmarshallers" - {
    "fail with EntityStreamSizeException when a streamed entity exceeds max-to-strict-bytes" in {
      // a streamed entity without a declared content length, like an HTTP/2 request without content-length
      val data = Source(List.fill(10)(ByteString("0123456789"))) // 100 bytes
      val entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, data)
      val thrown = Await.result(Unmarshal(entity).to[ByteString].failed, 3.seconds.dilated)
      thrown shouldBe a[EntityStreamSizeException]
    }
    "collect a streamed entity that stays within max-to-strict-bytes" in {
      val data = Source(List(ByteString("hello"), ByteString(" world"))) // 11 bytes
      val entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, data)
      Await.result(Unmarshal(entity).to[String], 3.seconds.dilated) shouldEqual "hello world"
    }
    "fail when a Default entity declares a length over max-to-strict-bytes" in {
      collectFailure(default) shouldBe a[EntityStreamSizeException]
    }
    "fail when a CloseDelimited entity exceeds max-to-strict-bytes" in {
      collectFailure(closeDelimited) shouldBe a[EntityStreamSizeException]
    }
    "keep a size limit of the entity that is lower than max-to-strict-bytes" in {
      val entity = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source(List(ByteString("0123456789"), ByteString("ab"))))
      collectFailure(entity.withSizeLimit(8)) shouldBe a[EntityStreamSizeException]
      collect(entity) shouldEqual ByteString("0123456789ab")
    }
    "keep a size limit of the entity that is higher than max-to-strict-bytes" in {
      collect(chunked.withSizeLimit(1000)).size shouldEqual 100
      collect(default.withSizeLimit(1000)).size shouldEqual 100
      collect(closeDelimited.withSizeLimit(1000)).size shouldEqual 100
    }
    "keep the latest size limit of the entity" in {
      collect(chunked.withSizeLimit(8).withSizeLimit(1000)).size shouldEqual 100
      collectFailure(chunked.withSizeLimit(1000).withSizeLimit(50)) shouldBe a[EntityStreamSizeException]
    }
    "not limit an entity marked with withoutSizeLimit" in {
      collect(chunked.withoutSizeLimit).size shouldEqual 100
      collect(default.withoutSizeLimit).size shouldEqual 100
      collect(closeDelimited.withoutSizeLimit).size shouldEqual 100
      collect(chunked.withSizeLimit(8).withoutSizeLimit).size shouldEqual 100
    }
    "apply max-to-strict-bytes after a transformation of an entity with a size limit" in {
      // the transformed entity has no size limit of its own
      collectFailure(chunked.withSizeLimit(1000).transformDataBytes(Flow[ByteString])) shouldBe a[EntityStreamSizeException]
      collect(chunked.withSizeLimit(1000).transformDataBytes(Flow[ByteString]).withSizeLimit(1000)).size shouldEqual 100
    }
    "keep the earlier size limit of an entity after a transformation" in {
      // 12 bytes: below max-to-strict-bytes, above the earlier limit of 8
      val small = HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source(List(ByteString("0123456789"), ByteString("ab"))))
      collectFailure(small.withSizeLimit(8).transformDataBytes(Flow[ByteString])) shouldBe a[EntityStreamSizeException]
      // a later withSizeLimit or withoutSizeLimit replaces the earlier limit
      collect(small.withSizeLimit(8).transformDataBytes(Flow[ByteString]).withSizeLimit(1000)).size shouldEqual 12
      collect(small.withSizeLimit(8).transformDataBytes(Flow[ByteString]).withoutSizeLimit).size shouldEqual 12
    }
    "with an explicit maxBytes" - {
      def collectWith(maxBytes: Long, entity: HttpEntity): ByteString =
        Await.result(Unmarshaller.limitedByteStringUnmarshaller(maxBytes)(entity), 3.seconds.dilated)
      def failureWith(maxBytes: Long, entity: HttpEntity): Throwable =
        Await.result(Unmarshaller.limitedByteStringUnmarshaller(maxBytes)(entity).failed, 3.seconds.dilated)

      "collect beyond max-to-strict-bytes" in {
        collectWith(100, chunked).size shouldEqual 100
        collectWith(100, default).size shouldEqual 100
        collectWith(100, closeDelimited).size shouldEqual 100
        collectWith(100, HttpEntity(ByteString("0123456789" * 10))).size shouldEqual 100
      }
      "fail for an entity larger than maxBytes" in {
        failureWith(99, chunked) shouldBe a[EntityStreamSizeException]
        failureWith(99, default) shouldBe EntityStreamSizeException(99, Some(100))
        failureWith(99, closeDelimited) shouldBe a[EntityStreamSizeException]
        failureWith(99, HttpEntity(ByteString("0123456789" * 10))) shouldBe EntityStreamSizeException(99, Some(100))
      }
      "fail for an entity larger than maxBytes, even without a size limit of its own" in {
        failureWith(50, chunked.withoutSizeLimit) shouldBe a[EntityStreamSizeException]
        failureWith(50, chunked.withSizeLimit(1000)) shouldBe a[EntityStreamSizeException]
      }
      "keep a lower size limit of the entity" in {
        failureWith(1000, chunked.withSizeLimit(50)) shouldBe EntityStreamSizeException(50)
        failureWith(1000, default.withSizeLimit(50)) shouldBe EntityStreamSizeException(50, Some(100))
      }
      "apply to the derived unmarshallers" in {
        def entity = HttpEntity.Chunked.fromData(
          ContentTypes.`application/x-www-form-urlencoded`,
          Source(List.fill(9)(ByteString("a=12&b=34&")) :+ ByteString("a=12&b=345")))
        Await.result(Unmarshaller.limitedStringUnmarshaller(100)(entity), 3.seconds.dilated).length shouldEqual 100
        Await.result(Unmarshaller.limitedByteArrayUnmarshaller(100)(entity), 3.seconds.dilated).length shouldEqual 100
        Await.result(Unmarshaller.limitedCharArrayUnmarshaller(100)(entity), 3.seconds.dilated).length shouldEqual 100
        Await.result(Unmarshaller.limitedUrlEncodedFormDataUnmarshaller(100)(entity), 3.seconds.dilated).fields.size shouldEqual 20

        Await.result(Unmarshaller.limitedStringUnmarshaller(99)(entity).failed, 3.seconds.dilated) shouldBe a[EntityStreamSizeException]
        Await.result(Unmarshaller.limitedByteArrayUnmarshaller(99)(entity).failed, 3.seconds.dilated) shouldBe a[EntityStreamSizeException]
        Await.result(Unmarshaller.limitedCharArrayUnmarshaller(99)(entity).failed, 3.seconds.dilated) shouldBe a[EntityStreamSizeException]
        Await.result(Unmarshaller.limitedUrlEncodedFormDataUnmarshaller(99)(entity).failed, 3.seconds.dilated) shouldBe a[EntityStreamSizeException]
      }
    }
    "keep the size limit of an entity after the engine wraps its stream" in {
      import akka.http.impl.util.StreamUtils
      collect(HttpEntity.captureTermination(chunked.withSizeLimit(1000))._1).size shouldEqual 100
      collect(HttpEntity.captureTermination(default.withSizeLimit(1000))._1).size shouldEqual 100
      collect(HttpEntity.captureTermination(closeDelimited.withoutSizeLimit)._1).size shouldEqual 100
      collect(StreamUtils.transformEntityStream(chunked.withSizeLimit(1000), StreamUtils.CaptureMaterializationAndTerminationOp)._1).size shouldEqual 100
      collectFailure(HttpEntity.captureTermination(chunked.withSizeLimit(8))._1) shouldEqual EntityStreamSizeException(8)
      collect(HttpEntity.captureTermination(chunked.withSizeLimit(1000))._1.withSizeLimit(1000)).size shouldEqual 100
      collectFailure(HttpEntity.captureTermination(chunked.withSizeLimit(1000))._1.withSizeLimit(50)) shouldEqual EntityStreamSizeException(50)
    }
    "apply max-to-strict-bytes to a wrapped entity without a size limit" in {
      collectFailure(HttpEntity.captureTermination(chunked)._1) shouldBe a[EntityStreamSizeException]
    }
    "with an explicit limit and content type ranges" in {
      def form = HttpEntity.Chunked.fromData(ContentTypes.`application/x-www-form-urlencoded`, Source(List.fill(10)(ByteString("a=1234567&"))))
      val um = Unmarshaller.limitedUrlEncodedFormDataUnmarshaller(100, MediaTypes.`application/x-www-form-urlencoded`, MediaTypes.`text/plain`)
      Await.result(um(form), 3.seconds.dilated).fields.size shouldEqual 11
      Await.result(um(chunked), 3.seconds.dilated).fields.size shouldEqual 1
      Await.result(Unmarshaller.limitedUrlEncodedFormDataUnmarshaller(100, MediaTypes.`text/csv`)(form).failed, 3.seconds.dilated) shouldBe a[Unmarshaller.UnsupportedContentTypeException]
    }
    "return a strict entity directly, it is already in memory" in {
      val strict = HttpEntity(ByteString("0123456789abcdefghij")) // 20 bytes, over the limit
      Await.result(Unmarshal(strict).to[ByteString], 3.seconds.dilated).size shouldEqual 20
    }
  }

  override protected def afterAll(): Unit = {
    Await.ready(system.terminate(), 5.seconds.dilated)
    super.afterAll()
  }
}
