/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.unmarshalling

import akka.annotation.InternalApi
import akka.util.ByteString
import akka.http.scaladsl.util.FastFuture
import akka.http.scaladsl.util.FastFuture._
import akka.http.scaladsl.model._
import akka.http.impl.settings.ParserSettingsImpl
import akka.http.scaladsl.settings.ParserSettings

trait PredefinedFromEntityUnmarshallers extends MultipartUnmarshallers {

  implicit def byteStringUnmarshaller: FromEntityUnmarshaller[ByteString] =
    Unmarshaller.withMaterializer(_ => implicit mat => {
      case HttpEntity.Strict(_, data) => FastFuture.successful(data)
      case entity =>
        // max-to-strict-bytes only applies when the entity has no size limit of its own
        val defaultMaxBytes = ParserSettingsImpl(mat.system).maxToStrictBytes
        HttpEntity.dataBytesWithDefaultSizeLimit(entity, defaultMaxBytes).runFold(ByteString.empty)(_ ++ _)
    })

  implicit def byteArrayUnmarshaller: FromEntityUnmarshaller[Array[Byte]] =
    PredefinedFromEntityUnmarshallers.byteArrayFrom(byteStringUnmarshaller)

  implicit def charArrayUnmarshaller: FromEntityUnmarshaller[Array[Char]] =
    PredefinedFromEntityUnmarshallers.charArrayFrom(byteStringUnmarshaller)

  implicit def stringUnmarshaller: FromEntityUnmarshaller[String] =
    PredefinedFromEntityUnmarshallers.stringFrom(byteStringUnmarshaller)

  implicit def defaultUrlEncodedFormDataUnmarshaller: FromEntityUnmarshaller[FormData] =
    urlEncodedFormDataUnmarshaller(MediaTypes.`application/x-www-form-urlencoded`)
  def urlEncodedFormDataUnmarshaller(ranges: ContentTypeRange*): FromEntityUnmarshaller[FormData] =
    PredefinedFromEntityUnmarshallers.formDataFrom(stringUnmarshaller, ranges, null)

  /**
   * Unmarshals `application/x-www-form-urlencoded` entities and rejects those with more fields
   * than `parserSettings.maxFormFieldCount`. Only that setting comes from `parserSettings`. Collecting
   * the entity still uses `max-to-strict-bytes` from `akka.http.parsing`.
   */
  def urlEncodedFormDataUnmarshaller(parserSettings: ParserSettings, ranges: ContentTypeRange*): FromEntityUnmarshaller[FormData] =
    PredefinedFromEntityUnmarshallers.formDataFrom(stringUnmarshaller, ranges, parserSettings)
}

object PredefinedFromEntityUnmarshallers extends PredefinedFromEntityUnmarshallers {

  /**
   * INTERNAL API
   */
  @InternalApi
  private[unmarshalling] def limitedByteString(maxBytes: Long): FromEntityUnmarshaller[ByteString] = {
    require(maxBytes >= 0, "maxBytes must not be negative")
    Unmarshaller.withMaterializer(_ => implicit mat => {
      case HttpEntity.Strict(_, data) =>
        if (data.length > maxBytes) FastFuture.failed(EntityStreamSizeException(maxBytes, Some(data.length.toLong)))
        else FastFuture.successful(data)
      case entity =>
        HttpEntity.dataBytesWithSizeLimit(entity, maxBytes).runFold(ByteString.empty)(_ ++ _)
    })
  }

  /** INTERNAL API */
  @InternalApi
  private[unmarshalling] def byteArrayFrom(bytes: FromEntityUnmarshaller[ByteString]): FromEntityUnmarshaller[Array[Byte]] =
    bytes.map(_.toArray[Byte])

  /** INTERNAL API */
  @InternalApi
  private[unmarshalling] def charArrayFrom(bytes: FromEntityUnmarshaller[ByteString]): FromEntityUnmarshaller[Array[Char]] =
    bytes mapWithInput { (entity, bytes) =>
      if (entity.isKnownEmpty) Array.emptyCharArray
      else {
        val charBuffer = Unmarshaller.bestUnmarshallingCharsetFor(entity).nioCharset.decode(bytes.asByteBuffer)
        val array = new Array[Char](charBuffer.length())
        charBuffer.get(array)
        array
      }
    }

  /** INTERNAL API */
  @InternalApi
  private[unmarshalling] def stringFrom(bytes: FromEntityUnmarshaller[ByteString]): FromEntityUnmarshaller[String] =
    bytes mapWithInput { (entity, bytes) =>
      if (entity.isKnownEmpty) ""
      else bytes.decodeString(Unmarshaller.bestUnmarshallingCharsetFor(entity).nioCharset)
    }

  /**
   * INTERNAL API
   *
   * `parserSettings == null` uses the actor system's settings, which are cached.
   */
  @InternalApi
  private[unmarshalling] def formDataFrom(strings: FromEntityUnmarshaller[String], ranges: Seq[ContentTypeRange], parserSettings: ParserSettings): FromEntityUnmarshaller[FormData] =
    Unmarshaller.withMaterializer { implicit ec => implicit mat => (entity: HttpEntity) =>
      val maxFormFieldCount = Option(parserSettings).getOrElse(ParserSettingsImpl(mat.system)).maxFormFieldCount
      strings.forContentTypes(ranges: _*).apply(entity).fast.map { string =>
        if (entity.isKnownEmpty) FormData.Empty
        else {
          // count before parsing so that the fields of an oversized form are not built
          if (string.count(_ == '&') + 1 > maxFormFieldCount)
            throw new IllegalArgumentException(
              s"form content contains more than the configured limit of $maxFormFieldCount form fields")
          try FormData(Uri.Query(string, Unmarshaller.bestUnmarshallingCharsetFor(entity).nioCharset))
          catch {
            case IllegalUriException(info) =>
              throw new IllegalArgumentException(info.formatPretty.replace("Query,", "form content,"))
          }
        }
      }
    }
}
