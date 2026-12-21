/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.javadsl.unmarshalling

import java.util.concurrent.CompletionStage

import akka.actor.ClassicActorSystemProvider
import akka.annotation.InternalApi
import akka.http.impl.model.JavaQuery
import akka.http.impl.util.JavaMapping
import akka.http.impl.util.JavaMapping.Implicits._
import akka.http.javadsl.model._
import akka.http.scaladsl.model.{ ContentTypeRange, ContentTypes }
import akka.http.scaladsl.unmarshalling
import akka.http.scaladsl.unmarshalling.FromEntityUnmarshaller
import akka.http.scaladsl.unmarshalling.Unmarshaller.{ EnhancedFromEntityUnmarshaller, UnsupportedContentTypeException }
import akka.http.scaladsl.util.FastFuture
import akka.stream.{ Materializer, SystemMaterializer }
import akka.util.ByteString
import scala.annotation.nowarn

import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

object Unmarshaller extends akka.http.javadsl.unmarshalling.Unmarshallers {
  implicit def fromScala[A, B](scalaUnmarshaller: unmarshalling.Unmarshaller[A, B]): Unmarshaller[A, B] =
    scalaUnmarshaller

  /**
   * Safe downcasting of the output type of the unmarshaller to a superclass.
   *
   * Unmarshaller is covariant in B, i.e. if B2 is a subclass of B1,
   * then Unmarshaller[X,B2] is OK to use where Unmarshaller[X,B1] is expected.
   */
  private def downcast[A, B1, B2 <: B1](m: Unmarshaller[A, B2], target: Class[B1]): Unmarshaller[A, B1] = m.asInstanceOf[Unmarshaller[A, B1]]

  /**
   * Creates an unmarshaller from an asynchronous Java function.
   */
  override def async[A, B](f: java.util.function.Function[A, CompletionStage[B]]): Unmarshaller[A, B] =
    unmarshalling.Unmarshaller[A, B] { ctx => a => f(a).asScala
    }

  /**
   * Creates an unmarshaller from a Java function.
   */
  override def sync[A, B](f: java.util.function.Function[A, B]): Unmarshaller[A, B] =
    unmarshalling.Unmarshaller[A, B] { ctx => a => scala.concurrent.Future.successful(f.apply(a))
    }

  // format: OFF
  def entityToByteString: Unmarshaller[HttpEntity, ByteString] = unmarshalling.Unmarshaller.byteStringUnmarshaller
  def entityToByteArray: Unmarshaller[HttpEntity, Array[Byte]] = unmarshalling.Unmarshaller.byteArrayUnmarshaller
  def entityToCharArray: Unmarshaller[HttpEntity, Array[Char]] = unmarshalling.Unmarshaller.charArrayUnmarshaller
  def entityToString: Unmarshaller[HttpEntity, String]         = unmarshalling.Unmarshaller.stringUnmarshaller

  def entityToWwwUrlEncodedFormData: Unmarshaller[HttpEntity, FormData] = unmarshalling.Unmarshaller.defaultUrlEncodedFormDataUnmarshaller.map(scalaFormData => new FormData(JavaQuery(scalaFormData.fields)))
  /**
   * Like `entityToWwwUrlEncodedFormData()`, but rejects entities with more fields than `parserSettings.maxFormFieldCount`.
   * Only that setting comes from `parserSettings`. Collecting the entity still uses `max-to-strict-bytes` from `akka.http.parsing`.
   */
  def entityToWwwUrlEncodedFormData(parserSettings: akka.http.javadsl.settings.ParserSettings): Unmarshaller[HttpEntity, FormData] = unmarshalling.Unmarshaller.urlEncodedFormDataUnmarshaller(parserSettings.asInstanceOf[akka.http.scaladsl.settings.ParserSettings], akka.http.scaladsl.model.MediaTypes.`application/x-www-form-urlencoded`).map(scalaFormData => new FormData(JavaQuery(scalaFormData.fields)))

  /**
   * Like `entityToByteString()`, but collects at most `maxBytes` of the entity, instead of the default limit
   * `akka.http.parsing.max-to-strict-bytes`. A size limit on the entity itself, such as `max-content-length`
   * or one set with `withSizeLimit`, still applies as well.
   */
  def entityToByteString(maxBytes: Long): Unmarshaller[HttpEntity, ByteString] = unmarshalling.Unmarshaller.limitedByteStringUnmarshaller(maxBytes)
  /** Like `entityToByteArray()`, but collects at most `maxBytes` of the entity. See `entityToByteString(long)`. */
  def entityToByteArray(maxBytes: Long): Unmarshaller[HttpEntity, Array[Byte]] = unmarshalling.Unmarshaller.limitedByteArrayUnmarshaller(maxBytes)
  /** Like `entityToCharArray()`, but collects at most `maxBytes` of the entity. See `entityToByteString(long)`. */
  def entityToCharArray(maxBytes: Long): Unmarshaller[HttpEntity, Array[Char]] = unmarshalling.Unmarshaller.limitedCharArrayUnmarshaller(maxBytes)
  /** Like `entityToString()`, but collects at most `maxBytes` of the entity. See `entityToByteString(long)`. */
  def entityToString(maxBytes: Long): Unmarshaller[HttpEntity, String]         = unmarshalling.Unmarshaller.limitedStringUnmarshaller(maxBytes)
  /** Like `entityToWwwUrlEncodedFormData()`, but collects at most `maxBytes` of the entity. See `entityToByteString(long)`. */
  def entityToWwwUrlEncodedFormData(maxBytes: Long): Unmarshaller[HttpEntity, FormData] = unmarshalling.Unmarshaller.limitedUrlEncodedFormDataUnmarshaller(maxBytes).map(scalaFormData => new FormData(JavaQuery(scalaFormData.fields)))

  def entityToMultipartByteRangesUnmarshaller: Unmarshaller[HttpEntity, Multipart.ByteRanges] = downcast(unmarshalling.MultipartUnmarshallers.defaultMultipartByteRangesUnmarshaller, classOf[Multipart.ByteRanges])
  def entityToMultipartFormData: Unmarshaller[HttpEntity, Multipart.FormData]                 = downcast(unmarshalling.MultipartUnmarshallers.multipartFormDataUnmarshaller, classOf[Multipart.FormData])
  // format: ON

  val requestToEntity: Unmarshaller[HttpRequest, RequestEntity] =
    unmarshalling.Unmarshaller.strict[HttpRequest, RequestEntity](_.entity)

  def forMediaType[B](t: MediaType, um: Unmarshaller[HttpEntity, B]): Unmarshaller[HttpEntity, B] = {
    unmarshalling.Unmarshaller.withMaterializer[HttpEntity, B] { implicit ex => implicit mat => jEntity => {
      val entity = jEntity.asScala
      val mediaType = t.asScala
      if (entity.contentType == ContentTypes.NoContentType || mediaType.matches(entity.contentType.mediaType)) {
        um.asScala(entity)
      } else FastFuture.failed(UnsupportedContentTypeException(Some(entity.contentType), ContentTypeRange(t.toRange.asScala)))
    }
    }
  }

  def forMediaTypes[B](types: java.lang.Iterable[MediaType], um: Unmarshaller[HttpEntity, B]): Unmarshaller[HttpEntity, B] = {
    val u: FromEntityUnmarshaller[B] = um.asScala
    val theTypes: Seq[akka.http.scaladsl.model.ContentTypeRange] = types.asScala.toSeq.map { media =>
      akka.http.scaladsl.model.ContentTypeRange(media.asScala)
    }
    u.forContentTypes(theTypes: _*)
  }

  override def firstOf[A, B](u1: Unmarshaller[A, B], u2: Unmarshaller[A, B]): Unmarshaller[A, B] = {
    unmarshalling.Unmarshaller.firstOf(u1.asScala, u2.asScala)
  }

  override def firstOf[A, B](u1: Unmarshaller[A, B], u2: Unmarshaller[A, B], u3: Unmarshaller[A, B]): Unmarshaller[A, B] = {
    unmarshalling.Unmarshaller.firstOf(u1.asScala, u2.asScala, u3.asScala)
  }

  override def firstOf[A, B](u1: Unmarshaller[A, B], u2: Unmarshaller[A, B], u3: Unmarshaller[A, B], u4: Unmarshaller[A, B]): Unmarshaller[A, B] = {
    unmarshalling.Unmarshaller.firstOf(u1.asScala, u2.asScala, u3.asScala, u4.asScala)
  }

  override def firstOf[A, B](u1: Unmarshaller[A, B], u2: Unmarshaller[A, B], u3: Unmarshaller[A, B], u4: Unmarshaller[A, B], u5: Unmarshaller[A, B]): Unmarshaller[A, B] = {
    unmarshalling.Unmarshaller.firstOf(u1.asScala, u2.asScala, u3.asScala, u4.asScala, u5.asScala)
  }

  @nowarn("msg=parameter value mi in method adaptInputToJava is never used")
  private implicit def adaptInputToJava[JI, SI, O](um: unmarshalling.Unmarshaller[SI, O])(implicit mi: JavaMapping[JI, SI]): unmarshalling.Unmarshaller[JI, O] =
    um.asInstanceOf[unmarshalling.Unmarshaller[JI, O]] // since guarantee provided by existence of `mi`

}

trait UnmarshallerBase[-A, B]

/**
 * An unmarshaller transforms values of type A into type B.
 */
abstract class Unmarshaller[-A, B] extends UnmarshallerBase[A, B] {

  implicit def asScala: akka.http.scaladsl.unmarshalling.Unmarshaller[A, B]

  /** INTERNAL API */
  @InternalApi
  private[akka] def asScalaCastInput[I]: unmarshalling.Unmarshaller[I, B] = asScala.asInstanceOf[unmarshalling.Unmarshaller[I, B]]

  /**
   * Apply this Unmarshaller to the given value.
   */
  def unmarshal(value: A, ec: ExecutionContext, mat: Materializer): CompletionStage[B] = asScala.apply(value)(ec, mat).asJava

  /**
   * Apply this Unmarshaller to the given value. Uses the default materializer [[ExecutionContext]].
   * If you expect the marshalling to be heavy, it is suggested to provide a specialized context for those operations.
   */
  def unmarshal(value: A, mat: Materializer): CompletionStage[B] = unmarshal(value, mat.executionContext, mat)

  /**
   * Apply this Unmarshaller to the given value.
   */
  def unmarshal(value: A, ec: ExecutionContext, system: ClassicActorSystemProvider): CompletionStage[B] = unmarshal(value, ec, SystemMaterializer(system).materializer)

  /**
   * Apply this Unmarshaller to the given value. Uses the default materializer [[ExecutionContext]].
   * If you expect the marshalling to be heavy, it is suggested to provide a specialized context for those operations.
   */
  def unmarshal(value: A, system: ClassicActorSystemProvider): CompletionStage[B] = unmarshal(value, system.classicSystem.dispatcher, SystemMaterializer(system).materializer)

  /**
   * Transform the result `B` of this unmarshaller to a `C` producing a marshaller that turns `A`s into `C`s
   *
   * @return A new marshaller that can unmarshall instances of `A` into instances of `C`
   */
  def thenApply[C](f: java.util.function.Function[B, C]): Unmarshaller[A, C] = asScala.map(f.apply)

  def flatMap[C](f: java.util.function.Function[B, CompletionStage[C]]): Unmarshaller[A, C] =
    asScala.flatMap { ctx => mat => b => f.apply(b).asScala }

  def flatMap[C](u: Unmarshaller[_ >: B, C]): Unmarshaller[A, C] =
    asScala.flatMap { ctx => mat => b => u.asScala.apply(b)(ctx, mat) }

  // TODO not exposed for Java yet
  //  def mapWithInput[C](f: java.util.function.BiFunction[A, B, C]): Unmarshaller[A, C] =
  //    asScala.mapWithInput { case (a, b) => f.apply(a, b) }
  //
  //  def flatMapWithInput[C](f: java.util.function.BiFunction[A, B, CompletionStage[C]]): Unmarshaller[A, C] =
  //    asScala.flatMapWithInput { case (a, b) => f.apply(a, b).toScala }
}
