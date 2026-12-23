/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2.client

import akka.NotUsed
import akka.annotation.InternalApi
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

import java.util.concurrent.ThreadLocalRandom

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
   *    * this stage will only ever buffer requests directly in the incoming request slot
   *    * outgoing responses are never buffered but we pull the connection only if there is outer demand,
   *      except for the error responses of a lost connection, which are kept until there is demand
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
  private val requestEntityFailedResponse =
    errorResponse.withEntity("The request entity failed before the server delivered a response.")
  // for the other requests on a connection that the client closed because the entity of one request failed
  private val connectionClosedResponse =
    errorResponse.withEntity("The connection was closed before the server delivered a response.")
  private val timeoutResponse =
    HttpResponse(
      StatusCodes.GatewayTimeout,
      entity = "No response from the server within the configured persistent-connection-request-timeout.")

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

      become(Unconnected)
      // set only once, since replacing the handler of an emitting outlet drops the queued elements
      setHandler(responseOut, new OutHandler {
        override def onPull(): Unit = currentState.onPull()
        override def onDownstreamFinish(cause: Throwable): Unit = currentState.onDownstreamFinish(cause)
      })

      def become(state: State): Unit = {
        currentState = state
        setHandler(requestIn, state)
      }

      // requestIn might already be pulled, hold a request that is not yet sent, or be closed
      def pullRequestIfPossible(): Unit =
        if (!isAvailable(requestIn) && !hasBeenPulled(requestIn) && !isClosed(requestIn)) pull(requestIn)

      trait State extends InHandler with OutHandler {
        // a waiting request is sent before we complete
        override def onUpstreamFinish(): Unit = if (!isAvailable(requestIn)) completeStage()
      }
      object Unconnected extends State {
        override def onPush(): Unit = connectFresh()
        override def onPull(): Unit = pullRequestIfPossible()
      }

      def connectFresh(): Unit = {
        attempts = 0
        connect(maxAttempts, Duration.Zero)
      }

      def connect(connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit = {
        log.debug("Establishing HTTP/2 persistent connection")
        attempts += 1
        val requestOut = new SubSourceOutlet[HttpRequest]("PersistentConnection.requestOut")
        val responseIn = new SubSinkInlet[HttpResponse]("PersistentConnection.responseIn")
        val connection = Promise[OutgoingConnection]()

        become(new Connecting(connection.future, requestOut, responseIn, connectsLeft.map(_ - 1), lastEmbargo))

        connection.completeWith(Source.fromGraph(requestOut.source)
          .viaMat(connectionFlow)(Keep.right)
          .toMat(responseIn.sink)(Keep.left)
          .run()(subFusingMaterializer))
      }

      def connectionAttemptFailed(cause: Throwable, connectsLeft: Option[Int], lastEmbargo: FiniteDuration): Unit = {
        // without a limit we would retry forever and never complete once the request stream has completed
        val startLimit = connectsLeft.isEmpty && isClosed(requestIn)
        val attemptsLeft = if (startLimit) Some(AttemptsAfterCompletion - 1) else connectsLeft
        val previousEmbargo = if (startLimit) Duration.Zero else lastEmbargo

        if (attemptsLeft.contains(0)) {
          log.warning(cause, "HTTP/2 persistent connection failed after {} attempts, giving up", attempts)
          val message = s"Connection failed after $attempts attempts"
          // a completed request stream is a normal close, the waiting request learns about the failure from its 503
          def giveUp(): Unit =
            if (isClosed(requestIn)) completeStage()
            else failStage(new RuntimeException(message, cause))
          if (isAvailable(requestIn)) {
            // answer the triggering request with a 503 before ending the stream
            val request = grab(requestIn)
            val response = HttpResponse(StatusCodes.ServiceUnavailable, entity = message)
              .withAttributes(request.attributes)
            emit(responseOut, response, () => giveUp())
          } else giveUp()
        } else {
          become(Unconnected)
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
        connectsLeft: Option[Int],
        lastEmbargo:  FiniteDuration
      ) extends State {
        connected.onComplete({
          case Success(_) =>
            onConnected.invoke(())
          case Failure(cause) =>
            onFailed.invoke(cause)
        })(ExecutionContext.parasitic)

        private var requestOutPulled = false
        private var closeFailure: Option[Throwable] = None
        requestOut.setHandler(new OutHandler {
          override def onPull(): Unit =
            requestOutPulled = true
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

        override def onPush(): Unit = () // Pull might have happened before the connection failed. Element is kept in slot.

        override def onPull(): Unit = pullRequestIfPossible()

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
          val newState = new Connected(requestOut, responseIn, connectsLeft, lastEmbargo)
          become(newState)
          if (requestOutPulled) {
            if (isAvailable(requestIn)) newState.dispatchRequest(grab(requestIn))
            else pullRequestIfPossible()
          }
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
            currentState match {
              case c: Connected => c.handleRequestTimedOut(tag)
              case _            => // already disconnected; nothing to do
            }
          case ConnectionMaxAgeReached =>
            currentState match {
              case c: Connected => c.handleMaxAgeReached()
              case _            => // already disconnected; nothing to do
            }
          case other => throw new IllegalArgumentException(s"Unexpected timer key $other") // compiler completeness check pleaser

        }
      }

      class Connected(
        requestOut:   SubSourceOutlet[HttpRequest],
        responseIn:   SubSinkInlet[HttpResponse],
        connectsLeft: Option[Int],
        lastEmbargo:  FiniteDuration
      ) extends State {
        private var ongoingRequests: Map[AssociationTag, Map[AttributeKey[_], RequestResponseAssociation]] = Map.empty
        private var requestsServed: Int = 0
        private var recycling: Boolean = false
        if (isAvailable(responseOut)) responseIn.pull()

        requestOut.setHandler(new OutHandler {
          override def onPull(): Unit =
            // While recycling we stop pulling new requests so the current connection can drain
            // its in-flight requests before being torn down. The next request will arrive on a fresh connection.
            if (!recycling) {
              if (isAvailable(requestIn)) dispatchRequest(grab(requestIn))
              else pullRequestIfPossible()
            }

          override def onDownstreamFinish(cause: Throwable): Unit = cause match {
            case _: SubscriptionWithCancelException.NonFailureCancellation => onDisconnected(None)
            case _ => onDisconnected(None, requestSideFailure = Some(cause))
          }
        })
        responseIn.setHandler(new InHandler {
          override def onPush(): Unit = {
            val response = responseIn.grab()
            response.attribute(associationTagKey) match {
              case Some(tag) if ongoingRequests.contains(tag) =>
                ongoingRequests -= tag
                if (requestTimeout > Duration.Zero) cancelTimer(RequestTimedOut(tag))
                push(responseOut, response.removeAttribute(associationTagKey))
                if (recycling && ongoingRequests.isEmpty) recycleNow()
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
        def onDisconnected(cause: Option[Throwable], timedOut: Option[HttpResponse] = None, requestSideFailure: Option[Throwable] = None): Unit = {
          // Cancel pending recycle / per-request-timeout timers so they don't fire on a later state.
          if (maxConnectionAge > Duration.Zero) cancelTimer(ConnectionMaxAgeReached)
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
          val failedResponses = ongoingRequests.map {
            case (tag, attrs) =>
              val response = (cause match {
                case Some(e: RequestEntityFailedException) =>
                  if (e.correlationAttributes.get(associationTagKey).contains(tag)) requestEntityFailedResponse
                  else connectionClosedResponse
                case _ => errorResponse
              }).withAttributes(attrs)
              resetCauses.get(tag) match {
                case Some(e) => response.addAttribute(AttributeKeys.peerClosedStream, e)
                case None    => response
              }
          }
          emitMultiple[HttpResponse](responseOut, timedOut.toVector ++ failedResponses)
          responseIn.cancel()
          requestOut.fail(new ConnectionBrokenException)
          become(Unconnected)

          if (isAvailable(requestIn)) {
            // a request is waiting to be sent, on a new connection
            if (!recycling) {
              val failure = cause.orElse(requestSideFailure).getOrElse(new StreamTcpException("connection closed before taking a request"))
              connectionAttemptFailed(failure, connectsLeft, lastEmbargo)
            } else connectFresh()
          } else if (isClosed(requestIn)) {
            // user closed PersistentConnection before and we were waiting for remaining responses
            completeStage()
          } else if (isAvailable(responseOut)) pullRequestIfPossible()
        }

        def dispatchRequest(req: HttpRequest): Unit = {
          val tag = new AssociationTag
          // Some cross-compilation woes here:
          // Explicit type ascription is needed to make both 2.12 and 2.13 compile.
          ongoingRequests = ongoingRequests.updated(tag, req.attributes.collect({
            case (key, value: RequestResponseAssociation) => key -> value
          }: PartialFunction[(AttributeKey[_], Any), (AttributeKey[_], RequestResponseAssociation)]))
          if (requestTimeout > Duration.Zero) scheduleOnce(RequestTimedOut(tag), requestTimeout)
          requestOut.push(req.addAttribute(associationTagKey, tag))
          if (isClosed(requestIn)) requestOut.complete() // it was waiting when requestIn completed
          requestsServed += 1
          if (!recycling && maxRequests > 0 && requestsServed >= maxRequests) {
            log.debug("HTTP/2 persistent connection reached max-requests ({}), will recycle once in-flight requests drain", maxRequests)
            recycling = true
          }
        }

        def handleRequestTimedOut(tag: AssociationTag): Unit =
          ongoingRequests.get(tag) match {
            case Some(attrs) =>
              log.warning("HTTP/2 persistent connection request timed out after {}, closing connection", PrettyDuration.format(requestTimeout))
              ongoingRequests -= tag
              onDisconnected(None, Some(timeoutResponse.withAttributes(attrs)))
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
          onDisconnected(None)
        }

        override def onPush(): Unit = dispatchRequest(grab(requestIn))
        override def onPull(): Unit = responseIn.pull()

        // onUpstreamFinish expects "reasonable behavior" from downstream stages, i.e. that
        // the downstream stage will eventually close all remaining inputs/outputs. Note
        // that the PersistentConnection is often used in combination with HTTP/2 connections
        // which to timeout if the stage completion stalls.
        override def onUpstreamFinish(): Unit = if (!isAvailable(requestIn)) requestOut.complete()

        override def onUpstreamFailure(ex: Throwable): Unit = {
          requestOut.fail(ex)
          responseIn.cancel()
          failStage(ex)
        }
        override def onDownstreamFinish(cause: Throwable): Unit = {
          requestOut.complete()
          responseIn.cancel()
          super.onDownstreamFinish(cause)
        }
      }
    }
  }
}
