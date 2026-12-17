/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.unmarshalling

import akka.util.ByteString
import akka.http.scaladsl.util.FastFuture
import akka.http.scaladsl.model._
import akka.http.impl.settings.ParserSettingsImpl

trait PredefinedFromEntityUnmarshallers extends MultipartUnmarshallers {

  implicit def byteStringUnmarshaller: FromEntityUnmarshaller[ByteString] =
    Unmarshaller.withMaterializer(_ => implicit mat => {
      case HttpEntity.Strict(_, data) => FastFuture.successful(data)
      case entity                     => entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
    })

  implicit def byteArrayUnmarshaller: FromEntityUnmarshaller[Array[Byte]] =
    byteStringUnmarshaller.map(_.toArray[Byte])

  implicit def charArrayUnmarshaller: FromEntityUnmarshaller[Array[Char]] =
    byteStringUnmarshaller mapWithInput { (entity, bytes) =>
      if (entity.isKnownEmpty) Array.emptyCharArray
      else {
        val charBuffer = Unmarshaller.bestUnmarshallingCharsetFor(entity).nioCharset.decode(bytes.asByteBuffer)
        val array = new Array[Char](charBuffer.length())
        charBuffer.get(array)
        array
      }
    }

  implicit def stringUnmarshaller: FromEntityUnmarshaller[String] =
    byteStringUnmarshaller mapWithInput { (entity, bytes) =>
      if (entity.isKnownEmpty) ""
      else bytes.decodeString(Unmarshaller.bestUnmarshallingCharsetFor(entity).nioCharset)
    }

  implicit def defaultUrlEncodedFormDataUnmarshaller: FromEntityUnmarshaller[FormData] =
    urlEncodedFormDataUnmarshaller(MediaTypes.`application/x-www-form-urlencoded`)
  def urlEncodedFormDataUnmarshaller(ranges: ContentTypeRange*): FromEntityUnmarshaller[FormData] =
    Unmarshaller.withMaterializer { implicit ec => implicit mat => (entity: HttpEntity) =>
      val maxFormFieldCount = ParserSettingsImpl(mat.system).maxFormFieldCount
      stringUnmarshaller.forContentTypes(ranges: _*).apply(entity).map { string =>
        if (entity.isKnownEmpty) FormData.Empty
        else {
          // Reject before building the query so a pathological field count cannot be buffered.
          val fieldCount = string.count(_ == '&') + 1
          if (fieldCount > maxFormFieldCount)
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

object PredefinedFromEntityUnmarshallers extends PredefinedFromEntityUnmarshallers
