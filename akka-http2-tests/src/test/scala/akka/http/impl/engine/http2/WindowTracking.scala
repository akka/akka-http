/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.engine.http2.FrameEvent._
import akka.http.impl.engine.http2.Http2Protocol.FrameType
import akka.stream.impl.io.ByteStringParser.ByteReader
import akka.util.ByteString

import scala.concurrent.duration._

trait WindowTracking extends Http2FrameProbeDelegator with Http2FrameSending {
  override def sendDATA(streamId: Int, endStream: Boolean, data: ByteString): Unit = {
    updateWindowForIncomingDataOnConnection(_ - data.length)
    updateWindowForIncomingData(streamId, _ - data.length)
    super.sendDATA(streamId, endStream, data)
  }

  /** Sends a padded DATA frame, the pad length field and the padding count against the windows. */
  def sendPaddedDATA(streamId: Int, data: ByteString, paddingLength: Int): Unit = {
    val padding = paddingLength + 1
    updateWindowForIncomingDataOnConnection(_ - (data.length + padding))
    updateWindowForIncomingData(streamId, _ - (data.length + padding))
    sendFrame(DataFrame(streamId, endStream = false, data, padding))
  }

  override def sendWINDOW_UPDATE(streamId: Int, windowSizeIncrement: Int): Unit = {
    super.sendWINDOW_UPDATE(streamId, windowSizeIncrement)
    if (streamId == 0) updateFromServerWindowForConnection(_ + windowSizeIncrement)
    else updateFromServerWindows(streamId, _ + windowSizeIncrement)
  }

  def sendDATAInFrames(streamId: Int, length: Int): Unit =
    ByteString(new Array[Byte](length)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(sendDATA(streamId, endStream = false, _))

  def collectFramesUntilRstStream(): Vector[FrameEvent] = collectFramesUntil(_.isInstanceOf[RstStreamFrame])

  /** Collects frames up to and including the first one matching `isLast`, tracking WINDOW_UPDATEs */
  @scala.annotation.tailrec
  final def collectFramesUntil(isLast: FrameEvent => Boolean, acc: Vector[FrameEvent] = Vector.empty): Vector[FrameEvent] = {
    val frame = expect[FrameEvent]()
    frame match {
      case w: WindowUpdateFrame =>
        if (w.streamId == 0) {
          updateWindowForIncomingDataOnConnection(_ + w.windowSizeIncrement)
          connectionWindowUpdates :+= w.windowSizeIncrement
        } else {
          updateWindowForIncomingData(w.streamId, _ + w.windowSizeIncrement)
          streamWindowUpdates :+= w.windowSizeIncrement
        }
      case _ =>
    }
    if (isLast(frame)) acc :+ frame else collectFramesUntil(isLast, acc :+ frame)
  }

  /** The peer may still credit windows, but must send nothing else; the PING ack marks the end. */
  def expectNoFramesExceptWindowUpdates(): Unit = {
    val pingData = ByteString(1, 2, 3, 4, 5, 6, 7, 8)
    sendFrame(PingFrame(ack = false, pingData))
    var header = expectFrameHeader()
    while (header.frameType == FrameType.WINDOW_UPDATE) {
      expectBytes(header.payloadLength)
      header = expectFrameHeader()
    }
    assert(header.frameType == FrameType.PING, s"expected PING but got ${header.frameType}")
    assert(expectBytes(header.payloadLength) == pingData)
    expectNoBytes(100.millis)
  }

  /** Sends a PING and collects the frames up to its ack, tracking WINDOW_UPDATEs. The ack itself is not included. */
  def collectFramesUntilPingAck(): Vector[FrameEvent] = {
    sendFrame(PingFrame(ack = false, ByteString(8, 7, 6, 5, 4, 3, 2, 1)))
    collectFramesUntil(_.isInstanceOf[PingFrame]).init
  }

  def sendWindowFullOfData(streamId: Int): Int = {
    val dataLength = remainingWindowForIncomingData(streamId)
    sendDATA(streamId, endStream = false, ByteString(Array.fill[Byte](dataLength)(23)))
    dataLength
  }
  def expectWindowUpdate(): Unit =
    expectFrameFlagsStreamIdAndPayload(FrameType.WINDOW_UPDATE) match {
      case (flags, streamId, payload) =>
        // TODO: DRY up with autoFrameHandler
        val windowSizeIncrement = new ByteReader(payload).readIntBE()

        if (streamId == 0) {
          updateWindowForIncomingDataOnConnection(_ + windowSizeIncrement)
          connectionWindowUpdates :+= windowSizeIncrement
        } else {
          updateWindowForIncomingData(streamId, _ + windowSizeIncrement)
          streamWindowUpdates :+= windowSizeIncrement
        }
    }

  final def pollForWindowUpdates(duration: FiniteDuration): Unit =
    try {
      within(duration)(expectWindowUpdate())

      pollForWindowUpdates(duration)
    } catch {
      case e: AssertionError if e.getMessage contains "but only got [0] bytes" =>
      // timeout, that's expected
      case e: AssertionError if (e.getMessage contains "block took") && (e.getMessage contains "exceeding") =>
        // pause like GC, poll again just to be sure
        pollForWindowUpdates(duration)
    }

  /** The increments of all stream-level WINDOW_UPDATE frames received so far */
  var streamWindowUpdates: Vector[Int] = Vector.empty
  /** The increments of all connection-level WINDOW_UPDATE frames received so far */
  var connectionWindowUpdates: Vector[Int] = Vector.empty

  // keep counters that are updated on outgoing network.sendDATA and incoming WINDOW_UPDATE frames
  private var windowsForIncomingData: Map[Int, Int] = Map.empty.withDefaultValue(Http2Protocol.InitialWindowSize)
  private var windowForIncomingDataOnConnection = Http2Protocol.InitialWindowSize
  def remainingWindowForIncomingDataOnConnection: Int = windowForIncomingDataOnConnection
  def remainingStreamWindowForIncomingData(streamId: Int): Int = windowsForIncomingData(streamId)
  def remainingWindowForIncomingData(streamId: Int): Int = remainingStreamWindowForIncomingData(streamId) min remainingWindowForIncomingDataOnConnection

  def updateWindowMap(streamId: Int, update: Int => Int): Map[Int, Int] => Map[Int, Int] =
    map => map.updated(streamId, update(map(streamId)))

  def safeUpdate(update: Int => Int): Int => Int = { oldValue =>
    val newValue = update(oldValue)
    assert(newValue >= 0)
    newValue
  }

  def updateWindowForIncomingData(streamId: Int, update: Int => Int): Unit =
    windowsForIncomingData = updateWindowMap(streamId, safeUpdate(update))(windowsForIncomingData)
  def updateWindowForIncomingDataOnConnection(update: Int => Int): Unit =
    windowForIncomingDataOnConnection = safeUpdate(update)(windowForIncomingDataOnConnection)

}
