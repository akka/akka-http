/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.unmarshalling

import akka.annotation.InternalApi
import akka.util.ByteString
import akka.http.scaladsl.util.FastFuture
import akka.http.scaladsl.model._
import akka.http.impl.settings.ParserSettingsImpl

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
    PredefinedFromEntityUnmarshallers.formDataFrom(stringUnmarshaller, ranges)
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

  /** INTERNAL API */
  @InternalApi
  private[unmarshalling] def formDataFrom(strings: FromEntityUnmarshaller[String], ranges: Seq[ContentTypeRange]): FromEntityUnmarshaller[FormData] =
    strings.forContentTypes(ranges: _*).mapWithInput { (entity, string) =>
      if (entity.isKnownEmpty) FormData.Empty
      else {
        try FormData(Uri.Query(string, Unmarshaller.bestUnmarshallingCharsetFor(entity).nioCharset))
        catch {
          case IllegalUriException(info) =>
            throw new IllegalArgumentException(info.formatPretty.replace("Query,", "form content,"))
        }
      }
    }
}
