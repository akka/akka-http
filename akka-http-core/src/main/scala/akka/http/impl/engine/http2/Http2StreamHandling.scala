/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.annotation.InternalApi
import akka.http.impl.engine.http2.FrameEvent._
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode
import akka.http.impl.engine.rendering.DateHeaderRendering
import akka.http.scaladsl.model.{ AttributeKey, AttributeKeys, HttpEntity, HttpMethod, HttpMethods }
import akka.http.scaladsl.model.http2.PeerClosedStreamException
import akka.http.scaladsl.settings.Http2CommonSettings
import akka.macros.LogHelper
import akka.stream.scaladsl.{ Sink, Source }
import akka.stream.stage.{ GraphStageLogic, InHandler, OutHandler }
import akka.util.{ ByteString, OptionVal }

import scala.collection.mutable
import scala.util.control.{ NoStackTrace, NonFatal }

/**
 * INTERNAL API
 *
 * Handles HTTP/2 stream states
 * Accepts `FrameEvent`s from the network side and emits `ByteHttp2SubStream`s for streams
 * to be handled by the Akka HTTP layer.
 *
 * Mixed into the Http2ServerDemux graph logic.
 */
@InternalApi
private[http2] trait Http2StreamHandling extends GraphStageLogic with LogHelper { self =>
  import Http2StreamHandling.ResponseKind

  // required API from demux
  def isServer: Boolean
  def multiplexer: Http2Multiplexer
  def settings: Http2CommonSettings
  def pushGOAWAY(errorCode: ErrorCode, debug: String): Unit
  /** Client only: sends GOAWAY(NO_ERROR) and fails the connection stream with the cause. */
  def failConnection(cause: Throwable): Unit
  /** Fails the entity streams of the streams that are shut down with the connection. */
  protected def streamShutdownCause: Throwable = Http2StreamHandling.ConnectionWasAbortedException
  def dispatchSubstream(initialHeaders: ParsedHeadersFrame, data: Either[ByteString, Source[Any, Any]], correlationAttributes: Map[AttributeKey[_], _]): Unit
  def isUpgraded: Boolean
  /** LoggingAdapter to use for response stream failure messages. Defaults to the stage log. */
  def streamFailureLog: akka.event.LoggingAdapter = log

  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[HttpEntity.ChunkStreamPart]

  def flowController: IncomingFlowController = IncomingFlowController.default(settings)

  /**
   * Tries to generate demand of SubStreams on the inlet from the user handler. The
   * attemp to demand will succeed if the inlet is open and has no pending pull, and,
   * in the case of a client, if we're not exceedingthe number of active streams.
   * This method must be invoked any time the collection of active streams or the
   * value of maxConcurrentStreams are modified but the invocation must happen _after_
   * the collection or the limit are modified.
   */
  def tryPullSubStreams(): Unit

  private val streamStates = new mutable.LongMap[StreamState](settings.maxConcurrentStreams)
  private var largestIncomingStreamId = 0
  private var outstandingConnectionLevelWindow = Http2Protocol.InitialWindowSize
  private var totalBufferedData = 0
  // bytes that the peer still has to send until every collecting stream has reached the threshold
  private var collectingNeeded = 0
  /**
   * The "last peer-initiated stream that was or might be processed on the sending endpoint in this connection"
   *
   * @see http://httpwg.org/specs/rfc7540.html#rfc.section.6.8
   */
  def lastStreamId(): Int = largestIncomingStreamId

  private var maxConcurrentStreams = Http2Protocol.AssumedMaxConcurrentStreams
  def setMaxConcurrentStreams(newValue: Int): Unit = maxConcurrentStreams = newValue
  /**
   * @return true if the number of outgoing Active streams (Active includes Open
   *         and any variant of HalfClosedXxx) doesn't exceed MaxConcurrentStreams
   */
  def hasCapacityToCreateStreams: Boolean = {
    // StreamStates only contains streams in active states (active states are any variation
    // of Open, HalfClosed) so using the `size` works fine to compute the capacity
    activeStreamCount() < maxConcurrentStreams
  }

  /** Called when all streams in StreamHandling buffers are closed and the stage is completing. */
  def onAllStreamsClosed(): Unit

  private def streamFor(streamId: Int): StreamState =
    streamStates.getOrNull(streamId) match {
      case null =>
        if (streamId <= largestIncomingStreamId) Closed // closed streams are never put into the map
        else if (isUpgraded && streamId == 1) {
          require(isServer)
          // Stream 1 is implicitly "half-closed" from the client toward the server (see Section 5.1), since the request is completed as an HTTP/1.1 request
          // https://http2.github.io/http2-spec/#discover-http
          largestIncomingStreamId = streamId
          streamStates.put(streamId, HalfClosedRemoteWaitingForOutgoingStream(0))
          HalfClosedRemoteWaitingForOutgoingStream(0)
        } else {
          largestIncomingStreamId = streamId
          streamStates.put(streamId, Idle)
          Idle
        }
      case state => state
    }

  def activeStreamCount(): Int = streamStates.size

  /** Called by Http2ServerDemux to let the state machine handle StreamFrameEvents */
  def handleStreamEvent(e: StreamFrameEvent): Unit = e match {
    case w: WindowUpdateFrame if w.windowSizeIncrement == 0 && streamFor(w.streamId) != Idle =>
      // a stream error (RFC 9113 section 6.9.1), the rest of the connection keeps working
      updateState(w.streamId, _.resetForInvalidWindowUpdate(w.streamId), "handleStreamEvent", e.frameTypeName)
    case _ =>
      updateState(e.streamId, _.handle(e), "handleStreamEvent", e.frameTypeName)
  }

  /** Called by Http2ServerDemux when a stream comes in from the user-handler */
  def handleOutgoingCreated(stream: Http2SubStream): Unit = {
    stream.initialHeaders.priorityInfo.foreach(multiplexer.updatePriority)
    val state = streamFor(stream.streamId)
    if (state eq ResetWaitingForOutgoingStream) {
      // the route answered a stream that was reset, so nothing is sent and the slot is free now
      discardOutgoing(stream)
      updateState(stream.streamId, _ => Closed, "handleOutgoingCreated")
    } else if (state != Closed) {
      if (stream.renderingFailure.isDefined) rejectOutgoing(stream, stream.renderingFailure.get)
      else {
        multiplexer.pushControlFrame(stream.initialHeaders)

        if (stream.initialHeaders.endStream) {
          discardOutgoing(stream) // the entity is not sent, such as for a response to a HEAD request
          updateState(stream.streamId, _.handleOutgoingCreatedAndFinished(stream.correlationAttributes, isHeadRequest(stream)), "handleOutgoingCreatedAndFinished")
        } else {
          val outStream = OutStream(stream)
          updateState(stream.streamId, _.handleOutgoingCreated(outStream, stream.correlationAttributes, isHeadRequest(stream)), "handleOutgoingCreated")
        }
      }
    } else
      // stream was cancelled by peer before our response was ready
      discardOutgoing(stream)

  }

  /**
   * A message that cannot be rendered is not sent and only its stream fails.
   * A server resets the stream, a client answers the request with a response marked as `AttributeKeys.requestRenderingFailure`.
   */
  private def rejectOutgoing(stream: Http2SubStream, cause: Throwable): Unit = {
    val streamId = stream.streamId
    discardOutgoing(stream)
    streamFailureLog.warning(s"HTTP/2 ${if (isServer) "Response" else "Request"} for [stream $streamId] is not sent: ${cause.getMessage}")
    updateState(streamId, _.handleOutgoingRejected(cause), "handleOutgoingRejected")
    if (isServer) sendReset(streamId, ErrorCode.INTERNAL_ERROR)
    else dispatchSubstream(
      ParsedHeadersFrame(streamId, endStream = false, Seq(":status" -> "500"), None, None),
      Right(Source.failed(cause)),
      stream.correlationAttributes + (AttributeKeys.requestRenderingFailure -> cause))
  }

  /** Cancels the entity of a request that is not sent. */
  def discardOutgoing(stream: Http2SubStream): Unit =
    stream.data.foreach(_.runWith(Sink.cancelled)(subFusingMaterializer))

  private def isHeadRequest(stream: Http2SubStream): Boolean =
    // request rendering always puts :method first
    !isServer && stream.initialHeaders.keyValuePairs.headOption.exists(p => p._1 == ":method" && p._2 == "HEAD")

  /**
   * If END_STREAM was not sent with the request headers but the method does not allow an entity, only the following
   * frames show whether the request is valid. A CONNECT client waits for the response before it sends anything.
   */
  private def mustHaveEmptyEntity(headers: ParsedHeadersFrame): Boolean =
    isServer && headers.headerParseErrorDetails.isEmpty && headers.keyValuePairs.find(_._1 == ":method").exists {
      case (_, method: HttpMethod) => !method.isEntityAccepted && method != HttpMethods.CONNECT
      case _                       => false
    }

  /**
   * The content-length that the received DATA has to add up to (RFC 9113 section 8.1.1), or -1 if it is not checked.
   * Not checked for responses that have no body, where content-length describes the body that would have been sent.
   */
  private def declaredContentLength(headers: ParsedHeadersFrame, noBody: Boolean): Long =
    if (noBody) -1L
    else {
      var lengths = 0
      var length = ""
      val it = headers.keyValuePairs.iterator
      while (it.hasNext) {
        val pair = it.next()
        if (pair._1 == "content-length") pair._2 match {
          case value: String =>
            lengths += 1
            length = value
          case _ =>
        }
      }
      if (lengths == 1) length.toLongOption.filter(_ >= 0).getOrElse(-1L)
      else -1L
    }

  /** Looks for `:status` once per message, always `HasContent` on the server. */
  private def responseKind(headers: ParsedHeadersFrame): ResponseKind =
    if (isServer) ResponseKind.HasContent
    else {
      var statuses = 0
      var interim, noContent = false
      val it = headers.keyValuePairs.iterator
      while (it.hasNext) {
        val pair = it.next()
        if (pair._1 == ":status") {
          statuses += 1
          pair._2 match {
            case "204" | "304"  => noContent = true
            case status: String => if (status.startsWith("1")) interim = true // header decompression validated the value
            case _              =>
          }
        }
      }
      // a repeated :status is not skipped, so that response parsing rejects it
      if (interim && statuses == 1) ResponseKind.Interim
      else if (noContent) ResponseKind.NoContent
      else ResponseKind.HasContent
    }

  private def contentLengthException(streamId: Int, message: String): Throwable =
    new Http2Compliance.Http2ProtocolStreamException(streamId, ErrorCode.PROTOCOL_ERROR, message) with NoStackTrace

  private def sendMalformedReset(streamId: Int): Unit = {
    debug(s"Resetting stream [$streamId] with PROTOCOL_ERROR because its DATA does not match the declared content-length or the response status allows no content")
    sendReset(streamId, ErrorCode.PROTOCOL_ERROR)
  }
  private def resetMalformed(streamId: Int): StreamState = {
    sendMalformedReset(streamId)
    Closed
  }

  // The route still holds the request, so the stream keeps its slot until the route answers.
  // If the entity is still streaming, the caller must fail it.
  private def resetKeepingSlot(streamId: Int, errorCode: ErrorCode): StreamState = {
    sendReset(streamId, errorCode)
    ResetWaitingForOutgoingStream
  }

  // Called by the outgoing stream multiplexer when that side of the stream is ended.
  def handleOutgoingEnded(streamId: Int): Unit =
    updateState(streamId, _.handleOutgoingEnded(), "handleOutgoingEnded")

  def handleOutgoingFailed(streamId: Int, cause: Throwable): Unit =
    updateState(streamId, _.handleOutgoingFailed(cause), "handleOutgoingFailed")

  /** Called by multiplexer to distribute changes from INITIAL_WINDOW_SIZE to all streams */
  def distributeWindowDeltaToAllStreams(delta: Int): Unit =
    updateAllStates({
      case s: Sending => s.increaseWindow(delta)
      case x          => x
    }, "distributeWindowDeltaToAllStreams")

  /** Called by the multiplexer if ready to send a data frame */
  def pullNextFrame(streamId: Int, maxSize: Int): PullFrameResult = {
    pullingFrame = true
    var controlFrames: List[FrameEvent] = Nil
    val result =
      try updateStateAndReturn(streamId, _.pullNextFrame(maxSize), "pullNextFrame")
      finally {
        pullingFrame = false
        controlFrames = controlFramesAfterPull.reverse
        controlFramesAfterPull = Nil
      }

    // control frames are sent after the frame that was just pulled, the multiplexer must not be re-entered
    if (controlFrames.isEmpty) result
    else
      result match {
        case PullFrameResult.SendFrame(frame, hasMore) =>
          // control frames are only queued while the stream ends, the multiplexer does not pull a stream again after them
          require(!hasMore, s"Control frames were queued while stream [$streamId] still had data to send")
          PullFrameResult.SendFrameAndControlFrames(frame, controlFrames)
        case PullFrameResult.SendFrameAndControlFrames(frame, cs) => PullFrameResult.SendFrameAndControlFrames(frame, cs ::: controlFrames)
      }
  }
  private var pullingFrame = false
  private var controlFramesAfterPull: List[FrameEvent] = Nil // reversed

  // The multiplexer calls `pullNextFrame` and may not be re-entered from it, so control frames wait until the pull returns.
  private def pushControlFrame(frame: FrameEvent): Unit =
    if (pullingFrame) controlFramesAfterPull ::= frame
    else multiplexer.pushControlFrame(frame)

  /** Entry-point to handle cancellation of the incoming stream by the user through the state machine */
  def incomingStreamCancelled(streamId: Int): Unit =
    updateState(streamId, _.incomingStreamCancelled(), "incomingStreamCancelled")

  // Asks the peer to stop sending the rest of a request after the response was completed (RFC 9113, section 8.1)
  private def resetWithNoError(streamId: Int): StreamState = {
    sendReset(streamId, ErrorCode.NO_ERROR)
    Closed
  }

  // Frames that the peer sent before it saw the RST_STREAM are ignored (RFC 9113, section 5.1), so remember recent resets.
  private val MaxRememberedResets = 1000
  private var rememberedResets: Array[Int] = null // allocated on first reset
  private var rememberedResetsNext = 0
  private var rememberedResetsCount = 0
  private def wasReset(streamId: Int): Boolean = {
    var i = 0
    while (i < rememberedResetsCount) {
      if (rememberedResets(i) == streamId) return true
      i += 1
    }
    false
  }
  private def rememberReset(streamId: Int): Unit =
    if (!wasReset(streamId)) {
      if (rememberedResets eq null) rememberedResets = new Array[Int](MaxRememberedResets)
      rememberedResets(rememberedResetsNext) = streamId
      rememberedResetsNext = (rememberedResetsNext + 1) % MaxRememberedResets
      if (rememberedResetsCount < MaxRememberedResets) rememberedResetsCount += 1
    }
  private def sendReset(streamId: Int, errorCode: ErrorCode): Unit = {
    rememberReset(streamId)
    pushControlFrame(RstStreamFrame(streamId, errorCode))
  }

  private def halfClosedLocal(buffer: IncomingStreamBuffer): StreamState =
    if (isServer && buffer.isDiscarding) {
      if (buffer.isDone) Closed else resetWithNoError(buffer.streamId)
    } else if (isServer && !buffer.isEndStreamReceived && !buffer.wasRead) abandonRequest(buffer)
    else HalfClosedLocal(buffer)

  // The response is done before the request was received and nothing started to read it: drop the buffered data,
  // free the stream and keep crediting the rest of the request, which the peer may still send.
  private def abandonRequest(buffer: IncomingStreamBuffer): StreamState = {
    buffer.abandon()
    if (discardedStreams.size >= MaxDiscardedStreams) {
      val (oldest, _) = discardedStreams.head
      discardedStreams.remove(oldest)
      sendReset(oldest, ErrorCode.NO_ERROR)
    }
    discardedStreams.put(buffer.streamId, buffer.remainingStreamWindow)
    Closed
  }

  // Streams that were closed locally while the peer may still send DATA, with the stream window the peer has left.
  private val MaxDiscardedStreams = 1000
  private val discardedStreams = new mutable.LinkedHashMap[Int, Int]

  private def creditDiscardedStream(data: DataFrame): Unit =
    discardedStreams.get(data.streamId).foreach { window =>
      val remaining = window - data.sizeInWindow
      if (remaining < 0) {
        discardedStreams.remove(data.streamId)
        sendReset(data.streamId, ErrorCode.FLOW_CONTROL_ERROR)
      } else if (data.endStream) discardedStreams.remove(data.streamId)
      else {
        val increment = flowController.onStreamDataDispatched(outstandingConnectionLevelWindow, totalBufferedData, remaining, 0).streamLevel
        if (increment > 0) pushControlFrame(WindowUpdateFrame(data.streamId, increment))
        discardedStreams.update(data.streamId, remaining + increment)
      }
    }

  // Tops the connection window up to the free buffer space once it is below half of the bytes that collecting streams
  // still need. Padding lowers the window but not the need, so waiting for half avoids one update per padded frame.
  private def collectingCredit(): Int =
    if (collectingNeeded == 0) 0
    else {
      val room = settings.incomingConnectionLevelBufferSize - totalBufferedData
      val target = math.min(collectingNeeded, room)
      if (outstandingConnectionLevelWindow < target - target / 2) room - outstandingConnectionLevelWindow else 0
    }

  private def creditConnectionWindow(): Unit =
    sendConnectionCredit(flowController.onConnectionDataReceived(outstandingConnectionLevelWindow, totalBufferedData) max collectingCredit())

  private def sendConnectionCredit(windowSizeIncrement: Int): Unit =
    if (windowSizeIncrement > 0) {
      pushControlFrame(WindowUpdateFrame(Http2Protocol.NoStreamId, windowSizeIncrement))
      outstandingConnectionLevelWindow += windowSizeIncrement
    }

  /** Entry-point to handle IncomingStreamBuffer.onPull through the state machine */
  def incomingStreamPulled(streamId: Int): Unit =
    updateState(streamId, _.incomingStreamPulled(), "incomingStreamPulled")

  private def updateAllStates(handle: StreamState => StreamState, event: String, eventArg: AnyRef = null): Unit =
    streamStates.keys.foreach(streamId => updateState(streamId.toInt, handle, event, eventArg))

  private def updateState(streamId: Int, handle: StreamState => StreamState, event: String, eventArg: AnyRef = null): Unit =
    updateStateAndReturn(streamId, x => (handle(x), ()), event, eventArg)

  // Calling multiplexer.enqueueOutStream directly out of the state machine is not allowed, because it might try to
  // reenter the state machine with `pullNextState`. This call defers enqueuing until the current state machine operation
  // is done.
  private var deferredStreamToEnqueue: Int = -1
  private def enqueueOutStream(streamId: Int): Unit = if (stateMachineRunning) {
    require(deferredStreamToEnqueue == -1, "Only one stream can be enqueued during a single state change")
    deferredStreamToEnqueue = streamId
  } else
    multiplexer.enqueueOutStream(streamId)

  private var stateMachineRunning = false
  private def updateStateAndReturn[R](streamId: Int, handle: StreamState => (StreamState, R), event: String, eventArg: AnyRef = null): R = {
    require(!stateMachineRunning, "State machine already running")
    stateMachineRunning = true

    val oldState = streamFor(streamId)

    val (newState, ret) = handle(oldState)
    newState match {
      case Closed =>
        streamStates.remove(streamId)
        if (streamStates.isEmpty) onAllStreamsClosed()
        tryPullSubStreams()
      case newState => streamStates.put(streamId, newState)
    }

    debug(s"Incoming side of stream [$streamId] changed state: ${oldState.stateName} -> ${newState.stateName} after handling [$event${if (eventArg ne null) s"($eventArg)" else ""}]")

    stateMachineRunning = false
    if (deferredStreamToEnqueue != -1) {
      val streamId = deferredStreamToEnqueue
      deferredStreamToEnqueue = -1
      if (streamStates.contains(streamId))
        multiplexer.enqueueOutStream(streamId)
    }
    ret
  }

  /**
   * Ends the client streams above the last stream id of a received GOAWAY (RFC 9113 section 6.8). Request entities are
   * cancelled and incomplete response entities fail. A completely received response entity stays readable, its stream
   * closes once it is read or cancelled. `onRefused` gets the stream id and correlation attributes of each stream that
   * still waits for response headers, in ascending order of the stream id.
   */
  def refuseStreamsAbove(lastStreamId: Int, errorCode: ErrorCode)(onRefused: (Int, Map[AttributeKey[_], _]) => Unit): Unit = {
    lastStreamIdOfGoAway = lastStreamId
    def endResponse(buffer: IncomingStreamBuffer): Unit =
      if (buffer.isEndStreamReceived) updateState(buffer.streamId, _ => IncomingCompleteAfterReset(buffer), "refuseStream")
      else {
        buffer.onClosedByPeer(new Http2StreamHandling.ResponseCutOffByGoAwayException(buffer.streamId, errorCode, lastStreamId))
        updateState(buffer.streamId, _ => Closed, "refuseStream")
      }

    // onAllStreamsClosed may abort the connection within this loop on the last id, refusedRequests already holds the id then
    streamStates.keys.toSeq.sorted.foreach { id =>
      if (id > lastStreamId) {
        val correlationAttributes = streamStates.getOrNull(id) match {
          case OpenSendingData(outStream, attrs, _) =>
            outStream.cancelStream(); Some(attrs)
          case HalfClosedLocalWaitingForPeerStream(attrs, _) => Some(attrs)
          case Open(buffer, outStream) =>
            outStream.cancelStream()
            endResponse(buffer)
            None
          case HalfClosedLocal(buffer) =>
            endResponse(buffer); None
          case HalfClosedRemoteSendingData(outStream) =>
            outStream.cancelStream()
            updateState(id.toInt, _ => Closed, "refuseStream")
            None
          case _ => None
        }
        correlationAttributes.foreach { attrs =>
          onRefused(id.toInt, attrs)
          updateState(id.toInt, _ => Closed, "refuseStream")
        }
      }
    }
  }
  private var lastStreamIdOfGoAway = Int.MaxValue // of the GOAWAY that the client received

  /**
   * Ends all client streams after the server closed the connection. A completely received response entity stays readable,
   * its stream closes once it is read or cancelled. Everything else is shut down.
   */
  def endStreamsAfterServerClosed(): Unit = updateAllStates({
    case Open(buffer, outStream) if buffer.isEndStreamReceived =>
      outStream.cancelStream()
      IncomingCompleteAfterReset(buffer)
    case HalfClosedLocal(buffer) if buffer.isEndStreamReceived => IncomingCompleteAfterReset(buffer)
    case kept: IncomingCompleteAfterReset                      => kept
    case other =>
      other.shutdown()
      Closed
  }, "endStreamsAfterServerClosed")

  /** The amount of received data that is not read yet */
  protected def unreadData: Int = totalBufferedData

  /** Called to cleanup any state when the connection is torn down */
  def shutdownStreamHandling(): Unit = updateAllStates({ id => id.shutdown(); Closed }, "shutdownStreamHandling")

  /**
   * States roughly correspond to states as given in https://http2.github.io/http2-spec/#StreamStates.
   *
   * Substates were introduced to also track the state of our user-side
   *
   * States:
   *   * Idle                                     | server | client <- Idle, initial state, usually not tracked explicitly
   *   * OpenReceivingDataFirst                   | server          <- Open, got (request) HEADERS but didn't send (response) HEADERS yet
   *   * OpenSendingData                          |          client <- Open, sent (request) HEADERS but didn't receive (response) HEADERS yet
   *   * Open                                     | server | client <- Open, bidirectional, both sides sent HEADERS
   *   * HalfClosedLocalWaitingForPeerStream      |          client <- HalfClosedLocal, our stream side done, waiting for peer HEADERS
   *   * HalfClosedLocal                          | server | client <- HalfClosedLocal, all HEADERS sent, sent our endStream = true, receiving DATA from peer
   *   * IncomingCompleteAfterReset               | server | client <- stream was reset after the peer sent endStream, the entity is not fully read yet
   *   * HalfClosedRemoteWaitingForOutgoingStream | server          <- HalfClosedRemote, waiting for our HEADERS from user
   *   * HalfClosedRemoteSendingData              | server | client <- HalfClosedRemote, sent our HEADERS, now sending out DATA
   *   * ResetWaitingForOutgoingStream            | server          <- stream was reset, the route has not answered the request yet
   *   * Closed                                   | server | client <- Closed, final state, not tracked explicitly
   *
   * Server states:
   *   * Idle -> OpenReceivingDataFirst: on receiving request HEADERS with endStream = false
   *   * Idle -> HalfClosedRemoteWaitingForOutgoingStream: on receiving HEADERS with endStream = true
   *   * OpenReceivingDataFirst -> HalfClosedRemoteWaitingForOutgoingStream: after receiving endStream
   *   * OpenReceivingDataFirst -> Open: after user provided response before request was fully streamed in
   *   * OpenReceivingDataFirst -> ResetWaitingForOutgoingStream: RST_STREAM was sent because the peer violated the protocol on the stream
   *   * HalfClosedRemoteWaitingForOutgoingStream -> ResetWaitingForOutgoingStream: RST_STREAM was sent because the peer violated the protocol on the stream
   *   * ResetWaitingForOutgoingStream -> Closed: the user provided the response, which is dropped
   *   * HalfClosedRemoteWaitingForOutgoingStream -> HalfClosedRemoteSendingData: we sent response HEADERS with endStream = false
   *   * HalfClosedRemoteWaitingForOutgoingStream -> Closed: we sent response HEADERS with endStream = true
   *   * OpenReceivingDataFirst -> Closed: the response cannot be rendered, RST_STREAM was sent
   *   * HalfClosedRemoteWaitingForOutgoingStream -> Closed: the response cannot be rendered, RST_STREAM was sent
   *   * HalfClosedRemoteSendingData -> Closed: we sent DATA with endStream = true
   *   * Open -> HalfClosedRemoteSendingData: on receiving request DATA with endStream = true
   *   * Open -> HalfClosedLocal: on receiving response DATA with endStream = true before request has been fully received (uncommon)
   *   * HalfClosedLocal -> Closed: on receiving request DATA with endStream = true
   *   * Open -> IncomingCompleteAfterReset: our response failed after the peer sent endStream, RST_STREAM was sent
   *   * IncomingCompleteAfterReset -> Closed: the request entity was read or cancelled
   *
   * Client states (a 1xx response without endStream does not change the state):
   *   * Idle -> OpenSendingData: on sending out (request) HEADERS with endStream = false
   *   * Idle -> HalfClosedLocalWaitingForPeerStream: on sending out (request) HEADERS with endStream = true
   *   * Idle -> Closed: the request cannot be rendered, no frame was sent
   *   * OpenSendingData -> HalfClosedLocalWaitingForPeerStream: on sending out DATA with endStream = true
   *   * OpenSendingData -> Open: on receiving response HEADERS before request DATA was fully sent out
   *   * HalfClosedLocalWaitingForPeerStream -> HalfClosedLocal: on receiving response HEADERS with endStream = false
   *   * HalfClosedLocalWaitingForPeerStream -> Closed: on receiving response HEADERS with endStream = true
   *   * HalfClosedLocal -> Closed: on receiving response DATA with endStream = true
   *   * Open -> HalfClosedLocal: on sending out request DATA with endStream = true
   *   * Open -> HalfClosedRemoteSendingData: on receiving response DATA with endStream = true before request has been fully sent out (uncommon)
   *   * HalfClosedRemoteSendingData -> Closed: on sending out request DATA with endStream = true
   *   * Open -> IncomingCompleteAfterReset: our request failed after the peer sent endStream, or the peer sent RST_STREAM(NO_ERROR) after endStream
   *   * HalfClosedLocal -> IncomingCompleteAfterReset: the peer sent RST_STREAM(NO_ERROR) after endStream
   *   * IncomingCompleteAfterReset -> Closed: the response entity was read or cancelled
   *
   * Client states on receiving a GOAWAY with a last stream id below the stream:
   *   * OpenSendingData, HalfClosedLocalWaitingForPeerStream, HalfClosedRemoteSendingData -> Closed
   *   * Open, HalfClosedLocal -> Closed: endStream was not received, the response entity fails
   *   * Open, HalfClosedLocal -> IncomingCompleteAfterReset: endStream was received
   *
   * Client states when the server closes the connection:
   *   * OpenSendingData, HalfClosedLocalWaitingForPeerStream, HalfClosedRemoteSendingData -> Closed
   *   * Open, HalfClosedLocal -> Closed: endStream was not received, the response entity fails
   *   * Open, HalfClosedLocal -> IncomingCompleteAfterReset: endStream was received
   *   * IncomingCompleteAfterReset -> Closed: the response entity was read or cancelled, or no entity was read within the idle-timeout
   */
  sealed abstract class StreamState { self: Product =>
    def handle(event: StreamFrameEvent): StreamState

    def stateName: String = productPrefix

    /** Called when we receive a user-created stream (that is open for more data) */
    def handleOutgoingCreated(outStream: OutStream, correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState = {
      warning(s"handleOutgoingCreated received unexpectedly in state $stateName. This indicates a bug in Akka HTTP, please report it to the issue tracker.")
      this
    }
    /** Called when we receive a user-created stream that is already closed */
    def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState = {
      warning(s"handleOutgoingCreatedAndFinished received unexpectedly in state $stateName. This indicates a bug in Akka HTTP, please report it to the issue tracker.")
      this
    }
    def handleOutgoingEnded(): StreamState = {
      warning(s"handleOutgoingEnded received unexpectedly in state $stateName. This indicates a bug in Akka HTTP, please report it to the issue tracker.")
      this
    }
    /** Called when the message created by the user cannot be rendered, so that nothing is sent for it. */
    def handleOutgoingRejected(cause: Throwable): StreamState = {
      shutdown()
      Closed
    }
    def handleOutgoingFailed(cause: Throwable): StreamState = {
      warning(s"handleOutgoingFailed received unexpectedly in state $stateName. This indicates a bug in Akka HTTP, please report it to the issue tracker.")
      this
    }
    def receivedUnexpectedFrame(e: StreamFrameEvent): StreamState = {
      debug(s"Received unexpected frame of type ${e.frameTypeName} for stream ${e.streamId} in state $stateName")
      pushGOAWAY(ErrorCode.PROTOCOL_ERROR, s"Received unexpected frame of type ${e.frameTypeName} for stream ${e.streamId} in state $stateName")
      shutdown()
      Closed
    }

    /** DATA or HEADERS after the peer sent END_STREAM is a stream error (RFC 9113 sections 5.1 and 6.1) */
    protected def receivedFrameAfterEndStream(e: StreamFrameEvent): Unit = {
      debug(s"Received frame of type ${e.frameTypeName} for stream ${e.streamId} in state $stateName after END_STREAM")
      e match {
        case d: DataFrame => creditIgnoredData(d)
        case _            =>
      }
      sendReset(e.streamId, ErrorCode.STREAM_CLOSED)
    }

    protected def expectIncomingStream(
      event:                 StreamFrameEvent,
      nextStateEmpty:        StreamState,
      nextStateStream:       IncomingStreamBuffer => StreamState,
      correlationAttributes: Map[AttributeKey[_], _]             = Map.empty,
      headRequest:           Boolean                             = false): StreamState =
      event match {
        case frame @ ParsedHeadersFrame(streamId, endStream, _, _, _) =>
          val kind = responseKind(frame)
          val declaredLength = declaredContentLength(frame, noBody = headRequest || (kind ne ResponseKind.HasContent))
          if (endStream) {
            if (declaredLength > 0) {
              // the client caller still gets a response, with an entity that fails (not endStream, so that it has an entity)
              if (!isServer)
                dispatchSubstream(frame.copy(endStream = false), Right(Source.failed(contentLengthException(streamId, s"Response for stream [$streamId] ended without the $declaredLength bytes declared by its content-length"))), correlationAttributes)
              resetMalformed(streamId)
            } else {
              dispatchSubstream(frame, Left(ByteString.empty), correlationAttributes)
              nextStateEmpty
            }
          } else if (kind eq ResponseKind.Interim) this // the final response is still to come (RFC 9113 section 8.1)
          else if (kind eq ResponseKind.NoContent) {
            dispatchSubstream(frame, Left(ByteString.empty), correlationAttributes)
            // the server still has to end the stream, any content before that exceeds the length of 0
            val buffer = new IncomingStreamBuffer(streamId, new SubSourceOutlet[Any](s"substream-out-$streamId"), declaredLength = 0)
            buffer.expectNoContent()
            nextStateStream(buffer)
          } else if (settings.minCollectStrictEntitySize > 0 || (declaredLength < 0 && mustHaveEmptyEntity(frame))) {
            // at least 1, a request that must not have content waits for its first byte or the end of the stream
            val threshold = math.max(1, settings.minCollectStrictEntitySize)
            // the peer must be able to send the whole threshold, or the request would never be dispatched
            if (collectingStreamWindow > Http2Protocol.InitialWindowSize)
              pushControlFrame(WindowUpdateFrame(streamId, collectingStreamWindow - Http2Protocol.InitialWindowSize))
            collectingNeeded += threshold
            sendConnectionCredit(collectingCredit())
            CollectingIncomingData(frame, correlationAttributes, ByteString.empty, extraInitialWindow = 0, declaredLength, threshold)
          } else
            dispatchStream(streamId, frame, ByteString.empty, correlationAttributes, nextStateStream, declaredLength)

        case x => receivedUnexpectedFrame(x)
      }

    protected def dispatchStream(
      streamId:              Int,
      headers:               ParsedHeadersFrame,
      initialData:           ByteString,
      correlationAttributes: Map[AttributeKey[_], _],
      nextStateStream:       IncomingStreamBuffer => StreamState,
      declaredLength:        Long,
      initialStreamWindow:   Int                                 = Http2Protocol.InitialWindowSize,
      initialPadding:        Int                                 = 0): StreamState = {
      val subSource = new SubSourceOutlet[Any](s"substream-out-$streamId")
      val buffer = new IncomingStreamBuffer(streamId, subSource, declaredLength, initialStreamWindow)
      // fabricate a frame, its padding is the peer window use that was not credited yet, so that the buffer credits it
      if (initialData.nonEmpty || initialPadding > 0) buffer.onDataFrame(DataFrame(streamId, endStream = false, initialData, initialPadding))
      if (buffer.resetByViolation) Closed // the stream was reset, so the route never sees the request
      else {
        dispatchSubstream(headers, Right(Source.fromGraph(subSource.source).mapMaterializedValue { m => buffer.markMaterialized(); m }), correlationAttributes)
        nextStateStream(buffer)
      }
    }

    /** The client resets the stream because the server violated the protocol on it before any response headers */
    protected def resetRequestBeforeResponse(streamId: Int, correlationAttributes: Map[AttributeKey[_], _]): StreamState = {
      sendReset(streamId, ErrorCode.PROTOCOL_ERROR)
      resetBeforeResponse(streamId, ErrorCode.PROTOCOL_ERROR, correlationAttributes, resetByClient = true)
    }

    /**
     * A client stream that is reset before any response headers, by the server or by the client after an invalid
     * WINDOW_UPDATE: the connection stream fails with the error code
     */
    protected def resetBeforeResponse(streamId: Int, errorCode: ErrorCode, correlationAttributes: Map[AttributeKey[_], _], resetByClient: Boolean = false): StreamState = {
      failConnection(new Http2StreamHandling.RequestStreamResetException(streamId, errorCode, correlationAttributes, resetByClient = resetByClient))
      Closed
    }

    def pullNextFrame(maxSize: Int): (StreamState, PullFrameResult) = throw new IllegalStateException(s"pullNextFrame not supported in state $stateName")
    def incomingStreamPulled(): StreamState = throw new IllegalStateException(s"incomingStreamPulled not supported in state $stateName")
    def incomingStreamCancelled(): StreamState = this

    /** Called to cleanup any state when the connection is torn down */
    def shutdown(): Unit = ()

    /** The peer sent a WINDOW_UPDATE with an increment of 0, which is a stream error (RFC 9113 section 6.9.1) */
    def resetForInvalidWindowUpdate(streamId: Int): StreamState = {
      shutdown()
      sendReset(streamId, ErrorCode.PROTOCOL_ERROR)
      Closed
    }
  }

  case object Idle extends StreamState {
    def handle(event: StreamFrameEvent): StreamState =
      if (!isServer && event.isInstanceOf[ParsedHeadersFrame])
        // The client opens every stream itself, so a server HEADERS on an idle stream is a protocol error
        // (RFC 9113 section 5.1.1). Fail the connection, like other unexpected frames on an idle stream, so the
        // persistent client reconnects cleanly instead of dispatching a response that has no request to correlate with.
        receivedUnexpectedFrame(event)
      else if (event.isInstanceOf[ParsedHeadersFrame] && activeStreamCount() > settings.maxConcurrentStreams) {
        // When trying to open a new Stream, if that op would exceed the maxConcurrentStreams, then refuse the op
        debug("Peer trying to open stream that would exceed `maxConcurrentStreams`, refusing stream")
        sendReset(event.streamId, ErrorCode.REFUSED_STREAM)
        Closed
      } else
        expectIncomingStream(event, HalfClosedRemoteWaitingForOutgoingStream(0), OpenReceivingDataFirst(_, 0))

    override def handleOutgoingCreated(outStream: OutStream, correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState = OpenSendingData(outStream, correlationAttributes, headRequest)
    override def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState = HalfClosedLocalWaitingForPeerStream(correlationAttributes, headRequest)
  }
  // the peer's stream window while collecting, the initial window or more to let it send the threshold
  private def collectingStreamWindow: Int = Http2Protocol.InitialWindowSize max settings.minCollectStrictEntitySize

  /** Special state that allows collecting some incoming data before dispatching it either as strict or streamed entity */
  case class CollectingIncomingData(
    headers:               ParsedHeadersFrame,
    correlationAttributes: Map[AttributeKey[_], _],
    collectedData:         ByteString,
    extraInitialWindow:    Int,
    declaredLength:        Long,
    threshold:             Int,
    uncreditedPadding:     Int                     = 0) extends ReceivingData {

    // The peer keeps window - data - uncreditedPadding. Holding back at most window - threshold leaves the threshold - data bytes still needed.
    private def maxUncreditedPadding: Int = math.max(0, math.min(collectingStreamWindow / 2, collectingStreamWindow - threshold))

    private def stillNeeded(collected: Int): Int = math.max(0, threshold - collected)

    override protected def onDataFrame(dataFrame: DataFrame): StreamState = {
      val newData = collectedData ++ dataFrame.payload
      collectingNeeded -= stillNeeded(collectedData.length)

      if (declaredLength >= 0 && (newData.length > declaredLength || (dataFrame.endStream && newData.length != declaredLength))) {
        totalBufferedData -= newData.length
        resetMalformed(dataFrame.streamId)
      } else if (dataFrame.endStream) {
        totalBufferedData -= newData.length
        dispatchSubstream(headers, Left(newData), correlationAttributes)
        HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow)
      } else {
        val padding = uncreditedPadding + dataFrame.padding
        collectingNeeded += stillNeeded(newData.length)
        if (newData.length >= threshold)
          dispatchStream(dataFrame.streamId, headers, newData, correlationAttributes, OpenReceivingDataFirst(_, extraInitialWindow), declaredLength, collectingStreamWindow, padding)
        else if (padding > maxUncreditedPadding) {
          pushControlFrame(WindowUpdateFrame(dataFrame.streamId, padding))
          copy(collectedData = newData, uncreditedPadding = 0)
        } else
          copy(collectedData = newData, uncreditedPadding = padding)
      }
    }

    override protected def onTrailer(parsedHeadersFrame: ParsedHeadersFrame): StreamState = {
      collectingNeeded -= stillNeeded(collectedData.length)
      if (parsedHeadersFrame.endStream && collectedData.isEmpty && declaredLength < 0 && mustHaveEmptyEntity(headers)) {
        // the entity must be empty, so there is no place for the trailers
        dispatchSubstream(headers, Left(ByteString.empty), correlationAttributes)
        HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow)
      } else
        // the entity can't be strict with trailers, so dispatch what was collected as a stream that then ends
        // (collected data plus uncredited padding stays below the stream window, so no flow-control violation can happen here)
        dispatchStream(parsedHeadersFrame.streamId, headers, collectedData, correlationAttributes, OpenReceivingDataFirst(_, extraInitialWindow), declaredLength, collectingStreamWindow, uncreditedPadding)
          .handle(parsedHeadersFrame)
    }
    override protected def incrementWindow(delta: Int): StreamState =
      // no OutStream exists yet to reject the increment on, so reject here to avoid an overflow later when it is transferred
      if (extraInitialWindow.toLong + delta > Int.MaxValue) {
        sendReset(headers.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        releaseCollected()
        Closed
      } else copy(extraInitialWindow = extraInitialWindow + delta)
    override protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): Unit = releaseCollected()

    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = {
      releaseCollected()
      sendReset(streamId, ErrorCode.PROTOCOL_ERROR)
      Closed
    }

    private def releaseCollected(): Unit = {
      collectingNeeded -= stillNeeded(collectedData.length)
      totalBufferedData -= collectedData.length
      creditConnectionWindow()
    }
  }
  case class OpenReceivingDataFirst(buffer: IncomingStreamBuffer, extraInitialWindow: Int = 0) extends ReceivingDataWithBuffer(HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow)) {
    override def handleOutgoingCreated(outStream: OutStream, correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState =
      if (outStream.increaseWindow(extraInitialWindow)) Open(buffer, outStream)
      else {
        outStream.cancelStream()
        shutdown()
        sendReset(outStream.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        creditConnectionWindow()
        Closed
      }
    override def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState = halfClosedLocal(buffer)
    override def handleOutgoingEnded(): StreamState = Closed

    // the buffer has sent the reset already
    override protected def afterResetByViolation: StreamState = ResetWaitingForOutgoingStream

    override protected def afterContentLengthMismatch: StreamState = {
      sendMalformedReset(buffer.streamId)
      ResetWaitingForOutgoingStream
    }

    override def incrementWindow(delta: Int): StreamState =
      // no OutStream exists yet to reject the increment on, so reject here to avoid an overflow later when it is transferred
      if (extraInitialWindow.toLong + delta > Int.MaxValue) {
        buffer.fail(Http2StreamHandling.WindowOverflowException)
        val next = resetKeepingSlot(buffer.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        creditConnectionWindow()
        next
      } else copy(extraInitialWindow = extraInitialWindow + delta)
  }
  trait Sending extends StreamState { self: Product =>
    protected def outStream: OutStream

    override def pullNextFrame(maxSize: Int): (StreamState, PullFrameResult) = {
      val frame = outStream.nextFrame(maxSize)

      val res =
        outStream.endStreamIfPossible() match {
          case Some(trailer) =>
            PullFrameResult.SendFrameAndControlFrames(frame, trailer :: Nil)
          case None =>
            PullFrameResult.SendFrame(frame, outStream.canSend)
        }

      val nextState =
        if (outStream.isDone) this.handleOutgoingEnded()
        else this

      (nextState, res)
    }

    def handleWindowUpdate(windowUpdate: WindowUpdateFrame): StreamState =
      if (outStream.increaseWindow(windowUpdate.windowSizeIncrement)) this
      else {
        outStream.cancelStream()
        sendReset(windowUpdate.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        Closed
      }

    override def handleOutgoingFailed(cause: Throwable): StreamState = Closed

    abstract override def shutdown(): Unit = {
      outStream.cancelStream()
      super.shutdown()
    }

    def increaseWindow(delta: Int): StreamState = {
      outStream.increaseWindow(delta) // used for SETTINGS_INITIAL_WINDOW_SIZE distribution
      this
    }
  }

  case class OpenSendingData(outStream: OutStream, correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean) extends StreamState with Sending {
    override def handle(event: StreamFrameEvent): StreamState = event match {
      case _: ParsedHeadersFrame =>
        val next = expectIncomingStream(event, HalfClosedRemoteSendingData(outStream), Open(_, outStream), correlationAttributes, headRequest)
        if (next eq Closed) outStream.cancelStream() // only a content-length mismatch closes here
        next
      case w: WindowUpdateFrame =>
        val next = handleWindowUpdate(w)
        // overflow before the response: fail like a server RST_STREAM before the response
        if (next eq Closed) resetBeforeResponse(w.streamId, ErrorCode.FLOW_CONTROL_ERROR, correlationAttributes, resetByClient = true)
        next
      case r: RstStreamFrame =>
        outStream.cancelStream()
        resetBeforeResponse(r.streamId, r.errorCode, correlationAttributes)
      case _ =>
        outStream.cancelStream()
        receivedUnexpectedFrame(event)
    }

    override def handleOutgoingEnded(): StreamState = HalfClosedLocalWaitingForPeerStream(correlationAttributes, headRequest)

    // the RST_STREAM is already sent, no response can follow, so the connection stream fails like for a reset by the peer
    override def handleOutgoingFailed(cause: Throwable): StreamState = {
      failConnection(new Http2StreamHandling.RequestEntityFailedException(outStream.streamId, correlationAttributes, cause))
      Closed
    }

    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = {
      outStream.cancelStream()
      resetRequestBeforeResponse(streamId, correlationAttributes)
    }
  }
  case class HalfClosedLocalWaitingForPeerStream(correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean) extends StreamState {
    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = resetRequestBeforeResponse(streamId, correlationAttributes)
    override def handle(event: StreamFrameEvent): StreamState = event match {
      case _: WindowUpdateFrame =>
        // We're not planning on sending any data on this stream anymore, so we don't care about window updates.
        this
      case r: RstStreamFrame => resetBeforeResponse(r.streamId, r.errorCode, correlationAttributes)
      case _ =>
        expectIncomingStream(event, Closed, HalfClosedLocal(_), correlationAttributes, headRequest)
    }
  }
  sealed abstract class ReceivingData extends StreamState { self: Product =>
    def handle(event: StreamFrameEvent): StreamState = event match {
      case d: DataFrame =>
        outstandingConnectionLevelWindow -= d.sizeInWindow
        totalBufferedData += d.payload.length // padding is not buffered, it only counts against the windows

        if (outstandingConnectionLevelWindow < 0) {
          shutdown()
          pushGOAWAY(ErrorCode.FLOW_CONTROL_ERROR, "Received more data than connection-level window would allow")
          Closed
        } else {
          val nextState = onDataFrame(d)

          creditConnectionWindow()
          nextState
        }
      case r: RstStreamFrame =>
        onRstStreamFrame(r)
        Closed

      case h: ParsedHeadersFrame =>
        onTrailer(h)

      case w: WindowUpdateFrame =>
        incrementWindow(w.windowSizeIncrement)

      case _ => receivedUnexpectedFrame(event)
    }
    protected def onDataFrame(dataFrame: DataFrame): StreamState
    protected def onTrailer(parsedHeadersFrame: ParsedHeadersFrame): StreamState
    protected def incrementWindow(delta: Int): StreamState
    protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): Unit
  }
  sealed abstract class ReceivingDataWithBuffer(afterEndStreamReceived: StreamState) extends ReceivingData { self: Product =>
    protected def buffer: IncomingStreamBuffer

    override def handle(event: StreamFrameEvent): StreamState = event match {
      case RstStreamFrame(_, ErrorCode.NO_ERROR) if !isServer && buffer.isEndStreamReceived =>
        // the server does not need the rest of the request, its complete response stays readable (RFC 9113 section 8.1)
        cancelOutgoing()
        IncomingCompleteAfterReset(buffer)
      case _ => super.handle(event)
    }

    override protected def onDataFrame(dataFrame: DataFrame): StreamState = {
      buffer.onDataFrame(dataFrame)
      afterBufferEvent
    }
    override protected def onTrailer(parsedHeadersFrame: ParsedHeadersFrame): StreamState = {
      buffer.onTrailingHeaders(parsedHeadersFrame)
      afterBufferEvent
    }

    protected def cancelOutgoing(): Unit = ()

    override def handleOutgoingRejected(cause: Throwable): StreamState = {
      buffer.fail(new Http2StreamHandling.OutgoingFailedException(cause))
      creditConnectionWindow()
      Closed
    }

    protected def afterResetByViolation: StreamState = Closed
    protected def afterContentLengthMismatch: StreamState = resetMalformed(buffer.streamId)

    override protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): Unit = buffer.onRstStreamFrame(rstStreamFrame)

    override def incomingStreamPulled(): StreamState = {
      buffer.dispatchNextChunk()
      afterBufferEvent
    }

    override def incomingStreamCancelled(): StreamState =
      if (isServer) {
        buffer.discard()
        afterBufferEvent
      } else cancelIncomingAndReset()

    // The client stops the whole stream when its response entity is cancelled
    protected def cancelIncomingAndReset(): StreamState = {
      buffer.discardWithoutStreamCredit()
      cancelOutgoing()
      sendReset(buffer.streamId, ErrorCode.CANCEL)
      Closed
    }

    override def shutdown(): Unit = {
      buffer.shutdown()
      super.shutdown()
    }

    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = {
      buffer.fail(Http2StreamHandling.InvalidWindowUpdateException)
      cancelOutgoing()
      sendReset(streamId, ErrorCode.PROTOCOL_ERROR)
      creditConnectionWindow()
      afterResetByViolation
    }

    def incrementWindow(delta: Int): StreamState

    def afterBufferEvent: StreamState =
      if (buffer.resetByViolation) {
        cancelOutgoing()
        afterResetByViolation
      } else if (buffer.contentLengthMismatch) {
        cancelOutgoing()
        afterContentLengthMismatch
      } else if (buffer.isDone) afterEndStreamReceived
      else this
  }

  // on the incoming side there's (almost) no difference between Open and HalfClosedLocal
  case class Open(buffer: IncomingStreamBuffer, outStream: OutStream) extends ReceivingDataWithBuffer(HalfClosedRemoteSendingData(outStream)) with Sending {
    override def handleOutgoingEnded(): StreamState = halfClosedLocal(buffer)
    override def handleOutgoingFailed(cause: Throwable): StreamState =
      if (buffer.isEndStreamReceived) IncomingCompleteAfterReset(buffer) // the peer sent everything, keep the data for the entity
      else {
        buffer.fail(new Http2StreamHandling.OutgoingFailedException(cause))
        creditConnectionWindow()
        Closed
      }

    override protected def onRstStreamFrame(rstStreamFrame: RstStreamFrame): Unit = {
      super.onRstStreamFrame(rstStreamFrame)
      outStream.cancelStream()
    }
    override protected def cancelOutgoing(): Unit = outStream.cancelStream()
    override def incrementWindow(delta: Int): StreamState =
      if (outStream.increaseWindow(delta)) this
      else if (!isServer && buffer.isEndStreamReceived) stopUploadAndReset(ErrorCode.FLOW_CONTROL_ERROR)
      else {
        shutdown()
        sendReset(outStream.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        creditConnectionWindow()
        Closed
      }

    override def resetForInvalidWindowUpdate(streamId: Int): StreamState =
      if (!isServer && buffer.isEndStreamReceived) stopUploadAndReset(ErrorCode.PROTOCOL_ERROR)
      else super.resetForInvalidWindowUpdate(streamId)

    /** The client resets the stream after a complete response, which stays readable */
    private def stopUploadAndReset(errorCode: ErrorCode): StreamState = {
      outStream.cancelStream()
      sendReset(outStream.streamId, errorCode)
      IncomingCompleteAfterReset(buffer)
    }
  }
  /**
   * We have closed the outgoing stream, but the incoming stream is still going.
   */
  case class HalfClosedLocal(buffer: IncomingStreamBuffer) extends ReceivingDataWithBuffer(Closed) {
    override def incrementWindow(delta: Int): StreamState = this // no op, already finished sending

    override def resetForInvalidWindowUpdate(streamId: Int): StreamState =
      if (buffer.isEndStreamReceived) this // both sides are done, only the entity is not fully read yet
      else super.resetForInvalidWindowUpdate(streamId)

    override def incomingStreamCancelled(): StreamState =
      if (isServer) {
        buffer.discard()
        if (buffer.isDone) Closed else resetWithNoError(buffer.streamId)
      } else cancelIncomingAndReset()
  }

  /**
   * The peer sent all of its data before the stream was reset or refused by a GOAWAY, or before the server closed the
   * connection. The reset was sent because the outgoing side failed, or received as RST_STREAM(NO_ERROR) after a
   * complete response. The buffered data stays available to the entity until it is read or cancelled, then the stream
   * is closed. The stream counts as active until then.
   */
  case class IncomingCompleteAfterReset(buffer: IncomingStreamBuffer) extends ReceivingDataWithBuffer(Closed) {
    override def handle(event: StreamFrameEvent): StreamState = event match {
      // frames after the reset are ignored, for example a further RST_STREAM for DATA that was in flight
      case _: RstStreamFrame | _: ParsedHeadersFrame => this
      case d: DataFrame =>
        creditIgnoredData(d)
        this
      case _ => super.handle(event)
    }

    override def incrementWindow(delta: Int): StreamState = this
    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = this

    // the peer does not expect more frames on this stream
    override def incomingStreamCancelled(): StreamState = {
      buffer.discard()
      Closed
    }
  }

  case class HalfClosedRemoteWaitingForOutgoingStream(extraInitialWindow: Int) extends StreamState {
    // FIXME: DRY with below
    override def handle(event: StreamFrameEvent): StreamState = event match {
      case r: RstStreamFrame => Closed
      case w: WindowUpdateFrame =>
        // no OutStream exists yet to reject the increment on, so reject here to avoid an overflow later when it is transferred
        // the request is complete, so there is no entity to fail and nothing buffered to release
        if (extraInitialWindow.toLong + w.windowSizeIncrement > Int.MaxValue) resetKeepingSlot(w.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        else copy(extraInitialWindow = extraInitialWindow + w.windowSizeIncrement)
      case _: DataFrame | _: ParsedHeadersFrame =>
        // the route still holds the request, so the stream keeps its slot until the route answers
        receivedFrameAfterEndStream(event)
        ResetWaitingForOutgoingStream
      case _ => receivedUnexpectedFrame(event)
    }

    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = resetKeepingSlot(streamId, ErrorCode.PROTOCOL_ERROR)

    override def handleOutgoingCreated(outStream: OutStream, correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState =
      if (outStream.increaseWindow(extraInitialWindow)) HalfClosedRemoteSendingData(outStream)
      else {
        outStream.cancelStream()
        sendReset(outStream.streamId, ErrorCode.FLOW_CONTROL_ERROR)
        Closed
      }
    override def handleOutgoingCreatedAndFinished(correlationAttributes: Map[AttributeKey[_], _], headRequest: Boolean): StreamState = Closed
  }
  /**
   * They have closed the incoming stream, but the outgoing stream is still going.
   */
  case class HalfClosedRemoteSendingData(outStream: OutStream) extends StreamState with Sending {
    def handle(event: StreamFrameEvent): StreamState = event match {
      case r: RstStreamFrame =>
        outStream.cancelStream()
        Closed
      case w: WindowUpdateFrame => handleWindowUpdate(w)
      case _: DataFrame | _: ParsedHeadersFrame =>
        outStream.cancelStream()
        receivedFrameAfterEndStream(event)
        Closed
      case _ => receivedUnexpectedFrame(event)
    }

    override def handleOutgoingEnded(): StreamState = Closed
  }

  /**
   * The stream was reset by the server because the peer violated the protocol on it, but the route has not
   * answered the request yet. The stream counts as active until the response arrives, which is dropped. Frames of the peer are ignored.
   */
  case object ResetWaitingForOutgoingStream extends StreamState {
    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = this
    // No pull, cancel or outgoing end/failure can reach this state: the entity stream has ended or the
    // entity is strict, and no OutStream exists.
    def handle(event: StreamFrameEvent): StreamState = {
      event match {
        case d: DataFrame => creditIgnoredData(d)
        case _            => // all other frames are ignored, like the WINDOW_UPDATE, RST_STREAM and trailers of a reset stream
      }
      this
    }
  }

  // Flow-controlled frames received after sending RST_STREAM are counted toward the connection window, see
  // RFC 9113 section 5.1 (closed state)
  private def creditIgnoredData(d: DataFrame): Unit = {
    outstandingConnectionLevelWindow -= d.sizeInWindow
    if (outstandingConnectionLevelWindow < 0)
      pushGOAWAY(ErrorCode.FLOW_CONTROL_ERROR, "Received more data than connection-level window would allow")
    else {
      creditConnectionWindow()
      creditDiscardedStream(d)
    }
  }

  case object Closed extends StreamState {
    override def resetForInvalidWindowUpdate(streamId: Int): StreamState = this
    override def handleOutgoingEnded(): StreamState = this
    override def handleOutgoingFailed(cause: Throwable): StreamState = this

    def handle(event: StreamFrameEvent): StreamState = event match {
      // https://http2.github.io/http2-spec/#StreamStates
      // Endpoints MUST ignore WINDOW_UPDATE or RST_STREAM frames received in this state,
      case _: WindowUpdateFrame => this
      case r: RstStreamFrame =>
        discardedStreams.remove(r.streamId)
        this
      case d: DataFrame =>
        creditIgnoredData(d)
        this
      // trailers that the peer sends for a stream that was closed locally
      case h: ParsedHeadersFrame if discardedStreams.contains(h.streamId) =>
        if (h.endStream) discardedStreams.remove(h.streamId) else receivedUnexpectedFrame(event)
        this
      case _ if wasReset(event.streamId) || event.streamId > lastStreamIdOfGoAway => this
      case _ =>
        receivedUnexpectedFrame(event)
    }
  }

  class IncomingStreamBuffer(val streamId: Int, outlet: SubSourceOutlet[Any], declaredLength: Long, initialStreamWindow: Int = Http2Protocol.InitialWindowSize) extends OutHandler {
    private var buffer: ByteString = ByteString.empty
    private var receivedLength: Long = 0
    private var _contentLengthMismatch = false
    private var _resetByViolation = false
    private var trailingHeaders: Option[HttpEntity.ChunkStreamPart] = None
    private var trailerFailure: Throwable = null
    private var wasClosed: Boolean = false
    private var streamCreditSuppressed = false
    private var outstandingStreamWindow: Int = initialStreamWindow // adapt if we negotiate greater sizes by settings
    outlet.setHandler(this)

    // Set when user code materializes the entity source, which can run on any thread. The stage reads it when the
    // response completes, which is after the route returned, so the write is visible by then.
    @volatile private var materialized = false
    def markMaterialized(): Unit = materialized = true
    /** True once the entity source was materialized, the entity is being read then. */
    def wasRead: Boolean = materialized

    def onPull(): Unit = {
      incomingStreamPulled(streamId)
    }
    override def onDownstreamFinish(cause: Throwable): Unit = {
      debug(s"Incoming side of stream [$streamId]: ${if (isServer) "discarding request data" else "cancelling"} because downstream finished")
      incomingStreamCancelled(streamId)
    }

    private def dropBuffer(): Unit = {
      totalBufferedData -= buffer.length
      buffer = ByteString.empty
    }

    // gives back the connection window credit that the buffered data held
    private def releaseBuffer(): Unit =
      if (buffer.nonEmpty) {
        dropBuffer()
        updateWindows()
      }

    // Once discarding, the outlet is closed but the request is only done when the peer sent END_STREAM
    private var discarding = false
    def isDiscarding: Boolean = discarding
    def isDone: Boolean = if (discarding) wasClosed else outlet.isClosed

    /** Drops buffered data and ignores the rest of the request, giving back the connection window credit */
    def discard(): Unit = {
      discarding = true
      trailingHeaders = None
      releaseBuffer()
    }

    /** Like `discard` for a stream that is reset right away, so only the connection window is credited. */
    def discardWithoutStreamCredit(): Unit = {
      streamCreditSuppressed = true
      discard()
    }

    /** Fails the entity stream and discards the rest of the request, used when the response is done before an unread request */
    def abandon(): Unit = {
      if (!outlet.isClosed) outlet.fail(Http2StreamHandling.RequestEntityAbandonedException)
      discard()
    }

    /** For a response without content, where the entity stream is not used and only the end of the stream is awaited */
    def expectNoContent(): Unit = {
      outlet.complete()
      discard()
    }

    /** The window that the peer has left for DATA on this stream */
    def remainingStreamWindow: Int = outstandingStreamWindow

    /** True after the peer violated the stream (DATA over the stream window, or DATA or trailers after END_STREAM), the stream has been reset then. */
    def resetByViolation: Boolean = _resetByViolation

    /** True after DATA did not add up to the declared content-length, the entity stream has been failed then. */
    def contentLengthMismatch: Boolean = _contentLengthMismatch

    def onDataFrame(data: DataFrame): Unit =
      if (wasClosed) {
        totalBufferedData -= data.payload.length // not buffered
        resetAfterEndStream()
      } else {
        wasClosed = data.endStream

        outstandingStreamWindow -= data.sizeInWindow
        if (outstandingStreamWindow < 0) {
          totalBufferedData -= data.payload.length // not buffered
          fail(Http2StreamHandling.FlowControlViolatedException)
          trailingHeaders = None
          _resetByViolation = true
          sendReset(streamId, ErrorCode.FLOW_CONTROL_ERROR)
          // also close response delivery if that has already started
          multiplexer.closeStream(streamId)
        } else if (declaredLength >= 0 && exceedsOrMissesDeclaredLength(data)) {
          totalBufferedData -= buffer.length + data.payload.length // the frame was already counted
          buffer = ByteString.empty
          trailingHeaders = None
          wasClosed = true
          _contentLengthMismatch = true
          val comparison = if (receivedLength > declaredLength) "more than" else s"only $receivedLength bytes, fewer than"
          if (!outlet.isClosed)
            outlet.fail(contentLengthException(streamId, s"Received $comparison the content-length of $declaredLength bytes declared for stream [$streamId]"))
        } else if (discarding) {
          // only the connection window is credited (by the caller), so the peer stops sending on this stream
          totalBufferedData -= data.payload.length
        } else {
          buffer ++= data.payload
          debug(s"Received DATA ${data.sizeInWindow} for stream [$streamId], remaining window space now $outstandingStreamWindow, buffered: ${buffer.length}")
          dispatchNextChunk()
          // no chunk is dispatched for a padding-only frame, so the padding would not be credited back otherwise
          if (data.payload.isEmpty && data.padding > 0) updateWindows()
        }
      }
    private def exceedsOrMissesDeclaredLength(data: DataFrame): Boolean = {
      receivedLength += data.payload.length
      receivedLength > declaredLength || (data.endStream && receivedLength != declaredLength)
    }
    // RFC 9113 sections 5.1 and 6.1: a frame on a half-closed (remote) stream is a stream error
    private def resetAfterEndStream(): Unit = {
      fail(Http2StreamHandling.StreamClosedException)
      trailingHeaders = None
      _resetByViolation = true
      sendReset(streamId, ErrorCode.STREAM_CLOSED)
    }
    def onTrailingHeaders(headers: ParsedHeadersFrame): Unit = {
      if (wasClosed) resetAfterEndStream()
      else {
        if (!discarding) {
          try trailingHeaders = wrapTrailingHeaders(headers)
          catch { case NonFatal(ex) => trailerFailure = ex } // the entity fails once buffered data is consumed
        }
        if (headers.endStream)
          // simulate end stream by empty dataframe
          onDataFrame(DataFrame(headers.streamId, endStream = true, ByteString.empty))
        else
          pushGOAWAY(Http2Protocol.ErrorCode.PROTOCOL_ERROR, "Got unexpected mid-stream HEADERS frame")
      }
    }
    def onRstStreamFrame(rst: RstStreamFrame): Unit =
      onClosedByPeer(new PeerClosedStreamException(rst.streamId, rst.errorCode))

    /** Fails the entity, drops the buffered data and credits the connection window for it. */
    def onClosedByPeer(cause: Throwable): Unit = {
      if (!outlet.isClosed) outlet.fail(cause)
      trailingHeaders = None
      wasClosed = true
      releaseBuffer()
    }

    def dispatchNextChunk(): Unit = {
      if (buffer.nonEmpty && outlet.isAvailable) {
        val dataSize = buffer.length min settings.requestEntityChunkSize
        outlet.push(buffer.take(dataSize))
        buffer = buffer.drop(dataSize)

        totalBufferedData -= dataSize

        debug(s"Dispatched chunk of $dataSize for stream [$streamId], remaining window space now $outstandingStreamWindow, buffered: ${buffer.length}")
        updateWindows()
      }
      if (buffer.isEmpty && wasClosed && (trailerFailure ne null)) {
        if (!outlet.isClosed) outlet.fail(trailerFailure)
        trailerFailure = null
      } else if (buffer.isEmpty && wasClosed) {
        trailingHeaders match {
          case Some(trailer) =>
            if (outlet.isAvailable) {
              outlet.push(trailer)
              trailingHeaders = None
              outlet.complete()
            }
          case None =>
            outlet.complete()
        }

      }
    }

    private def updateWindows(): Unit = {
      val IncomingFlowController.WindowIncrements(flowConnectionLevel, streamLevel) = flowController.onStreamDataDispatched(
        outstandingConnectionLevelWindow, totalBufferedData,
        outstandingStreamWindow, buffer.length)
      val connectionLevel = flowConnectionLevel max collectingCredit()

      sendConnectionCredit(connectionLevel)
      if (streamLevel > 0 && !wasClosed && !streamCreditSuppressed /* No reason to update window on closed streams */ ) {
        pushControlFrame(WindowUpdateFrame(streamId, streamLevel))
        outstandingStreamWindow += streamLevel
      }

      debug(
        s"adjusting con-level window by $connectionLevel, stream-level window by $streamLevel, " +
          s"remaining window space now $outstandingStreamWindow, buffered: ${buffer.length}, " +
          s"remaining connection window space now $outstandingConnectionLevelWindow, total buffered: $totalBufferedData")
    }

    /** True once the peer finished the stream, buffered data may still be waiting to be read. */
    def isEndStreamReceived: Boolean = wasClosed

    /** Fails the entity and drops the buffered data without crediting it, the caller credits the connection window. */
    def fail(cause: Throwable): Unit = {
      dropBuffer()
      if (!outlet.isClosed) outlet.fail(cause)
    }

    def shutdown(): Unit = fail(streamShutdownCause)
  }

  trait OutStream {
    def streamId: Int
    def canSend: Boolean
    def cancelStream(): Unit
    def endStreamIfPossible(): Option[FrameEvent]
    def nextFrame(maxBytesToSend: Int): DataFrame

    /**
     * @return true if the window was increased, false if it would have exceeded the maximum allowed
     *         value (2^31-1), in which case the window was left untouched
     */
    def increaseWindow(delta: Int): Boolean
    def isDone: Boolean
  }
  object OutStream {
    def apply(sub: Http2SubStream): OutStream = {
      val info = new OutStreamImpl(sub.streamId, OptionVal.None, multiplexer.currentInitialWindow, sub.trailingHeaders)
      sub.data match {
        case Right(data) =>
          val subIn = new SubSinkInlet[Any](s"substream-in-${sub.streamId}")
          info.registerIncomingData(subIn)
          data.runWith(subIn.sink)(subFusingMaterializer)
        case Left(data) =>
          info.addAllData(data)
      }
      info
    }
  }
  final class OutStreamImpl(
    val streamId:           Int,
    private var maybeInlet: OptionVal[SubSinkInlet[_]],
    var outboundWindowLeft: Int,
    var trailer:            OptionVal[ParsedHeadersFrame]
  ) extends InHandler with OutStream {
    private def inlet: SubSinkInlet[_] = maybeInlet.get

    private var buffer: ByteString = ByteString.empty
    private var upstreamClosed: Boolean = false
    private var isEnqueued: Boolean = false
    var endStreamSent: Boolean = false

    /** Designates whether nextFrame can be called to get the next frame. */
    def canSend: Boolean = buffer.nonEmpty && outboundWindowLeft > 0
    def isDone: Boolean = endStreamSent

    def enqueueIfPossible(): Unit =
      if (canSend && !isEnqueued) {
        isEnqueued = true
        enqueueOutStream(streamId)
      }

    def registerIncomingData(inlet: SubSinkInlet[_]): Unit = {
      require(!maybeInlet.isDefined)

      this.maybeInlet = OptionVal.Some(inlet)
      inlet.pull()
      inlet.setHandler(this)
    }
    def addAllData(data: ByteString): Unit = {
      require(buffer.isEmpty)
      buffer = data
      upstreamClosed = true
      enqueueIfPossible()
    }

    def nextFrame(maxBytesToSend: Int): DataFrame = {
      val toTake = maxBytesToSend min buffer.length min outboundWindowLeft
      val toSend = buffer.take(toTake)
      require(toSend.nonEmpty)

      outboundWindowLeft -= toTake
      buffer = buffer.drop(toTake)

      val endStream = upstreamClosed && buffer.isEmpty && trailer.isEmpty
      if (endStream) {
        endStreamSent = true
      } else
        maybePull()

      debug(s"[$streamId] sending ${toSend.length} bytes, endStream = $endStream, remaining buffer [${buffer.length}], remaining stream-level WINDOW [$outboundWindowLeft]")

      // Multiplexer will enqueue for us if we report more data being available
      // We cannot call `multiplexer.enqueueOutStream` from here because this is called from the multiplexer.
      isEnqueued = !isDone && canSend

      DataFrame(streamId, endStream, toSend)
    }

    private def readyToSendFinalFrame: Boolean = upstreamClosed && !endStreamSent && buffer.isEmpty

    def endStreamIfPossible(): Option[FrameEvent] =
      if (readyToSendFinalFrame) {
        val finalFrame = trailer.getOrElse(DataFrame(streamId, endStream = true, ByteString.empty))
        endStreamSent = true
        Some(finalFrame)
      } else
        None

    private def maybePull(): Unit =
      // TODO: Check that buffer is not too much over the limit (which we might warn the user about)
      //       The problem here is that backpressure will only work properly if batch elements like
      //       ByteString have a reasonable size.
      if (!upstreamClosed && buffer.length < multiplexer.maxBytesToBufferPerSubstream && !inlet.hasBeenPulled && !inlet.isClosed) inlet.pull()

    /** Cleans up internal state (but not external) */
    private def cleanupStream(): Unit = {
      buffer = ByteString.empty
      upstreamClosed = true
      endStreamSent = true
      maybeInlet match {
        case OptionVal.Some(inlet) => inlet.cancel()
        case _                     => // nothing to clean up
      }
    }

    def cancelStream(): Unit = {
      cleanupStream()
      if (isEnqueued) multiplexer.closeStream(streamId)
    }
    def bufferedBytes: Int = buffer.length

    override def increaseWindow(increment: Int): Boolean =
      if (increment < 0) true
      else if (outboundWindowLeft.toLong + increment > Int.MaxValue) false
      else {
        outboundWindowLeft += increment
        debug(s"Updating window for $streamId by $increment to $outboundWindowLeft buffered bytes: $bufferedBytes")
        enqueueIfPossible()
        true
      }

    // external callbacks, need to make sure that potential stream state changing events are run through the state machine
    override def onPush(): Unit = {
      inlet.grab() match {
        case newData: ByteString          => buffer ++= newData
        case HttpEntity.Chunk(newData, _) => buffer ++= newData
        case HttpEntity.LastChunk(_, headers) =>
          if (headers.nonEmpty && !trailer.isEmpty)
            log.warning("Found both an attribute with trailing headers, and headers in the `LastChunk`. This is not supported.")
          trailer = OptionVal.Some(ParsedHeadersFrame(streamId, endStream = true, HttpMessageRendering.renderHeaders(headers.filterNot(h => HttpMessageRendering.isDroppedFromTrailer(h.lowercaseName, h.value)), log, isServer, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable), None, None))
        case _ => throw new IllegalArgumentException("Unexpected stream element") // compiler completeness check pleaser
      }

      maybePull()

      // else wait for more data being drained
      enqueueIfPossible() // multiplexer might call pullNextFrame which goes through the state machine => OK
    }

    override def onUpstreamFinish(): Unit = {
      upstreamClosed = true

      endStreamIfPossible().foreach { frame =>
        multiplexer.pushControlFrame(frame)
        // also notify state machine that stream is done
        handleOutgoingEnded(streamId)
        cleanupStream()
      }
    }
    override def onUpstreamFailure(ex: Throwable): Unit = {
      val streamKind = if (isServer) "HTTP/2 Response" else "HTTP/2 Request"
      ex match {
        case pcse: PeerClosedStreamException if pcse.numericErrorCode == Http2Protocol.ErrorCode.NO_ERROR.id &&
          !pcse.isInstanceOf[Http2StreamHandling.ResponseCutOffByGoAwayException] =>
          // peer aborted transmission gracefully (NO_ERROR), cancel the stream rather than treating it as an error
          streamFailureLog.debug(s"$streamKind stream for [stream $streamId] was cancelled with NO_ERROR. Cancelling stream.")
          sendReset(streamId, Http2Protocol.ErrorCode.CANCEL)
        case _ =>
          streamFailureLog.warning(ex, s"$streamKind stream for [stream $streamId] failed with '${ex.getMessage}'. Resetting stream.")
          sendReset(streamId, Http2Protocol.ErrorCode.INTERNAL_ERROR)
      }
      handleOutgoingFailed(streamId, ex)
      cancelStream() // the stream may still wait in the multiplexer queue
    }
  }
  // needed once PUSH_PROMISE support was added
  //case object ReservedLocal extends IncomingStreamState
  //case object ReservedRemote extends IncomingStreamState
}
private[http2] object Http2StreamHandling {
  /** What the status of a response says about its content. */
  sealed trait ResponseKind
  object ResponseKind {
    /** 1xx, the final response is still to come. */
    case object Interim extends ResponseKind
    /** 204 or 304 */
    case object NoContent extends ResponseKind
    case object HasContent extends ResponseKind
  }

  val RequestEntityAbandonedException = new IllegalStateException("The HTTP/2 response was completed before the request entity was fully received") with NoStackTrace
  val WindowOverflowException = new IllegalStateException("The HTTP/2 stream was reset because the peer overflowed the stream-level flow-control window with WINDOW_UPDATE") with NoStackTrace
  val FlowControlViolatedException = new IllegalStateException("The HTTP/2 stream was reset because the peer exceeded the stream-level flow-control window") with NoStackTrace
  val StreamClosedException = new IllegalStateException("The HTTP/2 stream was reset because the peer sent a DATA or HEADERS frame after END_STREAM") with NoStackTrace
  val InvalidWindowUpdateException = new IllegalStateException("The HTTP/2 stream was reset because the peer sent a WINDOW_UPDATE with an increment of 0") with NoStackTrace
  val ConnectionWasAbortedException = new IllegalStateException("The HTTP/2 connection was shut down while the request was still ongoing") with NoStackTrace
  val ResponseIncompleteAfterServerClosedException =
    new IllegalStateException("The server closed the HTTP/2 connection before the response was complete") with NoStackTrace
  val UnreadEntityAfterServerClosedException =
    new IllegalStateException("The server closed the HTTP/2 connection and no response entity was read within akka.http.client.idle-timeout") with NoStackTrace

  /**
   * The server reset the stream of a request before the response headers, or refused it with a GOAWAY, or the client
   * reset the stream after an invalid WINDOW_UPDATE before the response headers (`resetByClient`).
   * The client also refuses a request that it takes after the server closed the connection.
   * Carries the correlation attributes of that request, and for a GOAWAY of all refused requests as `refusedRequests`.
   */
  final class RequestStreamResetException(
    streamId: Int, errorCode: ErrorCode, val correlationAttributes: Map[AttributeKey[_], _],
    val refusedRequests: Seq[(Int, Map[AttributeKey[_], _])] = Nil, resetByClient: Boolean = false)
    extends PeerClosedStreamException(streamId, errorCode.toString, errorCode.id, resetByClient)

  /**
   * The request entity failed before the response headers arrived, the stream was reset.
   * Carries the correlation attributes of that request.
   */
  final class RequestEntityFailedException(streamId: Int, val correlationAttributes: Map[AttributeKey[_], _], cause: Throwable)
    extends IllegalStateException(s"The request entity of HTTP/2 stream [$streamId] failed before the response headers were received", cause) with NoStackTrace

  /**
   * Fails a response entity that a GOAWAY cut off after the response headers. The server may have processed the request,
   * so this has the error code of the GOAWAY and not REFUSED_STREAM.
   */
  final class ResponseCutOffByGoAwayException(streamId: Int, errorCode: ErrorCode, lastStreamId: Int)
    extends PeerClosedStreamException(streamId, errorCode) {
    override def getMessage: String =
      f"Response on stream with ID [$streamId%d] was cut off by a GOAWAY with code $errorCode%s(0x${errorCode.id}%02x) and last stream id [$lastStreamId%d]. The server may have processed the request."
  }

  /** Fails an incoming entity that is still incomplete when the outgoing side of its stream fails. */
  final class OutgoingFailedException(cause: Throwable)
    extends IllegalStateException("The HTTP/2 stream was closed because its other direction failed before the incoming data was complete", cause) with NoStackTrace
}
