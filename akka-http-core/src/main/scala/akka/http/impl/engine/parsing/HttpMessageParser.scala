/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.parsing

import javax.net.ssl.SSLSession

import akka.stream.TLSProtocol._

import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer
import akka.parboiled2.CharUtils
import akka.util.ByteString
import akka.http.impl.model.parser.CharacterClasses
import akka.http.scaladsl.settings.ParserSettings
import akka.http.scaladsl.model.{ ParsingException => _, _ }
import headers._
import HttpProtocols._
import ParserOutput._
import akka.annotation.InternalApi
import akka.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode

/**
 * INTERNAL API
 *
 * Common logic for http request and response message parsing
 */
@InternalApi
private[http] trait HttpMessageParser[Output >: MessageOutput <: ParserOutput] {

  import HttpMessageParser._

  // Either:
  //   - null: currently no output
  //   - Output: one output element
  //   - ListBuffer: several output elements
  private[this] var result: AnyRef = null
  private[this] var state: ByteString => StateResult = startNewMessage(_, 0)
  private[this] var protocol: HttpProtocol = `HTTP/1.1`
  protected var completionHandling: CompletionHandling = CompletionOk
  protected var terminated = false

  private[this] var lastSession: SSLSession = null // used to prevent having to recreate header on each message
  private[this] var tlsSessionInfoHeader: `Tls-Session-Info` = null

  protected def settings: ParserSettings
  protected def headerParser: HttpHeaderParser
  protected def isResponseParser: Boolean
  /** invoked if the specified protocol is unknown */
  protected def onBadProtocol(input: ByteString): Nothing
  protected def parseMessage(input: ByteString, offset: Int): HttpMessageParser.StateResult
  protected def parseEntity(headers: List[HttpHeader], protocol: HttpProtocol, input: ByteString, bodyStart: Int,
                            clh: Option[`Content-Length`], cth: Option[`Content-Type`], isChunked: Boolean,
                            expect100continue: Boolean, hostHeaderPresent: Boolean, closeAfterResponseCompletion: Boolean,
                            sslSession: SSLSession): HttpMessageParser.StateResult

  protected final def initialHeaderBuffer: ListBuffer[HttpHeader] =
    if (settings.includeTlsSessionInfoHeader && tlsSessionInfoHeader != null) new ListBuffer() += tlsSessionInfoHeader
    else new ListBuffer()

  final def parseSessionBytes(input: SessionBytes): Output = {
    if (input.session ne lastSession) {
      lastSession = input.session
      tlsSessionInfoHeader = `Tls-Session-Info`(input.session)
    }
    parseBytes(input.bytes)
  }
  final def parseBytes(input: ByteString): Output = {
    @tailrec def run(next: ByteString => StateResult): StateResult =
      (try next(input)
      catch {
        case e: ParsingException => failMessageStart(e.status, e.info)
        case NotEnoughDataException =>
          // we are missing a try/catch{continue} wrapper somewhere
          throw new IllegalStateException("unexpected NotEnoughDataException", NotEnoughDataException)
        case IllegalHeaderException(error) =>
          failMessageStart(StatusCodes.BadRequest, error)
      }) match {
        case Trampoline(x) => run(x)
        case x             => x
      }

    if (result ne null) throw new IllegalStateException("Unexpected `onPush`")
    run(state)
    doPull()
  }

  protected final def doPull(): Output =
    result match {
      case null => if (terminated) StreamEnd else NeedMoreData
      case buffer: ListBuffer[Output @unchecked] =>
        val head = buffer.head
        buffer.remove(0) // faster than `ListBuffer::drop`
        if (buffer.isEmpty) result = null
        head
      case ele: Output @unchecked =>
        result = null
        ele
      case _ => throw new IllegalArgumentException("Unexpected result") // compiler completeness check pleaser
    }

  protected final def shouldComplete(): Boolean = {
    completionHandling() match {
      case Some(x) => emit(x)
      case None    => // nothing to do
    }
    terminated = true
    result eq null
  }

  protected final def startNewMessage(input: ByteString, offset: Int): StateResult = {
    if (offset < input.length) setCompletionHandling(CompletionIsMessageStartError)
    try parseMessage(input, offset)
    catch { case NotEnoughDataException => continue(input, offset)(startNewMessage) }
  }

  // Trampolines when more input follows, so many messages in one buffer do not grow the stack.
  protected final def startNextMessage(input: ByteString, offset: Int): StateResult =
    if (offset < input.length) Trampoline(_ => startNewMessage(input, offset))
    else startNewMessage(input, offset)

  protected final def parseProtocol(input: ByteString, cursor: Int): Int = {
    def c(ix: Int) = byteChar(input, cursor + ix)
    if (c(0) == 'H' && c(1) == 'T' && c(2) == 'T' && c(3) == 'P' && c(4) == '/' && c(5) == '1' && c(6) == '.') {
      protocol = c(7) match {
        case '0' => `HTTP/1.0`
        case '1' => `HTTP/1.1`
        case _   => onBadProtocol(input.drop(cursor))
      }
      cursor + 8
    } else onBadProtocol(input.drop(cursor))
  }

  /**
   * @param ch connection header
   * @param clh content-length
   * @param cth content-type
   * @param teh transfer-encoding
   * @param e100c expect 100 continue
   * @param hh host header seen
   */
  @tailrec protected final def parseHeaderLines(input: ByteString, lineStart: Int, headers: ListBuffer[HttpHeader] = initialHeaderBuffer,
                                                headerCount: Int = 0, ch: Option[Connection] = None,
                                                clh: Option[`Content-Length`] = None, cth: Option[`Content-Type`] = None,
                                                isChunked: Boolean = false, e100c: Boolean = false,
                                                hh: Boolean = false): StateResult =
    if (headerCount < settings.maxHeaderCount) {
      var lineEnd = 0
      val resultHeader =
        try {
          lineEnd = headerParser.parseHeaderLine(input, lineStart)()
          headerParser.resultHeader
        } catch {
          case NotEnoughDataException => null
        }
      resultHeader match {
        case null => continue(input, lineStart)(parseHeaderLinesAux(headers, headerCount, ch, clh, cth, isChunked, e100c, hh))

        case EmptyHeader =>
          val close = HttpMessage.connectionCloseExpected(protocol, ch)
          setCompletionHandling(CompletionIsEntityStreamError)
          parseEntity(headers.toList, protocol, input, lineEnd, clh, cth, isChunked, e100c, hh, close, lastSession)

        case h: `Content-Length` => clh match {
          case None      => parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, Some(h), cth, isChunked, e100c, hh)
          case Some(`h`) => parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
          case _         => failMessageStart("HTTP message must not contain more than one Content-Length header")
        }
        case h: `Content-Type` => cth match {
          case None =>
            parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, Some(h), isChunked, e100c, hh)
          case Some(`h`) =>
            parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
          case Some(`Content-Type`(ContentTypes.`NoContentType`)) => // never encountered except when parsing conflicting headers (see below)
            parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
          case Some(x) =>
            import ConflictingContentTypeHeaderProcessingMode._
            settings.conflictingContentTypeHeaderProcessingMode match {
              case Error         => failMessageStart("HTTP message must not contain more than one Content-Type header")
              case First         => parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
              case Last          => parseHeaderLines(input, lineEnd, headers += x, headerCount + 1, ch, clh, Some(h), isChunked, e100c, hh)
              case NoContentType => parseHeaderLines(input, lineEnd, headers += x += h, headerCount + 1, ch, clh, Some(`Content-Type`(ContentTypes.`NoContentType`)), isChunked, e100c, hh)
            }
        }
        case h: `Transfer-Encoding` =>
          if (!isChunked) {
            h.encodings match {
              case Seq(TransferEncodings.chunked) =>
                // A single chunked is the only one we support
                parseHeaderLines(input, lineEnd, headers, headerCount + 1, ch, clh, cth, isChunked = true, e100c, hh)
              case Seq(unknown) =>
                failMessageStart(s"Unsupported Transfer-Encoding '${unknown.name}'")
              case _ =>
                failMessageStart("Multiple Transfer-Encoding entries not supported")

            }
          } else {
            // only allow one 'chunked'
            failMessageStart("Multiple Transfer-Encoding entries not supported")
          }
        case h: RawHeader if h.lowercaseName == "transfer-encoding" =>
          failMessageStart("Illegal Transfer-Encoding header")
        case h: Connection => ch match {
          case None    => parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, Some(h), clh, cth, isChunked, e100c, hh)
          case Some(x) => parseHeaderLines(input, lineEnd, headers, headerCount + 1, Some(x append h.tokens), clh, cth, isChunked, e100c, hh)
        }
        case h: Host =>
          if (!hh || isResponseParser) parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh = true)
          else failMessageStart("HTTP message must not contain more than one Host header")

        case h: Expect => parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c = true, hh)

        case h         => parseHeaderLines(input, lineEnd, headers += h, headerCount + 1, ch, clh, cth, isChunked, e100c, hh)
      }
    } else failMessageStart(s"HTTP message contains more than the configured limit of ${settings.maxHeaderCount} headers")

  // work-around for compiler complaining about non-tail-recursion if we inline this method
  private def parseHeaderLinesAux(headers: ListBuffer[HttpHeader], headerCount: Int, ch: Option[Connection],
                                  clh: Option[`Content-Length`], cth: Option[`Content-Type`], isChunked: Boolean,
                                  e100c: Boolean, hh: Boolean)(input: ByteString, lineStart: Int): StateResult =
    parseHeaderLines(input, lineStart, headers, headerCount, ch, clh, cth, isChunked, e100c, hh)

  protected final def parseFixedLengthBody(
    remainingBodyBytes: Long,
    isLastMessage:      Boolean)(input: ByteString, bodyStart: Int): StateResult = {
    val remainingInputBytes = input.length - bodyStart
    if (remainingInputBytes > 0) {
      if (remainingInputBytes < remainingBodyBytes) {
        emit(EntityPart(input.drop(bodyStart).compact))
        continue(parseFixedLengthBody(remainingBodyBytes - remainingInputBytes, isLastMessage))
      } else {
        val offset = bodyStart + remainingBodyBytes.toInt
        emit(EntityPart(input.slice(bodyStart, offset).compact))
        emit(MessageEnd)
        setCompletionHandling(CompletionOk)
        if (isLastMessage) terminate()
        else startNewMessage(input, offset)
      }
    } else continue(input, bodyStart)(parseFixedLengthBody(remainingBodyBytes, isLastMessage))
  }

  protected final def parseChunk(input: ByteString, offset: Int, isLastMessage: Boolean, totalBytesRead: Long): StateResult =
    parseChunkSize(input, offset, isLastMessage, totalBytesRead, 0L, sizeStarted = false, sizeAfterWsp = false, sizeLineLength = 0)

  // Progress of the current parseChunkSize call. Fields save three reference cells per call. They are safe because the
  // next chunk, and the next message when input remains, are reached through a Trampoline, so no nested call runs
  // between the writes and the read in the catch.
  private[this] var sizeCursor = 0
  private[this] var sizeValue = 0L
  private[this] var sizeWsp = false

  // `sizeSoFar`, `sizeStarted`, `sizeAfterWsp` and `sizeLineLength` carry the chunk size line parsed on earlier reads, so each read continues where the last stopped.
  private def parseChunkSize(input: ByteString, offset: Int, isLastMessage: Boolean, totalBytesRead: Long, sizeSoFar: Long, sizeStarted: Boolean, sizeAfterWsp: Boolean, sizeLineLength: Int): StateResult = {
    sizeCursor = offset
    sizeValue = sizeSoFar
    sizeWsp = sizeAfterWsp
    def parseChunkBody(chunkSize: Int, extension: String, cursor: Int): StateResult =
      if (chunkSize > 0) parseChunkData(input, isLastMessage, totalBytesRead, chunkSize, extension, cursor)
      else parseChunkTrailer(input, isLastMessage, extension, cursor)

    // Validates RFC 9112 chunk-ext: *( BWS ";" BWS token [ BWS "=" BWS ( token / quoted-string ) ] )
    @tailrec def parseChunkExtensions(chunkSize: Int, cursor: Int, startIx: Int, state: Int): StateResult =
      if (cursor - startIx <= settings.maxChunkExtLength) {
        import CharacterClasses.{ WSP, tchar }
        val c = byteChar(input, cursor)
        // after a complete name or value
        def afterItem(ws: Int) =
          if (WSP(c)) ws else if (c == ';') ExtNameStart else if (c == '\r') ExtEol else if (c == '\n') ExtBareLf else ExtIllegal
        val nextState = state match {
          case ExtNameStart  => if (WSP(c)) ExtNameStart else if (tchar(c)) ExtName else ExtIllegal
          case ExtName       => if (tchar(c)) ExtName else if (c == '=') ExtValueStart else afterItem(ExtAfterName)
          case ExtAfterName  => if (c == '=') ExtValueStart else afterItem(ExtAfterName)
          case ExtValueStart => if (WSP(c)) ExtValueStart else if (c == '"') ExtQuoted else if (tchar(c)) ExtToken else ExtIllegal
          case ExtToken      => if (tchar(c)) ExtToken else afterItem(ExtAfterValue)
          case ExtAfterValue => afterItem(ExtAfterValue)
          case ExtQuoted     => if (c == '"') ExtAfterValue else if (c == '\\') ExtEscaped else if (isQuotedChar(c)) ExtQuoted else ExtIllegal
          case ExtEscaped    => if (isQuotedChar(c)) ExtQuoted else ExtIllegal
        }
        nextState match {
          case ExtIllegal => failEntityStream(s"Illegal character '${escape(c)}' in chunk extension")
          case ExtBareLf  => failEntityStream("Illegal chunk framing: bare LF after chunk extensions, CRLF required")
          case ExtEol =>
            if (byteChar(input, cursor + 1) == '\n') parseChunkBody(chunkSize, asciiString(input, startIx, cursor), cursor + 2)
            else failEntityStream("Illegal character '\\r' in chunk extension")
          case _ => parseChunkExtensions(chunkSize, cursor + 1, startIx, nextState)
        }
      } else failEntityStream(s"HTTP chunk extension length exceeds configured limit of ${settings.maxChunkExtLength} characters")

    def started(cursor: Int) = sizeStarted || cursor > offset

    // 16 covers the 8 hex digits of the largest possible max-chunk-size plus some padding, whatever the extension limit is
    val maxSizeLineLength = math.max(settings.maxChunkExtLength, 16)

    // whitespace is only tolerated after the size digits (issue #1812)
    @tailrec def parseSize(cursor: Int, size: Long, afterWsp: Boolean): StateResult =
      if (sizeLineLength + cursor - offset > maxSizeLineLength)
        failEntityStream(s"HTTP chunk size line exceeds the limit of $maxSizeLineLength characters")
      else if (size <= settings.maxChunkSize) {
        sizeCursor = cursor
        sizeValue = size
        sizeWsp = afterWsp
        byteChar(input, cursor) match {
          case c if CharacterClasses.HEXDIG(c) && !afterWsp => parseSize(cursor + 1, size * 16 + CharUtils.hexValue(c), afterWsp = false)
          case ';' if started(cursor) => parseChunkExtensions(size.toInt, cursor + 1, cursor + 1, ExtNameStart)
          case '\r' if started(cursor) && byteChar(input, cursor + 1) == '\n' => parseChunkBody(size.toInt, "", cursor + 2)
          case '\n' if started(cursor) => failEntityStream("Illegal chunk framing: bare LF after chunk size, CRLF required")
          case c if started(cursor) && CharacterClasses.WSP(c) => parseSize(cursor + 1, size, afterWsp = true)
          case c => failEntityStream(s"Illegal character '${escape(c)}' in chunk start")
        }
      } else failEntityStream(s"HTTP chunk size exceeds the configured limit of ${settings.maxChunkSize} bytes")

    try parseSize(offset, sizeSoFar, sizeAfterWsp)
    catch {
      case NotEnoughDataException =>
        continue(input, sizeCursor)(parseChunkSize(_, _, isLastMessage, totalBytesRead, sizeValue, started(sizeCursor), sizeWsp, sizeLineLength + sizeCursor - offset))
    }
  }

  // Waits for the chunk data and its terminator. The size line and extensions are parsed only once, each read just checks the chunk end.
  private def parseChunkData(input: ByteString, isLastMessage: Boolean, totalBytesRead: Long, chunkSize: Int, extension: String, cursor: Int): StateResult = {
    val chunkBodyEnd = cursor + chunkSize
    // Later reads call parseChunkData without a NotEnoughDataException catch, so its length checks must stay.
    def awaitMore() =
      continueUncompacted(input, cursor)(parseChunkData(_, isLastMessage, totalBytesRead, chunkSize, extension, _))
    def result(terminatorLen: Int) = {
      emit(EntityChunk(HttpEntity.Chunk(input.slice(cursor, chunkBodyEnd).compact, extension)))
      // The input holds one fragment per read, so the consumed prefix is dropped to keep later byte access cheap.
      Trampoline(_ => parseChunk(input.drop(chunkBodyEnd + terminatorLen), 0, isLastMessage, totalBytesRead + chunkSize))
    }
    if (input.length <= chunkBodyEnd) awaitMore()
    else byteChar(input, chunkBodyEnd) match {
      case '\r' =>
        if (input.length <= chunkBodyEnd + 1) awaitMore()
        else if (byteChar(input, chunkBodyEnd + 1) == '\n') result(2)
        else failEntityStream("Illegal chunk termination")
      case '\n' => failEntityStream("Illegal chunk termination: bare LF after chunk data, CRLF required")
      case _    => failEntityStream("Illegal chunk termination")
    }
  }

  // the header parser also accepts a bare LF inside an obs-fold, so every LF in the line needs a CR before it
  @tailrec private def hasBareLf(input: ByteString, lineStart: Int, ix: Int, end: Int): Boolean =
    if (ix >= end) false
    else if (byteChar(input, ix) == '\n' && (ix == lineStart || byteChar(input, ix - 1) != '\r')) true
    else hasBareLf(input, lineStart, ix + 1, end)

  @tailrec private def parseChunkTrailer(input: ByteString, isLastMessage: Boolean, extension: String, lineStart: Int,
                                         headers: List[HttpHeader] = Nil, headerCount: Int = 0): StateResult = {
    var errorInfo: ErrorInfo = null
    var needMoreData = false
    val lineEnd =
      try headerParser.parseHeaderLine(input, lineStart)()
      catch {
        case e: ParsingException =>
          errorInfo = e.info; 0
        case NotEnoughDataException => needMoreData = true; 0
      }
    if (needMoreData)
      continue(input, lineStart)(parseChunkTrailerAux(isLastMessage, extension, headers, headerCount))
    else if (errorInfo eq null) {
      if (hasBareLf(input, lineStart, lineStart, lineEnd))
        failEntityStream("Illegal chunk framing: bare LF in chunk trailer, CRLF required")
      else headerParser.resultHeader match {
        case EmptyHeader =>
          val lastChunk =
            if (extension.isEmpty && headers.isEmpty) HttpEntity.LastChunk else HttpEntity.LastChunk(extension, headers)
          emit(EntityChunk(lastChunk))
          emit(MessageEnd)
          setCompletionHandling(CompletionOk)
          if (isLastMessage) terminate()
          else startNextMessage(input, lineEnd)
        case header if headerCount < settings.maxHeaderCount =>
          parseChunkTrailer(input, isLastMessage, extension, lineEnd, header :: headers, headerCount + 1)
        case _ => failEntityStream(s"Chunk trailer contains more than the configured limit of ${settings.maxHeaderCount} headers")
      }
    } else failEntityStream(errorInfo)
  }

  // work-around for compiler complaining about non-tail-recursion if we inline this method
  private def parseChunkTrailerAux(isLastMessage: Boolean, extension: String, headers: List[HttpHeader], headerCount: Int)(input: ByteString, lineStart: Int): StateResult =
    parseChunkTrailer(input, isLastMessage, extension, lineStart, headers, headerCount)

  protected def emit(output: Output): Unit = result match {
    case null                                  => result = output
    case buffer: ListBuffer[Output @unchecked] => buffer += output
    case old: Output @unchecked =>
      val buffer = new ListBuffer[Output]
      buffer += old
      buffer += output
      result = buffer
    case _ => throw new IllegalArgumentException("Unexpected output") // compiler completeness check pleaser
  }

  // Buffers the unparsed rest of the input as one flat ByteString, so appending small pieces
  // does not build a long chain of fragments. The rest is bounded by the configured limits.
  protected final def continue(input: ByteString, offset: Int)(next: (ByteString, Int) => StateResult): StateResult =
    continueWith(input, offset, compactRest = true)(next)

  // Used while waiting for chunk data: copying the rest on every arrival would cost time
  // proportional to the chunk size.
  protected final def continueUncompacted(input: ByteString, offset: Int)(next: (ByteString, Int) => StateResult): StateResult =
    continueWith(input, offset, compactRest = false)(next)

  private def continueWith(input: ByteString, offset: Int, compactRest: Boolean)(next: (ByteString, Int) => StateResult): StateResult = {
    state =
      math.signum(offset - input.length) match {
        case -1 =>
          val remaining = input.drop(offset)
          val buffered = if (compactRest) remaining.compact else remaining
          more => next(buffered ++ more, 0)
        case 0 => next(_, 0)
        case 1 => throw new IllegalStateException
      }
    done()
  }

  protected final def continue(next: (ByteString, Int) => StateResult): StateResult = {
    state = next(_, 0)
    done()
  }

  protected final def failMessageStart(summary: String): StateResult = failMessageStart(summary, "")
  protected final def failMessageStart(summary: String, detail: String): StateResult = failMessageStart(StatusCodes.BadRequest, summary, detail)
  protected final def failMessageStart(status: StatusCode): StateResult = failMessageStart(status, status.defaultMessage)
  protected final def failMessageStart(status: StatusCode, summary: String, detail: String = ""): StateResult = failMessageStart(status, ErrorInfo(summary, detail))
  protected final def failMessageStart(status: StatusCode, info: ErrorInfo): StateResult = {
    emit(MessageStartError(status, info))
    setCompletionHandling(CompletionOk)
    terminate()
  }

  protected final def failEntityStream(summary: String): StateResult = failEntityStream(summary, "")
  protected final def failEntityStream(summary: String, detail: String): StateResult = failEntityStream(ErrorInfo(summary, detail))
  protected final def failEntityStream(info: ErrorInfo): StateResult = {
    emit(EntityStreamError(info))
    setCompletionHandling(CompletionOk)
    terminate()
  }

  protected final def terminate(): StateResult = {
    terminated = true
    done()
  }

  /**
   * Use [[continue]] or [[terminate]] to suspend or terminate processing.
   * Do not call this directly.
   */
  private def done(): StateResult = null // StateResult is a phantom type

  protected final def contentType(cth: Option[`Content-Type`]) = cth match {
    case Some(x) => x.contentType
    case None    => ContentTypes.`application/octet-stream`
  }

  protected final def emptyEntity(cth: Option[`Content-Type`]): StrictEntityCreator[Output, UniversalEntity] =
    StrictEntityCreator(if (cth.isDefined) HttpEntity.empty(cth.get.contentType) else HttpEntity.Empty)

  protected final def strictEntity(cth: Option[`Content-Type`], input: ByteString, bodyStart: Int,
                                   contentLength: Int): StrictEntityCreator[Output, UniversalEntity] =
    StrictEntityCreator(HttpEntity.Strict(contentType(cth), input.slice(bodyStart, bodyStart + contentLength)))

  protected final def defaultEntity[A <: ParserOutput](cth: Option[`Content-Type`], contentLength: Long) =
    StreamedEntityCreator[A, UniversalEntity] { entityParts =>
      val data = entityParts.collect {
        case EntityPart(bytes)       => bytes
        case EntityStreamError(info) => throw EntityStreamException(info)
      }
      HttpEntity.Default(contentType(cth), contentLength, data)
    }

  protected final def chunkedEntity[A <: ParserOutput](cth: Option[`Content-Type`]) =
    StreamedEntityCreator[A, RequestEntity] { entityChunks =>
      val chunks = entityChunks.collect {
        case EntityChunk(chunk)      => chunk
        case EntityStreamError(info) => throw EntityStreamException(info)
      }
      HttpEntity.Chunked(contentType(cth), chunks)
    }

  protected final def setCompletionHandling(completionHandling: CompletionHandling): Unit =
    this.completionHandling = completionHandling

}

/**
 * INTERNAL API
 */
@InternalApi
private[http] object HttpMessageParser {
  sealed trait StateResult // phantom type for ensuring soundness of our parsing method setup
  final case class Trampoline(f: ByteString => StateResult) extends StateResult

  private final val ExtNameStart = 0
  private final val ExtName = 1
  private final val ExtAfterName = 2
  private final val ExtValueStart = 3
  private final val ExtToken = 4
  private final val ExtAfterValue = 5
  private final val ExtQuoted = 6
  private final val ExtEscaped = 7
  private final val ExtEol = 8
  private final val ExtBareLf = 9
  private final val ExtIllegal = 10

  private def isQuotedChar(c: Char): Boolean = c == '\t' || c == ' ' || (c >= 0x21 && c <= 0x7e) || c >= 0x80

  type CompletionHandling = () => Option[ErrorOutput]
  val CompletionOk: CompletionHandling = () => None
  val CompletionIsMessageStartError: CompletionHandling =
    () => Some(ParserOutput.MessageStartError(StatusCodes.BadRequest, ErrorInfo("Illegal HTTP message start")))
  val CompletionIsEntityStreamError: CompletionHandling =
    () => Some(ParserOutput.EntityStreamError(ErrorInfo(
      "Entity stream truncation. The HTTP parser was receiving an entity when the underlying connection was " +
        "closed unexpectedly.")))
}
