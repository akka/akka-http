/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.javadsl.settings

import java.time.Duration

import akka.http.scaladsl
import scala.concurrent.duration._

trait Http2ClientSettings { self: scaladsl.settings.Http2ClientSettings.Http2ClientSettingsImpl =>
  def requestEntityChunkSize: Int
  def withRequestEntityChunkSize(newValue: Int): Http2ClientSettings = self.copy(requestEntityChunkSize = newValue)

  def incomingConnectionLevelBufferSize: Int
  def withIncomingConnectionLevelBufferSize(newValue: Int): Http2ClientSettings = self.copy(incomingConnectionLevelBufferSize = newValue)

  def incomingStreamLevelBufferSize: Int
  def withIncomingStreamLevelBufferSize(newValue: Int): Http2ClientSettings = copy(incomingStreamLevelBufferSize = newValue)

  def maxConcurrentStreams: Int
  def withMaxConcurrentStreams(newValue: Int): Http2ClientSettings = copy(maxConcurrentStreams = newValue)

  def outgoingControlFrameBufferSize: Int
  def withOutgoingControlFrameBufferSize(newValue: Int): Http2ClientSettings = copy(outgoingControlFrameBufferSize = newValue)

  def maxHeaderBlockSize: Int
  def withMaxHeaderBlockSize(newValue: Int): Http2ClientSettings = copy(maxHeaderBlockSize = newValue)

  def maxContinuationFrames: Int
  def withMaxContinuationFrames(newValue: Int): Http2ClientSettings = copy(maxContinuationFrames = newValue)

  def maxHeaderListSize: Int
  def withMaxHeaderListSize(newValue: Int): Http2ClientSettings = copy(maxHeaderListSize = newValue)

  def logFrames: Boolean
  def withLogFrames(shouldLog: Boolean): Http2ClientSettings = copy(logFrames = shouldLog)

  def getPingInterval: Duration = Duration.ofMillis(pingInterval.toMillis)
  def withPingInterval(interval: Duration): Http2ClientSettings = copy(pingInterval = interval.toMillis.millis)

  def getPingTimeout: Duration = Duration.ofMillis(pingTimeout.toMillis)
  def withPingTimeout(timeout: Duration): Http2ClientSettings = copy(pingTimeout = timeout.toMillis.millis)

  def getMaxPersistentAttempts: Int = maxPersistentAttempts
  def withMaxPersistentAttempts(max: Int): Http2ClientSettings = copy(maxPersistentAttempts = max)

  def getCompletionTimeout: Duration = Duration.ofMillis(completionTimeout.toMillis)
  def withCompletionTimeout(timeout: Duration): Http2ClientSettings = copy(completionTimeout = timeout.toMillis.millis)

  def getBaseConnectionBackoff: Duration = Duration.ofMillis(baseConnectionBackoff.toMillis)
  def withBaseConnectionBackoff(backoff: Duration): Http2ClientSettings = copy(baseConnectionBackoff = backoff.toMillis.millis)

  def getMaxConnectionBackoff: Duration = Duration.ofMillis(maxConnectionBackoff.toMillis)
  def withMaxConnectionBackoff(backoff: Duration): Http2ClientSettings = copy(maxConnectionBackoff = backoff.toMillis.millis)

  def getGoawayGracePeriod: Duration = Duration.ofMillis(goawayGracePeriod.toMillis)
  def withGoawayGracePeriod(duration: Duration): Http2ClientSettings = copy(goawayGracePeriod = duration.toMillis.millis)

  def getLimitUndeclaredLengthEntities: Boolean = limitUndeclaredLengthEntities
  def withLimitUndeclaredLengthEntities(newValue: Boolean): Http2ClientSettings = copy(limitUndeclaredLengthEntities = newValue)

  def getPersistentConnectionRequestTimeout: Duration = Duration.ofMillis(persistentConnectionRequestTimeout.toMillis)
  def withPersistentConnectionRequestTimeout(timeout: Duration): Http2ClientSettings = copy(persistentConnectionRequestTimeout = timeout.toMillis.millis)

  def getPersistentConnectionMaxAge: Duration = Duration.ofMillis(persistentConnectionMaxAge.toMillis)
  def withPersistentConnectionMaxAge(maxAge: Duration): Http2ClientSettings = copy(persistentConnectionMaxAge = maxAge.toMillis.millis)

  def getPersistentConnectionMaxRequests: Int = persistentConnectionMaxRequests
  def withPersistentConnectionMaxRequests(maxRequests: Int): Http2ClientSettings = copy(persistentConnectionMaxRequests = maxRequests)

}
