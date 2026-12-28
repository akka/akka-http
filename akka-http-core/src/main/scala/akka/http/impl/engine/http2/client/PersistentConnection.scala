/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2.client

import akka.NotUsed
import akka.annotation.InternalApi
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode
import akka.http.scaladsl.Http.OutgoingConnection
import akka.http.scaladsl.model.http2.PeerClosedStreamException
import akka.http.scaladsl.model.{ AttributeKey, AttributeKeys, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCodes }
import akka.http.impl.engine.http2.Http2StreamHandling.{ RequestEntityFailedException, RequestStreamResetException }
import akka.http.scaladsl.settings.Http2ClientSettings
import akka.stream.scaladsl.{ Flow, Keep, Sink, Source }
import akka.stream.stage.TimerGraphStageLogic
import akka.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler, StageLogging }
import akka.stream.{ Attributes, FlowShape, Inlet, Outlet, StreamTcpException, SubscriptionWithCancelException }
import akka.util.PrettyDuration

import java.util.concurrent.{ ConcurrentLinkedQueue, ThreadLocalRandom }

import scala.collection.immutable.Queue
import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationLong
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.ExecutionContext
import scala.concurrent.{ Future, Promise }
import scala.util.{ Failure, Success }

/** INTERNAL API */
@InternalApi
private[http2] object PersistentConnection {

  private case class EmbargoEnded(connectsLeft: Option[Int], embargo: FiniteDuration)
  private case class RequestTimedOut(tag: AssociationTag)
  private case object ConnectionMaxAgeReached
  private final val AttemptsAfterCompletion = 5

  /** How often a request that the server refused with a GOAWAY is sent again */
  private final val MaxResends = 3

  private[http2] sealed trait GoAwaySignal
  /**
   * The server sent a GOAWAY, the connection takes no more requests.
   * It only opens streams for the first `receivedRequests` requests, the entities of the others stay untouched.
   */
  private[http2] final case class GoAwayReceived(receivedRequests: Int) extends GoAwaySignal
  /** The server did not process the stream of the request with these correlation attributes */
  private[http2] final case class Refused(streamId: Int, correlationAttributes: Map[AttributeKey[_], _]) extends GoAwaySignal

  /**
   * Marks the connection flow of a managed connection, its demux then reports [[GoAwaySignal]]s here.
   * They bypass the response stream, so that they need no demand and are not seen as responses.
   */
  private[http2] final class Managed(wakeUp: Managed => Unit) extends Attributes.Attribute {
    private val signals = new ConcurrentLinkedQueue[GoAwaySignal]

    /** Completed when the connection takes no more requests, its demux then closes it once its streams have ended */
    val recycle = Promise[Unit]()
    def report(signal: GoAwaySignal): Unit = {
      signals.add(signal)
      wakeUp(this)
    }
    def nextSignal(): Option[GoAwaySignal] = Option(signals.poll())
  }

  /** Thrown by [[PersistentConnection]] when it tears down a connection: on a graceful shutdown, or when it abandons a connection attempt. */
  private[http2] final class ConnectionBrokenException extends RuntimeException("connection broken")

  /**
   * Wraps a connection flow with transparent reconnection support.
   *
   * Backpressure logic:
   *
   *  * when unconnected wait for pull on response side to pull request side
   *  * when first request comes in, establish connection and send initial request to connection
   *  * connection then drives backpressure logic, i.e.
   *    * it may pull regardless of outer demand
   *    * if it pulls and runs multiple requests concurrently, it must also buffer them internally
   *    * this stage will only ever buffer requests directly in the incoming request slot, and requests to send again
   *    * we pull the connections only if there is outer demand, responses are only buffered when several are ready
   *
   * When the server sends a GOAWAY:
   *  * new requests go to a new connection, the old one delivers its remaining responses until the server is done with it
   *  * refused requests are sent again on the new connection, if their entity can be sent again
   *  * if no new connection can be made, the stream fails once the old ones have delivered their responses
   *
   * When a connection reaches its max age or max requests:
   *  * it takes no more requests, new requests wait until all its requests have their response headers
   *  * the waiting requests then go to a new connection
   *  * the old connection is closed when its response entities have ended
   *
   * Error reporting logic when connection breaks while requests are running:
   *  * generate error responses with 502 status code
   *  * custom attribute contains internal error information
   */
  def managedConnection(connectionFlow: Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]], settings: Http2ClientSettings): Flow[HttpRequest, HttpResponse, NotUsed] =
    Flow.fromGraph(new Stage(
      connectionFlow,
      settings.maxPersistentAttempts match {
        case 0 => None
        case n => Some(n)
      },
      settings.baseConnectionBackoff,
      settings.maxConnectionBackoff,
      settings.persistentConnectionRequestTimeout,
      settings.persistentConnectionMaxAge,
      settings.persistentConnectionMaxRequests))

  private class AssociationTag extends RequestResponseAssociation
  private val associationTagKey = AttributeKey[AssociationTag]("PersistentConnection.associationTagKey")
  private val errorResponse =
    HttpResponse(
      StatusCodes.BadGateway,
      entity = "The server closed the connection before delivering a response.")
  private val refusedResponse =
    errorResponse.withEntity("The server refused the request and did not process it.")
  private val requestEntityFailedResponse =
    errorResponse.withEntity("The request entity failed before the server delivered a response.")
  // for the other requests on a connection that the client closed because the entity of one request failed
  private val connectionClosedResponse =
    errorResponse.withEntity("The connection was closed before the server delivered a response.")
  private val timeoutResponse =
    HttpResponse(
      StatusCodes.GatewayTimeout,
      entity = "No response from the server within the configured persistent-connection-request-timeout.")

  /** A dispatched request, kept until it is answered so that it can be sent again */
  private final class Pending(val request: HttpRequest) {
    val tag = new AssociationTag
    // Some cross-compilation woes here:
    // Explicit type ascription is needed to make both 2.12 and 2.13 compile.
    val attributes: Map[AttributeKey[_], RequestResponseAssociation] = request.attributes.collect({
      case (key, value: RequestResponseAssociation) => key -> value
    }: PartialFunction[(AttributeKey[_], Any), (AttributeKey[_], RequestResponseAssociation)])
    var refusals = 0
    var number = 0 // position among the requests sent on its latest connection
  }

  private class Stage(
    connectionFlow:   Flow[HttpRequest, HttpResponse, Future[OutgoingConnection]],
    maxAttempts:      Option[Int],
    baseEmbargo:      FiniteDuration,
    _maxBackoff:      FiniteDuration,
    requestTimeout:   FiniteDuration,
    maxConnectionAge: FiniteDuration,
    maxRequests:      Int) extends GraphStage[FlowShape[HttpRequest, HttpResponse]] {
    val requestIn = Inlet[HttpRequest]("PersistentConnection.requestIn")
    val responseOut = Outlet[HttpResponse]("PersistentConnection.responseOut")
    val maxBaseEmbargo = _maxBackoff / 2 // because we'll add a random component of the same size to the base

    val shape: FlowShape[HttpRequest, HttpResponse] = FlowShape(requestIn, responseOut)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new TimerGraphStageLogic(shape) with StageLogging {
      private var currentState: State = _
      // connections attempted since the last fresh start, for the give-up message
      private var attempts = 0
      // connections that take no more requests and still deliver responses
      private var retired: Set[Connected] = Set.empty
      private var toResend: Queue[Pending] = Queue.empty
      private var bufferedResponses: Queue[HttpResponse] = Queue.empty
      // set when no more connections are attempted, the stage stops once the remaining responses are delivered
      private var gaveUp: Option[Throwable] = None
      // the request stream was still open when it was cancelled, so the stage fails
      private var cancelledRequests = false
      private val onSignal = getAsyncCallback[Managed] { managed =>
        (retired ++ currentConnection).find(_.managed eq managed).foreach(_.handleSignals())
      }

      become(Unconnected)

      def become(state: State): Unit = {
        currentState = state
        setHandlers(requestIn, responseOut, state)
      }

      def deliver(response: HttpResponse): Unit =
        if (isAvailable(responseOut)) push(responseOut, response)
        else bufferedResponses = bufferedResponses.enqueue(response)

      def stopIfDone(): Unit =
        if (bufferedResponses.isEmpty) {
          if (gaveUp.isDefined) {
            // a completed request stream is a normal close, the waiting requests learn about the failure from their 503
            if (retired.isEmpty) {
              if (isClosed(requestIn) && !cancelledRequests) completeStage()
              else failStage(gaveUp.get)
            }
          } else if (isClosed(requestIn) && !hasWaiting && retired.isEmpty && ((currentState eq Unconnected) || (currentState eq BackingOff)))
            completeStage()
        }

      def hasWaiting: Boolean = toResend.nonEmpty || isAvailable(requestIn)

      /** Sends waiting requests, on a new connection if there is none */
      def sendWaiting(): Unit =
        if (gaveUp.isEmpty) currentState match {
          case c: Connected => c.dispatchNext()
          case Unconnected =>
            if (hasWaiting) connectFresh()
            else if (isAvailable(responseOut)) Unconnected.onDemand()
          case _ => // sent once connected
        }

      /** Queues a request that the server did not process to be sent again, or fails it if that is not possible */
      def resend(pending: Pending, streamId: Int, wasSent: Boolean): Unit = {
        pending.refusals += 1
        if (gaveUp.isEmpty && pending.refusals <= MaxResends && (!wasSent || pending.request.entity.isStrict))
          toResend = toResend.enqueue(pending)
        else {
          if (requestTimeout > Duration.Zero) cancelTimer(RequestTimedOut(pending.tag))
          if (!wasSent) cancelEntity(pending.request)
          val cause = new PeerClosedStreamException(streamId, ErrorCode.REFUSED_STREAM.toString, ErrorCode.REFUSED_STREAM.id, resetByClient = false)
          deliver(refusedResponse.withAttributes(pending.attributes).addAttribute(AttributeKeys.peerClosedStream, cause))
        }
      }

      def cancelEntity(request: HttpRequest): Unit =
        if (!request.entity.isStrict) request.entity.dataBytes.runWith(Sink.cancelled)(materializer)

      override def postStop(): Unit = toResend.foreach(pending => cancelEntity(pending.request))

      // requestIn might already be pulled, hold a request that is not yet sent, or be closed
      def pullRequestIfPossible(): Unit =
        if (!isAvailable(requestIn) && !hasBeenPulled(requestIn) && !isClosed(requestIn)) pull(requestIn)

      trait State extends InHandler with OutHandler {
        def onDemand(): Unit

        final override def onPull(): Unit =
          if (bufferedResponses.nonEmpty) {
            val (response, rest) = bufferedResponses.dequeue
            bufferedResponses = rest
            push(responseOut, response)
            stopIfDone()
          } else {
            retired.foreach(_.pullResponse())
            onDemand()
          }

        override def onUpstreamFinish(): Unit = {
          retired.foreach(_.completeRequests())
          stopIfDone()
        }
        override def onUpstreamFailure(ex: Throwable): Unit = {
          retired.foreach(_.fail(ex))
          failStage(ex)
        }
        override def onDownstreamFinish(cause: Throwable): Unit = {
          retired.foreach(_.close())
          super.onDownstreamFinish(cause)
        }
      }
      object Unconnected extends State {
        override def onPush(): Unit = if (gaveUp.isEmpty) connectFresh()
        override def onDemand(): Unit = pullRequestIfPossible()
      }

      def connectFresh(): Unit = {
        attempts = 0
        connect(maxAttempts, Duration.Zero)
      }

      /** No connection yet, waiting requests are sent once there is one */
      abstract class Pausing extends State {
        override def onPush(): Unit = () // the request is kept in the slot
        override def onDemand(): Unit = pullRequestIfPossible()
        override def onUpstreamFinish(): Unit =
          if (!hasWaiting && retired.isEmpty && bufferedResponses.isEmpty) completeStage()
          else super.onUpstreamFinish()
      }
      object BackingOff extends Pausing

      def connect(connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit = {
        log.debug("Establishing HTTP/2 persistent connection")
        attempts += 1
        val requestOut = new SubSourceOutlet[HttpRequest]("PersistentConnection.requestOut")
        val responseIn = new SubSinkInlet[HttpResponse]("PersistentConnection.responseIn")
        val connection = Promise[OutgoingConnection]()

        val managed = new Managed(onSignal.invoke)
        become(new Connecting(connection.future, requestOut, responseIn, managed, connectsLeft.map(_ - 1), lastEmbargo))

        connection.completeWith(Source.fromGraph(requestOut.source)
          .viaMat(connectionFlow.addAttributes(Attributes(managed)))(Keep.right)
          .toMat(responseIn.sink)(Keep.left)
          .run()(subFusingMaterializer))
      }

      def connectionAttemptFailed(cause: Throwable, connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit = {
        // without a limit we would retry forever and never complete once the request stream has completed
        val startLimit = connectsLeft.isEmpty && isClosed(requestIn)
        val attemptsLeft = if (startLimit) Some(AttemptsAfterCompletion - 1) else connectsLeft
        val previousEmbargo = if (startLimit) Duration.Zero else lastEmbargo

        if (isClosed(requestIn) && !hasWaiting) {
          // the waiting requests timed out, there is nothing left to connect for
          become(Unconnected)
          stopIfDone()
        } else if (attemptsLeft.contains(0)) {
          log.warning(cause, "HTTP/2 persistent connection failed after {} attempts, giving up", attempts)
          become(Unconnected)
          // answer the waiting requests before failing the stream
          val message = s"Connection failed after $attempts attempts"
          val unavailable = HttpResponse(StatusCodes.ServiceUnavailable, entity = message)
          val error = new RuntimeException(message, cause)
          gaveUp = Some(error)
          toResend.foreach { pending =>
            if (requestTimeout > Duration.Zero) cancelTimer(RequestTimedOut(pending.tag))
            cancelEntity(pending.request)
            deliver(unavailable.withAttributes(pending.attributes))
          }
          toResend = Queue.empty
          if (isAvailable(requestIn)) deliver(unavailable.withAttributes(grab(requestIn).attributes))
          // no request is taken while old connections still deliver responses
          if (!isClosed(requestIn) && (retired.nonEmpty || hasBeenPulled(requestIn))) {
            cancelledRequests = true
            cancel(requestIn, error)
          }
          stopIfDone()
        } else {
          become(BackingOff)
          if (baseEmbargo == Duration.Zero) {
            log.info(s"Connection attempt failed: ${cause.getMessage}. Trying to connect again${attemptsLeft.map(n => s" ($n attempts left)").getOrElse("")}.")
            connect(attemptsLeft, Duration.Zero)
          } else {
            val embargo = previousEmbargo match {
              case Duration.Zero => baseEmbargo
              case otherValue    => (otherValue * 2).min(maxBaseEmbargo)
            }
            val minMillis = embargo.toMillis
            val maxMillis = minMillis * 2
            val backoff = ThreadLocalRandom.current().nextLong(minMillis, maxMillis).millis
            log.info(s"Connection attempt failed: ${cause.getMessage}. Trying to connect again after backoff ${PrettyDuration.format(backoff)}${attemptsLeft.map(n => s" ($n attempts left)").getOrElse("")}.")
            scheduleOnce(EmbargoEnded(attemptsLeft, embargo), backoff)
          }
        }
      }

      class Connecting(
        connected:    Future[OutgoingConnection],
        requestOut:   SubSourceOutlet[HttpRequest],
        responseIn:   SubSinkInlet[HttpResponse],
        managed:      Managed,
        connectsLeft: Option[Int],
        lastEmbargo:  FiniteDuration
      ) extends Pausing {
        connected.onComplete({
          case Success(_) =>
            onConnected.invoke(())
          case Failure(cause) =>
            onFailed.invoke(cause)
        })(ExecutionContext.parasitic)

        private var closeFailure: Option[Throwable] = None
        requestOut.setHandler(new OutHandler {
          override def onPull(): Unit = () // the outlet stays available until Connected pushes a request
          override def onDownstreamFinish(cause: Throwable): Unit = cause match {
            case _: SubscriptionWithCancelException.NonFailureCancellation => ()
            case _ => closeFailure = closeFailure.orElse(Some(cause))
          }
        })
        responseIn.setHandler(new InHandler {
          override def onPush(): Unit = throw new IllegalStateException("no response push expected while connecting")
          override def onUpstreamFinish(): Unit = ()
          // the response side usually carries the real failure, so it replaces one from the request side
          override def onUpstreamFailure(ex: Throwable): Unit = closeFailure = Some(ex)
        })

        val onConnected = getAsyncCallback[Unit] { _ =>
          // the stream may already be closed when the success of the connection future arrives
          if (responseIn.isClosed || requestOut.isClosed)
            abandonConnection(closeFailure.getOrElse(new StreamTcpException("connection closed before it was established")))
          else connectionEstablished()
        }
        val onFailed = getAsyncCallback[Throwable](abandonConnection)

        def connectionEstablished(): Unit = {
          log.debug("HTTP/2 persistent connection established")
          if (maxConnectionAge > Duration.Zero) scheduleOnce(ConnectionMaxAgeReached, maxConnectionAge)
          val newState = new Connected(requestOut, responseIn, managed, connectsLeft, lastEmbargo)
          become(newState)
          newState.dispatchNext()
          newState.handleSignals() // a GOAWAY may have arrived while connecting
        }

        def abandonConnection(cause: Throwable): Unit = {
          // If the materialized value is failed, then the stream should be broken by design.
          // Nevertheless also kick our ends of the stream.
          responseIn.cancel()
          requestOut.fail(new ConnectionBrokenException)

          connectionAttemptFailed(cause, connectsLeft, lastEmbargo)
        }
      }

      override def onTimer(timerKey: Any): Unit = {
        timerKey match {
          case EmbargoEnded(connectsLeft, nextEmbargo) =>
            log.debug("Reconnecting after backoff")
            connect(connectsLeft, nextEmbargo)
          case RequestTimedOut(tag) =>
            toResend.find(_.tag eq tag) match {
              case Some(pending) =>
                toResend = toResend.filterNot(_ eq pending)
                cancelEntity(pending.request)
                deliver(timeoutResponse.withAttributes(pending.attributes))
                sendWaiting()
                stopIfDone()
              case None =>
                (retired ++ currentConnection).foreach(_.handleRequestTimedOut(tag))
            }
          case ConnectionMaxAgeReached =>
            currentConnection.foreach(_.handleMaxAgeReached())
          case other => throw new IllegalArgumentException(s"Unexpected timer key $other") // compiler completeness check pleaser

        }
      }

      private def currentConnection: Option[Connected] = currentState match {
        case c: Connected => Some(c)
        case _            => None
      }

      class Connected(
        requestOut:   SubSourceOutlet[HttpRequest],
        responseIn:   SubSinkInlet[HttpResponse],
        val managed:  Managed,
        connectsLeft: Option[Int],
        lastEmbargo:  FiniteDuration
      ) extends State {
        private var ongoingRequests: Map[AssociationTag, Pending] = Map.empty
        private var requestsServed: Int = 0
        private var recycling: Boolean = false
        if (isAvailable(responseOut)) responseIn.pull()

        requestOut.setHandler(new OutHandler {
          override def onPull(): Unit = if (isCurrent) dispatchNext()

          override def onDownstreamFinish(cause: Throwable): Unit = cause match {
            case _: SubscriptionWithCancelException.NonFailureCancellation => onDisconnected(None)
            case _ => onDisconnected(None, requestSideFailure = Some(cause))
          }
        })
        responseIn.setHandler(new InHandler {
          override def onPush(): Unit = {
            handleSignals()
            val response = responseIn.grab()
            response.attribute(associationTagKey) match {
              case Some(tag) if ongoingRequests.contains(tag) =>
                ongoingRequests -= tag
                if (requestTimeout > Duration.Zero) cancelTimer(RequestTimedOut(tag))
                deliver(response.removeAttribute(associationTagKey))
                if (!isCurrent) sendWaiting()
                else if (recycling && ongoingRequests.isEmpty) recycleNow()
              case _ =>
                // Drop the response and cancel its entity, which resets the stream and frees its slot.
                log.warning("Dropping HTTP/2 response that cannot be correlated to a pending request")
                response.entity.dataBytes.runWith(Sink.cancelled)(subFusingMaterializer)
                responseIn.pull()
            }
          }

          override def onUpstreamFinish(): Unit = {
            log.debug("HTTP/2 persistent connection closed by peer")
            onDisconnected(None)
          }
          override def onUpstreamFailure(ex: Throwable): Unit = {
            log.debug("HTTP/2 persistent connection upstream failed, will reconnect: {}", ex.toString)
            onDisconnected(Some(ex))
          }
        })
        private def isCurrent: Boolean = currentState eq this

        def pullResponse(): Unit = if (!responseIn.isClosed && !responseIn.hasBeenPulled) responseIn.pull()

        def completeRequests(): Unit = if (!requestOut.isClosed) requestOut.complete()

        def close(): Unit = {
          completeRequests()
          responseIn.cancel()
        }

        def fail(ex: Throwable): Unit = {
          requestOut.fail(ex)
          responseIn.cancel()
        }

        def awaitsResponses: Boolean = ongoingRequests.nonEmpty

        def handleSignals(): Unit = {
          var signal = managed.nextSignal()
          if (signal.isDefined) {
            var received: Option[Int] = None
            while (signal.isDefined) {
              signal.get match {
                case GoAwayReceived(count) =>
                  handleGoAway()
                  // a later GOAWAY also counts requests that did not get a stream after the first one
                  received = received.orElse(Some(count))
                case Refused(streamId, correlationAttributes) =>
                  correlationAttributes.get(associationTagKey).collect { case tag: AssociationTag => tag }.flatMap(ongoingRequests.get).foreach { pending =>
                    ongoingRequests -= pending.tag
                    resend(pending, streamId, wasSent = true)
                  }
              }
              signal = managed.nextSignal()
            }
            received.foreach(resendUnreceived) // after the refused ones, which were sent first
            sendWaiting()
            stopIfDone()
          }
        }

        /** Stops sending requests on this connection. Its request side stays open, completing it limits the time for the responses. */
        private def retire(): Unit = {
          if (maxConnectionAge > Duration.Zero) cancelTimer(ConnectionMaxAgeReached)
          retired += this
          become(Unconnected)
          if (isClosed(requestIn)) completeRequests()
        }

        private def handleGoAway(): Unit =
          if (isCurrent) {
            log.debug("HTTP/2 persistent connection got a GOAWAY, using a new connection for further requests")
            retire()
          }

        private def resendUnreceived(received: Int): Unit = {
          // the others may have been processed, they are answered on this connection
          val unreceived = ongoingRequests.values.filter(_.number > received).toVector.sortBy(_.number)
          ongoingRequests --= unreceived.map(_.tag)
          // the client numbers its streams 1, 3, 5, ... in the order of the requests
          unreceived.foreach(pending => resend(pending, streamId = 2 * pending.number - 1, wasSent = false))
        }

        def onDisconnected(cause: Option[Throwable], requestSideFailure: Option[Throwable] = None): Unit = {
          handleSignals() // a request that the server did not process gets no error response
          // Cancel pending recycle / per-request-timeout timers so they don't fire on a later state.
          if (isCurrent && maxConnectionAge > Duration.Zero) cancelTimer(ConnectionMaxAgeReached)
          if (requestTimeout > Duration.Zero) ongoingRequests.keysIterator.foreach(tag => cancelTimer(RequestTimedOut(tag)))
          // Only the requests that were reset or refused get the cause, the other requests may have been processed.
          val resetCauses: Map[Any, PeerClosedStreamException] = cause match {
            case Some(e: RequestStreamResetException) =>
              val refused = if (e.refusedRequests.isEmpty) Seq(e.streamId -> e.correlationAttributes) else e.refusedRequests
              refused.flatMap {
                case (streamId, attrs) =>
                  attrs.get(associationTagKey).map(_ -> new PeerClosedStreamException(streamId, e.errorCode, e.numericErrorCode, e.resetByClient))
              }.toMap
            case _ => Map.empty
          }
          ongoingRequests.foreach {
            case (tag, pending) =>
              val response = (cause match {
                case Some(e: RequestEntityFailedException) =>
                  if (e.correlationAttributes.get(associationTagKey).contains(tag)) requestEntityFailedResponse
                  else connectionClosedResponse
                case _ => errorResponse
              }).withAttributes(pending.attributes)
              deliver(resetCauses.get(tag) match {
                case Some(e) => response.addAttribute(AttributeKeys.peerClosedStream, e)
                case None    => response
              })
          }
          ongoingRequests = Map.empty
          responseIn.cancel()
          requestOut.fail(new ConnectionBrokenException)

          if (isCurrent) {
            become(Unconnected)
            if (hasWaiting) {
              // a request is waiting to be sent, on a new connection
              if (!recycling) {
                val lost = cause.orElse(requestSideFailure).getOrElse(new StreamTcpException("connection closed before taking a request"))
                connectionAttemptFailed(lost, connectsLeft, lastEmbargo)
              } else connectFresh()
            } else if (isAvailable(responseOut)) pullRequestIfPossible()
          } else {
            retired -= this
            sendWaiting()
          }
          stopIfDone()
        }

        /** Sends the next waiting request if the connection asked for one */
        def dispatchNext(): Unit = {
          // While recycling we stop pulling new requests so the current connection can drain
          // its in-flight requests before it is retired. The next request will arrive on a fresh connection.
          if (requestOut.isAvailable && !recycling) {
            if (toResend.nonEmpty) {
              val (pending, rest) = toResend.dequeue
              toResend = rest
              dispatchRequest(pending)
            } else if (isAvailable(requestIn)) dispatchNewRequest()
            else pullRequestIfPossible()
          }
          completeIfNoMoreRequests()
        }

        // a retired connection may still report a refused request, to be sent on this one
        private def completeIfNoMoreRequests(): Unit =
          if (isClosed(requestIn) && !isAvailable(requestIn) && toResend.isEmpty && !retired.exists(_.awaitsResponses))
            completeRequests()

        private def dispatchNewRequest(): Unit = {
          val pending = new Pending(grab(requestIn))
          if (requestTimeout > Duration.Zero) scheduleOnce(RequestTimedOut(pending.tag), requestTimeout)
          dispatchRequest(pending)
        }

        private def dispatchRequest(pending: Pending): Unit = {
          ongoingRequests = ongoingRequests.updated(pending.tag, pending)
          requestOut.push(pending.request.addAttribute(associationTagKey, pending.tag))
          requestsServed += 1
          pending.number = requestsServed
          if (!recycling && maxRequests > 0 && requestsServed >= maxRequests) {
            log.debug("HTTP/2 persistent connection reached max-requests ({}), will recycle once in-flight requests drain", maxRequests)
            recycling = true
          }
        }

        def handleRequestTimedOut(tag: AssociationTag): Unit =
          ongoingRequests.get(tag) match {
            case Some(pending) =>
              log.warning("HTTP/2 persistent connection request timed out after {}, closing connection", PrettyDuration.format(requestTimeout))
              ongoingRequests -= tag
              deliver(timeoutResponse.withAttributes(pending.attributes))
              onDisconnected(None)
            case None =>
            // already completed via response, ignore
          }

        def handleMaxAgeReached(): Unit =
          if (!recycling) {
            log.debug("HTTP/2 persistent connection reached max-age ({}), will recycle once in-flight requests drain", PrettyDuration.format(maxConnectionAge))
            recycling = true
            if (ongoingRequests.isEmpty) recycleNow()
          }

        def recycleNow(): Unit = {
          log.debug("HTTP/2 persistent connection recycling after {} requests", requestsServed)
          managed.recycle.trySuccess(())
          retire()
          sendWaiting()
        }

        // the new request stays in the slot if a request that is sent again took the demand or filled the connection
        override def onPush(): Unit = dispatchNext()
        override def onDemand(): Unit = pullResponse()

        // onUpstreamFinish expects "reasonable behavior" from downstream stages, i.e. that
        // the downstream stage will eventually close all remaining inputs/outputs. Note
        // that the PersistentConnection is often used in combination with HTTP/2 connections
        // which to timeout if the stage completion stalls.
        override def onUpstreamFinish(): Unit = {
          super.onUpstreamFinish()
          completeIfNoMoreRequests()
        }

        override def onUpstreamFailure(ex: Throwable): Unit = {
          fail(ex)
          super.onUpstreamFailure(ex)
        }
        override def onDownstreamFinish(cause: Throwable): Unit = {
          close()
          super.onDownstreamFinish(cause)
        }
      }
    }
  }
}
