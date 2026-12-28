/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.annotation.InternalApi
import akka.event.LoggingAdapter
import akka.http.impl.engine.http2.FrameEvent._
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode.FLOW_CONTROL_ERROR
import akka.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import akka.http.impl.engine.http2.Http2Compliance.Http2ProtocolException
import akka.http.impl.engine.http2.RequestParsing.isLegacyConnectionField
import akka.http.impl.engine.http2.client.ResponseParsing
import akka.http.impl.engine.parsing.HttpHeaderParser
import akka.http.impl.engine.http2.client.PersistentConnection
import akka.http.impl.engine.server.ServerTerminator
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ AttributeKey, ContentType, HttpEntity, HttpHeader }
import akka.http.scaladsl.model.headers.`Content-Type`
import akka.http.scaladsl.model.HttpEntity.ChunkStreamPart
import akka.http.scaladsl.model.HttpEntity.LastChunk
import akka.http.scaladsl.settings.{ Http2ClientSettings, Http2CommonSettings, Http2ServerSettings }
import akka.macros.LogHelper
import akka.stream.{ Attributes, BidiShape, Inlet, Outlet }
import akka.stream.scaladsl.Source
import akka.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler, OutHandler, StageLogging, TimerGraphStageLogic }
import akka.util.{ ByteString, OptionVal }

import scala.collection.immutable
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/**
 * INTERNAL API
 */
@InternalApi
private[http2] class Http2ClientDemux(http2Settings: Http2ClientSettings, masterHttpHeaderParser: HttpHeaderParser, override val idleTimeout: Duration)
  extends Http2Demux(http2Settings, initialRemoteSettings = Nil, upgraded = false, isServer = false) {

  // throws Http2ProtocolException for a malformed trailer block, which fails the response entity
  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[ChunkStreamPart] = {
    headers.headerParseErrorDetails.foreach(details =>
      throw new Http2ProtocolException(s"Malformed response trailer: ${details.info.summary.stripPrefix("Malformed request: ")}"))
    val headerParser = masterHttpHeaderParser.createShallowCopy()
    val trailers = headers.keyValuePairs.collect {
      case (name, _) if name.startsWith(":") =>
        throw new Http2ProtocolException(s"Malformed response trailer: Unexpected pseudo-header '$name' in trailer")
      case (name, value) if !isLegacyConnectionField(name) =>
        value match {
          case h: HttpHeader   => h
          case ct: ContentType => `Content-Type`(ct)
          case s: String       => ResponseParsing.parseResponseHeaderPair(headerParser, name, s, "response trailer")
          case other           => throw new IllegalStateException(s"Unexpected trailer value $other")
        }
    }
    Some(LastChunk(extension = "", trailers.toList))
  }

  override def completionTimeout: FiniteDuration = http2Settings.completionTimeout
}

/**
 * INTERNAL API
 */
@InternalApi
private[http2] class Http2ServerDemux(http2Settings: Http2ServerSettings, initialRemoteSettings: immutable.Seq[Setting], upgraded: Boolean, override val streamFailureLogOverride: Option[LoggingAdapter] = None)
  extends Http2Demux(http2Settings, initialRemoteSettings, upgraded, isServer = true) {
  // We don't provide access to incoming trailing request headers on the server side
  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[ChunkStreamPart] = None

  def completionTimeout: FiniteDuration = throw new IllegalArgumentException("Completion timeout not supported for servers")
  def idleTimeout: Duration = throw new IllegalArgumentException("Idle timeout not supported for servers")
}

/**
 * INTERNAL API
 */
@InternalApi
private[http2] object ConfigurablePing {
  case object Tick
  // single instance used each time, only a single ping in flight ever so no need to use changing payloads
  val Ping = PingFrame(false, ByteString("abcdefgh"))

  object PingState {
    def apply(settings: Http2CommonSettings): PingState = {
      if (settings.pingInterval == 0.seconds) DisabledPingState
      else {
        // this means timeout is always one tick, but ping interval can be multiple ticks
        val tickInterval =
          if (settings.pingTimeout == Duration.Zero) settings.pingInterval
          else settings.pingInterval.min(settings.pingTimeout)
        new EnabledPingState(
          tickInterval,
          pingEveryNTickWithoutData = settings.pingInterval.toMillis / tickInterval.toMillis
        )
      }
    }
  }
  trait PingState {
    def tickInterval(): Option[FiniteDuration]
    def onDataFrameSeen(): Unit
    def onPingAck(): Unit
    def onTick(): Unit
    def clear(): Unit
    def shouldEmitPing(): Boolean
    def sendingPing(): Unit
    def pingAckOverdue(): Boolean
  }
  object DisabledPingState extends PingState {
    def tickInterval(): Option[FiniteDuration] = None
    def onDataFrameSeen(): Unit = ()
    def onPingAck(): Unit = ()
    def onTick(): Unit = ()
    def clear(): Unit = ()
    def shouldEmitPing(): Boolean = false
    def sendingPing(): Unit = ()
    def pingAckOverdue(): Boolean = false
  }
  final class EnabledPingState(_tickInterval: FiniteDuration, pingEveryNTickWithoutData: Long) extends PingState {
    private var ticksWithoutData = 0L
    private var ticksSincePing = 0L
    private var pingInFlight = false

    def tickInterval(): Option[FiniteDuration] = Some(_tickInterval)

    def onDataFrameSeen(): Unit = {
      ticksWithoutData = 0L
    }
    def onPingAck(): Unit = {
      ticksSincePing = 0L
      pingInFlight = false
    }
    def onTick(): Unit = {
      ticksWithoutData += 1L
      if (pingInFlight) ticksSincePing += 1L
    }
    def clear(): Unit = {
      ticksWithoutData = 0L
      ticksSincePing = 0L
    }
    def shouldEmitPing(): Boolean =
      ticksWithoutData > 0L && ticksWithoutData % pingEveryNTickWithoutData == 0

    def sendingPing(): Unit = {
      ticksSincePing = 0L
      pingInFlight = true
    }

    def pingAckOverdue(): Boolean = {
      pingInFlight && ticksSincePing > 1L
    }
  }
}

/**
 * INTERNAL API
 *
 * This stage contains all control logic for handling frames and (de)muxing data to/from substreams.
 *
 * The BidiStage consumes and produces FrameEvents from the network. It will output one Http2SubStream
 * for incoming frames per substream and likewise accepts a single Http2SubStream per substream with
 * outgoing frames.
 *
 * (An alternative API would just push a BidiHttp2SubStream(subStreamFlow: Flow[StreamFrameEvent, StreamFrameEvent])
 *  similarly to IncomingConnection. This would more accurately model the one-to-one relation between incoming and
 *  outgoing Http2Substream directions but wouldn't stack so nicely with other BidiFlows.)
 *
 * Backpressure logic:
 *
 *  * read all incoming frames without applying backpressure
 *    * this ensures that all "control" frames are read in a timely manner
 *    * though, make sure limits are not exceeded
 *      * max connection limit (which limits number of parallel requests)
 *      * window sizes for incoming data frames
 *    * that means we need to buffer incoming substream data until the user handler (consuming the source in the Http2SubStream)
 *      will read it
 *    * per-connection and per-stream window updates should reflect how much data was (not) yet passed
 *      into the user handler and therefore are the main backpressure mechanism towards the peer
 *  * for the outgoing frame side we need to decide which frames to send per incoming demand
 *    * control frames (settings, ping, acks, window updates etc.) -> responses to incoming frames
 *    * substream frames -> incoming frame data from substreams
 *    * to be able to make a decision some data must already be buffered for those two sources of incoming frames
 *
 * Demultiplexing:
 *  * distribute incoming frames to their respective targets:
 *    * control frames: handled internally, may generate outgoing control frames directly
 *    * incoming HEADERS frames: creates a new Http2SubStream including a SubSource that will receive all upcoming
 *      data frames
 *    * incoming data frames: buffered and pushed to the SubSource of the respective substream
 *
 * Multiplexing:
 *  * schedule incoming frames from multiple sources to be pushed onto the shared medium
 *    * control frames: as generated from the stage itself (should probably preferred over everything else)
 *    * Http2SubStream produced by the user handler: read and push initial frame ASAP
 *    * outgoing data frames for each of the substreams: will comprise the bulk of the data and is
 *      where any clever, prioritizing, etc. i.e. tbd later sending strategies will apply
 *
 * In the best case we could just flattenMerge the outgoing side (hoping for the best) but this will probably
 * not work because the sending decision relies on dynamic window size and settings information that will be
 * only available in this stage.
 *
 * @param initialRemoteSettings sequence of settings received on the initial header sent from
 *                              the client in an ' HTTP2-Settings:' header. This parameter should only be used
 *                              on the server end of a connection.
 */
@InternalApi
private[http2] abstract class Http2Demux(http2Settings: Http2CommonSettings, initialRemoteSettings: immutable.Seq[Setting], upgraded: Boolean, isServer: Boolean)
  extends GraphStageWithMaterializedValue[BidiShape[Http2SubStream, FrameEvent, FrameEvent, Http2SubStream], ServerTerminator] {
  stage =>
  val frameIn = Inlet[FrameEvent]("Demux.frameIn")
  val frameOut = Outlet[FrameEvent]("Demux.frameOut")

  val substreamOut = Outlet[Http2SubStream]("Demux.substreamOut")
  val substreamIn = Inlet[Http2SubStream]("Demux.substreamIn")

  override val shape =
    BidiShape(substreamIn, frameOut, frameIn, substreamOut)

  def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[HttpEntity.ChunkStreamPart]
  def completionTimeout: FiniteDuration
  def idleTimeout: Duration
  def streamFailureLogOverride: Option[LoggingAdapter] = None

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, ServerTerminator) = {
    object Logic extends TimerGraphStageLogic(shape) with Http2MultiplexerSupport with Http2StreamHandling with GenericOutletSupport with StageLogging with LogHelper with ServerTerminator {
      logic =>

      override def streamFailureLog: LoggingAdapter = stage.streamFailureLogOverride.getOrElse(log)

      import Http2Demux.CompletionTimeout
      import Http2Demux.GoAwayGracePeriod
      import Http2Demux.UnreadEntitiesCheck

      def wrapTrailingHeaders(headers: ParsedHeadersFrame): Option[HttpEntity.ChunkStreamPart] = stage.wrapTrailingHeaders(headers)

      override def isServer: Boolean = stage.isServer

      override def settings: Http2CommonSettings = http2Settings

      override def isUpgraded: Boolean = upgraded

      // A managed persistent connection is told about a GOAWAY, so that it can send requests on another connection
      private val managed = inheritedAttributes.get[PersistentConnection.Managed]
      // Set when the managed connection sends no more requests, so this one closes once its streams have ended
      private var recycled: Boolean = false
      private val recycleCallback = getAsyncCallback[Unit] { _ =>
        recycled = true
        if (!isClosed(frameOut)) multiplexer.pushControlFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString("Connection recycled.")))
        completeIfDone()
      }

      override protected def logSource: Class[_] = if (isServer) classOf[Http2ServerDemux] else classOf[Http2ClientDemux]

      // cache debug state at the beginning to avoid that this has to be queried all the time
      override lazy val isDebugEnabled: Boolean = super.isDebugEnabled

      private val terminationPromise = Promise[Http.HttpTerminated]()
      private var terminating: Boolean = false
      private var goAwayGracePeriodElapsed: Boolean = false
      private var lastIdBeforeTermination: Int = 0
      // Set when the CLIENT receives a GOAWAY from the server (as opposed to the server sending one).
      // In this case we do not need to flush pending outgoing data before closing.
      private var clientReceivedGoAway: Boolean = false
      private var receivedRequests: Int = 0
      private var remoteSettingsReceived: Boolean = false
      private val terminateCallback = getAsyncCallback[FiniteDuration](triggerTermination)
      override def terminate(deadline: FiniteDuration)(implicit ex: ExecutionContext): Future[Http.HttpTerminated] = {
        terminateCallback.invoke(deadline)
        terminationPromise.future
      }
      private def triggerTermination(deadline: FiniteDuration): Unit =
        // check if we are already terminating, otherwise start termination
        if (!terminating) {
          if (deadline == Duration.Zero) {
            log.debug("Termination of this connection was triggered. Sending GOAWAY and waiting for open requests to complete for {}.", CompletionTimeout)
            terminating = true
            goAwayGracePeriodElapsed = true
            pushGOAWAY(ErrorCode.NO_ERROR, "Voluntary connection close.")
            lastIdBeforeTermination = lastStreamId()
            completeIfDone()
          } else {
            log.debug("Termination of this connection was triggered. Sending GOAWAY and waiting for open requests to complete for {}.", deadline)
            terminating = true
            // First GOAWAY per RFC 7540 §6.8: use last-stream-id = Int.MaxValue to signal graceful
            // shutdown intent. The client must stop initiating new streams, but streams already in
            // flight before the client receives this frame may still arrive. We accept those during
            // the grace period by keeping lastIdBeforeTermination at Int.MaxValue for now.
            multiplexer.pushControlFrame(GoAwayFrame(Int.MaxValue, ErrorCode.NO_ERROR, ByteString("Voluntary connection close.")))
            lastIdBeforeTermination = Int.MaxValue
            scheduleOnce(GoAwayGracePeriod, http2Settings.goawayGracePeriod)
          }
          if (!isClosed(frameOut))
            scheduleOnce(CompletionTimeout, deadline)
        }

      def frameOutFinished(): Unit = {
        // make sure we clean up/fail substreams with a custom failure before stage is canceled
        // and substream autoclean kicks in
        shutdownStreamHandling()
      }

      override def pushFrameOut(event: FrameEvent): Unit = {
        pingState.onDataFrameSeen()
        if (!serverClosed) push(frameOut, event)
      }

      val multiplexer: Http2Multiplexer with OutHandler = createMultiplexer(StreamPrioritizer.First)
      setHandler(frameOut, multiplexer)

      val pingState = ConfigurablePing.PingState(http2Settings)

      // Send initial settings based on the local application.conf. For simplicity, these settings are
      // enforced immediately even before the acknowledgement is received.
      // Reminder: the receiver of a SETTINGS frame must process them in the order they are received.
      val initialLocalSettings: immutable.Seq[Setting] = immutable.Seq(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, http2Settings.maxConcurrentStreams),
        Setting(SettingIdentifier.SETTINGS_MAX_HEADER_LIST_SIZE, http2Settings.maxHeaderListSize)
      ) ++
        immutable.Seq(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 0)).filter(_ => !isServer) // only on client

      override def preStart(): Unit = {
        if (initialRemoteSettings.nonEmpty) {
          debug(s"Applying ${initialRemoteSettings.length} initial settings!")
          applyRemoteSettings(initialRemoteSettings)
        }

        pullFrameIn()
        // applyRemoteSettings may or may not have pulled `substreamIn` already
        tryPullSubStreams()

        // both client and server must send a settings frame as first frame
        multiplexer.pushControlFrame(SettingsFrame(initialLocalSettings))

        managed.foreach(_.recycle.future.foreach(recycleCallback.invoke)(ExecutionContext.parasitic))

        pingState.tickInterval().foreach(interval =>
          // to limit overhead rather than constantly rescheduling a timer and looking at system time we use a constant timer
          scheduleWithFixedDelay(ConfigurablePing.Tick, interval, interval)
        )
      }

      override def pushGOAWAY(errorCode: ErrorCode, debug: String): Unit = {
        val frame = GoAwayFrame(lastStreamId(), errorCode, ByteString(debug))
        multiplexer.pushControlFrame(frame)
        // After a connection error the client won't get any more responses, so fail the outstanding requests.
        // Deferred because this can be called from within the stream state machine.
        if (!isServer && errorCode != ErrorCode.NO_ERROR) {
          val cause = new Http2Compliance.Http2ProtocolException(errorCode, s"HTTP/2 connection closed after sending GOAWAY with $errorCode: $debug")
          abortConnectionCallback.invoke((cause, cause))
        }
      }

      override def failConnection(cause: Throwable): Unit = {
        // RFC 9113 section 6.8: say goodbye before closing the connection. The last stream id is 0
        // because the client never receives peer-initiated streams.
        multiplexer.pushControlFrame(GoAwayFrame(0, ErrorCode.NO_ERROR, ByteString(cause.getMessage)))
        abortConnectionCallback.invoke((cause, Http2StreamHandling.ConnectionWasAbortedException))
      }

      override protected def streamShutdownCause: Throwable =
        if (streamsAbortedWith ne null) streamsAbortedWith else Http2StreamHandling.ConnectionWasAbortedException

      private var connectionAborted: Throwable = null
      private var streamsAbortedWith: Throwable = null
      private val abortConnectionCallback = getAsyncCallback[(Throwable, Throwable)] { case (cause, streamsCause) => abortConnection(cause, streamsCause) }

      private def cancelWithoutCompleting[T](in: Inlet[T], onEnd: () => Unit = () => ()): Unit =
        if (!isClosed(in)) {
          cancel(in)
          // With a non-zero `stream-cancellation-delay` the cancellation takes effect late. Until then, upstream failure or
          // completion would terminate the stage and drop a queued GOAWAY or undelivered responses, so don't let them.
          setHandler(in, new InHandler {
            override def onPush(): Unit = ()
            override def onUpstreamFinish(): Unit = onEnd()
            override def onUpstreamFailure(ex: Throwable): Unit = onEnd()
          })
        }

      private def abortConnection(cause: Throwable, streamsCause: Throwable, deliverBufferedResponses: Boolean = false): Unit =
        if (connectionAborted eq null) {
          connectionAborted = cause
          streamsAbortedWith = streamsCause
          shutdownStreamHandling()
          // also replaces an `onEnd` action, which would complete the responses instead of failing them with the cause
          cancelWithoutCompleting(frameIn)
          if (deliverBufferedResponses && !isClosed(substreamOut)) {
            // The request side stays open until the failure is delivered, so that the connection owner
            // does not fail responses that are still buffered. Requests arriving meanwhile are refused too.
            bufferedSubStreamOutput.failAfterBuffered {
              if (!isClosed(substreamIn)) cancel(substreamIn)
              refusedStreamFailure
            }
          } else {
            cancelWithoutCompleting(substreamIn)
            if (!isClosed(substreamOut)) bufferedSubStreamOutput.fail(cause)
          }
          completeIfDone() // completes frameOut once the GOAWAY was flushed
        }
      private[this] var allowReadingIncomingFrames: Boolean = true
      override def allowReadingIncomingFrames(allow: Boolean): Unit = {
        if (allow != allowReadingIncomingFrames)
          if (allow) {
            debug("Resume reading incoming frames")
            if (!hasBeenPulled(frameIn) && !isClosed(frameIn)) pull(frameIn)
          } else debug("Suspended reading incoming frames") // can't retract pending pull but that's ok

        allowReadingIncomingFrames = allow
      }
      def pullFrameIn(): Unit = if (allowReadingIncomingFrames && !hasBeenPulled(frameIn) && !isClosed(frameIn)) pull(frameIn)

      def tryPullSubStreams(): Unit = {
        // every request that arrives after the server closed the connection is refused, so don't ask for more
        if (!serverClosed && !hasBeenPulled(substreamIn) && !isClosed(substreamIn)) {
          // While we don't support PUSH_PROMISE there's only capacity control on the client
          if (isServer) pull(substreamIn)
          else if (!terminating && hasCapacityToCreateStreams) pull(substreamIn)
        }
      }

      // -----------------------------------------------------------------
      setHandler(frameIn, new InHandler {

        def onPush(): Unit = {
          val frame = grab(frameIn)
          frame match {
            case _: PingFrame => // handle later
            case _            => pingState.onDataFrameSeen()
          }
          frame match {
            case WindowUpdateFrame(streamId, increment) if streamId == 0 /* else fall through to StreamFrameEvent */ =>
              if (!multiplexer.updateConnectionLevelWindow(increment))
                pushGOAWAY(FLOW_CONTROL_ERROR, s"WINDOW_UPDATE increment $increment would overflow the connection-level flow-control window")
            case p: PriorityFrame => multiplexer.updatePriority(p)
            case s: StreamFrameEvent =>
              if (!terminating)
                handleStreamEvent(s)
              else if (s.streamId <= lastIdBeforeTermination)
                handleStreamEvent(s)
              else if (!isServer && s.streamId <= lastStreamId())
                // the client opened this stream, late DATA must still be credited to the connection window
                handleStreamEvent(s)
              else if (!s.isInstanceOf[RstStreamFrame]) // never answer RST_STREAM with RST_STREAM (RFC 9113 section 5.4.2)
                // make clear that we are not accepting any more data on other streams
                multiplexer.pushControlFrame(RstStreamFrame(s.streamId, ErrorCode.REFUSED_STREAM))

            case SettingsFrame(settings) =>
              if (settings.nonEmpty) debug(s"Got ${settings.length} settings!")

              if (!isServer && !remoteSettingsReceived) {
                remoteSettingsReceived = true
                // Without the setting in the first SETTINGS frame the server announced no limit (RFC 9113 section 6.5.2)
                if (!settings.exists(_.identifier == SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS)) {
                  setMaxConcurrentStreams(Int.MaxValue)
                  tryPullSubStreams()
                }
              }
              val settingsAppliedOk = applyRemoteSettings(settings)
              if (settingsAppliedOk) {
                multiplexer.pushControlFrame(SettingsAckFrame(settings))
              }

            case SettingsAckFrame(_) =>
            // Currently, we only expect an ack for the initial settings frame, sent
            // above in preStart. Since only some settings are supported, and those
            // settings are non-modifiable and known at construction time, these settings
            // are enforced from the start of the connection so there's no need to invoke
            // `enforceSettings(initialLocalSettings)`

            case PingFrame(true, data) =>
              if (data != ConfigurablePing.Ping.data) {
                // We only ever push static data, responding with anything else is wrong
                pushGOAWAY(ErrorCode.PROTOCOL_ERROR, "Ping ack contained unexpected data")
              } else {
                pingState.onPingAck()
              }
            case PingFrame(false, data) =>
              multiplexer.pushControlFrame(PingFrame(ack = true, data))

            case GoAwayFrame(lastStreamId, errorCode, _) if !isServer =>
              // Server-initiated graceful shutdown: stop creating new streams and close
              // this connection once all in-progress streams (id <= lastStreamId) complete.
              debug(s"Received GOAWAY from server with lastStreamId=$lastStreamId. Will close connection after in-progress streams complete.")
              managed.foreach(_.report(PersistentConnection.GoAwayReceived(receivedRequests)))
              terminating = true
              lastIdBeforeTermination = lastStreamId
              goAwayGracePeriodElapsed = true
              clientReceivedGoAway = true
              refuseStreamsAbove(lastStreamId, errorCode)(refuseRequest)
              completeIfDone()

            case e =>
              debug(s"Got unhandled event $e")
            // ignore unknown frames
          }
          pullFrameIn()
        }

        override def onUpstreamFinish(): Unit =
          if (isServer) super.onUpstreamFinish()
          else handleServerClosed()

        override def onUpstreamFailure(ex: Throwable): Unit = {
          ex match {
            // every IllegalHttp2StreamIdException will be a GOAWAY with PROTOCOL_ERROR
            case e: Http2Compliance.IllegalHttp2StreamIdException =>
              pushGOAWAY(ErrorCode.PROTOCOL_ERROR, e.getMessage)

            case e: Http2Compliance.Http2ProtocolException =>
              pushGOAWAY(e.errorCode, e.getMessage)

            // handle every unhandled exception
            case NonFatal(e) =>
              super.onUpstreamFailure(e)

            case other =>
              throw other // compiler completeness check pleaser
          }
        }
      })

      // -----------------------------------------------------------------
      // FIXME: What if user handler doesn't pull in new substreams? Should we reject them
      //        after a while or buffer only a limited amount?
      val bufferedSubStreamOutput = new BufferedOutlet[Http2SubStream](fromOutlet(substreamOut))
      override def dispatchSubstream(initialHeaders: ParsedHeadersFrame, data: Either[ByteString, Source[Any, Any]], correlationAttributes: Map[AttributeKey[_], _]): Unit =
        bufferedSubStreamOutput.push(Http2SubStream(initialHeaders, OptionVal.None, data, correlationAttributes, OptionVal.None))

      // -----------------------------------------------------------------
      override def onAllStreamsClosed(): Unit = completeIfDone()
      override def onAllDataFlushed(): Unit = completeIfDone()

      // Requests the server refused with a GOAWAY, failed once the streams up to and including the last stream id are done.
      // Once substreamOut is completed and delivered, the failure cannot be reported any more and the requests are dropped.
      private var refusedRequests = Vector.empty[(Int, Map[AttributeKey[_], _])]

      /** A managed connection gets each refusal at once. */
      private def refuseRequest(streamId: Int, correlationAttributes: Map[AttributeKey[_], _]): Unit =
        managed match {
          case Some(connection) => connection.report(PersistentConnection.Refused(streamId, correlationAttributes))
          case None             => refusedRequests :+= (streamId -> correlationAttributes)
        }

      private def refusedStreamFailure: Throwable = {
        val (streamId, attrs) = refusedRequests.head
        new Http2StreamHandling.RequestStreamResetException(streamId, ErrorCode.REFUSED_STREAM, attrs, refusedRequests)
      }

      // Set when the server closed the connection. The stage then only delivers what was completely received before.
      private var serverClosed = false
      private var unreadDataAtLastCheck = 0

      private def handleServerClosed(): Unit = {
        debug("The server closed the connection")
        serverClosed = true
        setKeepGoing(true) // all ports can be closed while response entities are still being read
        complete(frameOut)
        // The server sends nothing more, so only UnreadEntitiesCheck limits how long the entities are kept.
        cancelTimer(ConfigurablePing.Tick)
        cancelTimer(CompletionTimeout)
        // The end is reported without waiting for the entities, so that the other requests are answered at once.
        if (!isClosed(substreamOut)) endBothSidesAfterBuffered {
          if (refusedRequests.nonEmpty) fail(substreamOut, refusedStreamFailure) else complete(substreamOut)
        }
        streamsAbortedWith = Http2StreamHandling.ResponseIncompleteAfterServerClosedException
        endStreamsAfterServerClosed()
        completeIfDone()
        unreadDataAtLastCheck = unreadData
        idleTimeout match {
          case timeout: FiniteDuration if activeStreamCount() > 0 => scheduleWithFixedDelay(UnreadEntitiesCheck, timeout, timeout)
          case _ =>
        }
      }

      /** The request side stays open until then, so that the connection owner does not fail buffered responses. */
      private def endBothSidesAfterBuffered(endResponses: => Unit): Unit =
        bufferedSubStreamOutput.endAfterBuffered {
          endResponses
          cancelWithoutCompleting(substreamIn)
        }

      private def completeIfDone(): Unit =
        if (serverClosed) {
          if (activeStreamCount() == 0) {
            cancelTimer(UnreadEntitiesCheck)
            setKeepGoing(false)
          }
        } else if (connectionAborted ne null) {
          if (!isClosed(frameOut) && multiplexer.hasFlushedAllData) complete(frameOut)
        } else if (refusedRequests.nonEmpty && activeStreamCount() == 0 && !isClosed(substreamOut))
          abortConnection(refusedStreamFailure, Http2StreamHandling.ConnectionWasAbortedException, deliverBufferedResponses = true)
        else completeIfStreamsDone()

      private def completeIfStreamsDone(): Unit = {
        val noMoreOutgoingStreams = (terminating || recycled || isClosed(substreamIn)) && activeStreamCount() == 0
        // When the client received GOAWAY from the server, skip the data-flush requirement:
        // the server is closing the connection so flushing our pending outgoing data is pointless.
        def allOutgoingDataFlushed = isClosed(frameOut) || multiplexer.hasFlushedAllData || clientReceivedGoAway
        // When terminating via GOAWAY, delay closure until the grace period has elapsed so the
        // client has time to receive the GOAWAY frame before we tear down the TCP connection.
        val gracePeriodDone = !terminating || goAwayGracePeriodElapsed
        if (noMoreOutgoingStreams && allOutgoingDataFlushed && gracePeriodDone) {
          log.debug("Closing connection after all streams are done and all data has been flushed.")
          if (isServer)
            completeStage()
          else {
            // a close by the server within the stream-cancellation-delay also ends the request side
            cancelWithoutCompleting(frameIn, () => endBothSidesAfterBuffered(complete(substreamOut)))
            complete(frameOut)

            // Using complete here (instead of a simpler `completeStage`) will make sure the buffer can be
            // drained by the user before completely shutting down the stage finally.
            // This is only relevant on the client side where `activeStreamCount` can already be 0 because
            // from the HTTP/2 implementation side all streams have been handled, i.e. all responses have been
            // dispatched. However, some of the dispatched responses might still be stuck in the buffer for the user
            // to be fetched. To avoid losing them, we schedule completion here and rely on the final completion of the buffer
            // to terminate the whole stage.
            //
            // We do NOT cancel(substreamIn) here. Completing substreamOut signals PersistentConnection
            // via responseIn.onUpstreamFinish → onDisconnected(), which in turn calls requestOut.fail()
            // to close substreamIn from the upstream side. Calling cancel(substreamIn) directly would
            // instead trigger requestOut.onDownstreamFinish → onDisconnected() while ongoingRequests may
            // still be populated (if the response element hasn't been processed downstream yet), causing
            // spurious error responses and a premature cancel of substreamOut.
            if (!bufferedSubStreamOutput.completed)
              bufferedSubStreamOutput.complete()
          }
        }
      }

      // -----------------------------------------------------------------
      setHandler(substreamIn, new InHandler {
        def onPush(): Unit = {
          val sub = grab(substreamIn)
          receivedRequests += 1
          if (clientReceivedGoAway && managed.isDefined) {
            // the request must not open a stream above the last stream id (RFC 9113 section 6.8)
            // the stage knows from the reported count that it can send this one again, so its entity stays untouched
            completeIfDone()
          } else if (clientReceivedGoAway || serverClosed) {
            // the request must not open a stream above the last stream id (RFC 9113 section 6.8) or on a closed connection
            discardOutgoing(sub)
            refusedRequests :+= (sub.streamId -> sub.correlationAttributes)
            completeIfDone()
          } else handleOutgoingCreated(sub)
          // Once the incoming stream is handled, we decide if we need to pull more.
          tryPullSubStreams()
        }

        override def onUpstreamFinish(): Unit =
          if (serverClosed) completeIfDone()
          else if (isServer) // on the server side conservatively shut everything down if user handler completes prematurely
            super.onUpstreamFinish()
          else { // on the client side allow ongoing responses to be delivered for a while even if requests are done
            completeIfDone()
            scheduleOnce(CompletionTimeout, completionTimeout)
          }

        override def onUpstreamFailure(ex: Throwable): Unit =
          if (serverClosed) completeIfDone() // the connection owner is done, response entities may still be read
          else if (!isServer && (terminating || recycled)) {
            ex match {
              case _: PersistentConnection.ConnectionBrokenException if activeStreamCount() == 0 =>
                // PersistentConnection.onDisconnected() signals graceful teardown via this exception.
                // All streams are done and the stage is already completing — finish cleanly.
                debug(s"Received expected upstream failure during graceful shutdown: ${ex.getMessage}")
                completeStage()
              case _: PersistentConnection.ConnectionBrokenException =>
                // fail the response entities that are still open, completing would truncate them
                debug(s"Connection closed with open streams during graceful shutdown: ${ex.getMessage}")
                super.onUpstreamFailure(ex)
              case _ =>
                // Unexpected failure type during termination — propagate rather than hiding it.
                warning(s"Unexpected upstream failure type during graceful shutdown, propagating: $ex")
                super.onUpstreamFailure(ex)
            }
          } else
            super.onUpstreamFailure(ex)
      })

      /**
       * Tune this peer to the remote Settings.
       *
       * @param settings settings sent from the other peer (or injected via the
       *                 "HTTP2-Settings" in "h2c").
       * @return true if settings were applied successfully, false if some ERROR
       *         was raised. When raising an ERROR, this method already pushes the
       *         error back to the peer.
       */
      private def applyRemoteSettings(settings: immutable.Seq[Setting]): Boolean = {
        var settingsAppliedOk = true

        settings.foreach { setting =>
          val validationError =
            try { Http2Compliance.validateRemoteSetting(setting, receiverIsClient = !isServer); None }
            catch { case e: Http2Compliance.Http2ProtocolException => Some(e) }
          validationError match {
            case Some(e) =>
              pushGOAWAY(e.errorCode, e.getMessage)
              settingsAppliedOk = false
            case None => applyValidRemoteSetting(setting)
          }
        }
        settingsAppliedOk
      }

      private def applyValidRemoteSetting(setting: Setting): Unit =
        setting match {
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, value) =>
            debug(s"Setting initial window to $value")
            multiplexer.updateDefaultWindow(value)
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, value) =>
            multiplexer.updateMaxFrameSize(value)
          case Setting(Http2Protocol.SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, value) =>
            // values from 2^31 to 2^32-1 are negative as Int and mean practically unlimited
            setMaxConcurrentStreams(if (value < 0) Int.MaxValue else value)
            // once maxConcurrentStreams is updated, see if we can pull again
            tryPullSubStreams()
          case Setting(id, value) =>
            debug(s"Ignoring setting $id -> $value (in Demux)")
        }

      override protected def onTimer(timerKey: Any): Unit = timerKey match {
        case GoAwayGracePeriod =>
          // Second GOAWAY per RFC 7540 §6.8: now that the grace period has elapsed, confirm the
          // actual last stream ID that was processed. The client must retry any streams above this
          // value. Only send if the connection is still open — it may have already been closed by
          // CompletionTimeout or a peer-initiated close during the grace period.
          if (!isClosed(frameOut)) {
            lastIdBeforeTermination = lastStreamId()
            pushGOAWAY(ErrorCode.NO_ERROR, "Voluntary connection close.")
          }
          goAwayGracePeriodElapsed = true
          completeIfDone()

        case ConfigurablePing.Tick =>
          // don't do anything unless there are active streams
          if (activeStreamCount() > 0) {
            pingState.onTick()
            if (pingState.pingAckOverdue()) {
              pushGOAWAY(ErrorCode.PROTOCOL_ERROR, "Ping ack timeout")
            } else if (pingState.shouldEmitPing()) {
              pingState.sendingPing()
              multiplexer.pushControlFrame(ConfigurablePing.Ping)
            }
          } else {
            pingState.clear()
          }
        case UnreadEntitiesCheck =>
          if (unreadData == unreadDataAtLastCheck) {
            streamsAbortedWith = Http2StreamHandling.UnreadEntityAfterServerClosedException
            debug(streamsAbortedWith.getMessage)
            shutdownStreamHandling()
          } else unreadDataAtLastCheck = unreadData
        case CompletionTimeout if bufferedSubStreamOutput.completed => // all streams are done, responses wait for the caller
        case CompletionTimeout =>
          info("Timeout: Peer didn't finish in-flight requests. Closing pending HTTP/2 streams. Increase this timeout via the 'completion-timeout' setting.")

          shutdownStreamHandling()
          completeStage()
        case other => throw new IllegalArgumentException(s"Unexpected time key $other") // compiler completeness check pleaser
      }

      override def postStop(): Unit = {
        shutdownStreamHandling()
        terminationPromise.success(Http.HttpConnectionTerminated)
      }
    }
    (Logic, Logic)
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[akka] object Http2Demux {
  case object CompletionTimeout
  case object GoAwayGracePeriod
  case object UnreadEntitiesCheck
}
