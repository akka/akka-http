/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.javadsl.settings

import java.time.Duration

import akka.annotation.DoNotInherit
import akka.http.scaladsl
import com.typesafe.config.Config
import scala.concurrent.duration._

@DoNotInherit
trait Http2ServerSettings { self: scaladsl.settings.Http2ServerSettings with akka.http.scaladsl.settings.Http2ServerSettings.Http2ServerSettingsImpl =>
  def getRequestEntityChunkSize: Int = requestEntityChunkSize
  def withRequestEntityChunkSize(newRequestEntityChunkSize: Int): Http2ServerSettings

  def getIncomingConnectionLevelBufferSize: Int = incomingConnectionLevelBufferSize
  def withIncomingConnectionLevelBufferSize(newIncomingConnectionLevelBufferSize: Int): Http2ServerSettings

  def getIncomingStreamLevelBufferSize: Int = incomingStreamLevelBufferSize
  def withIncomingStreamLevelBufferSize(newIncomingStreamLevelBufferSize: Int): Http2ServerSettings

  def minCollectStrictEntitySize: Int
  def withMinCollectStrictEntitySize(newValue: Int): Http2ServerSettings

  def getMaxConcurrentStreams: Int = maxConcurrentStreams
  def withMaxConcurrentStreams(newValue: Int): Http2ServerSettings

  def getOutgoingControlFrameBufferSize: Int = outgoingControlFrameBufferSize
  def withOutgoingControlFrameBufferSize(newValue: Int): Http2ServerSettings

  def getMaxHeaderBlockSize: Int = maxHeaderBlockSize
  def withMaxHeaderBlockSize(newValue: Int): Http2ServerSettings

  def getMaxContinuationFrames: Int = maxContinuationFrames
  def withMaxContinuationFrames(newValue: Int): Http2ServerSettings

  def getMaxHeaderListSize: Int = maxHeaderListSize
  def withMaxHeaderListSize(newValue: Int): Http2ServerSettings

  def logFrames: Boolean
  def withLogFrames(shouldLog: Boolean): Http2ServerSettings

  def getPingInterval: Duration = Duration.ofMillis(pingInterval.toMillis)
  def withPingInterval(interval: Duration): Http2ServerSettings = withPingInterval(interval.toMillis.millis)

  def getPingTimeout: Duration = Duration.ofMillis(pingTimeout.toMillis)
  def withPingTimeout(timeout: Duration): Http2ServerSettings = withPingTimeout(timeout.toMillis.millis)

  def maxResets: Int

  def withMaxResets(n: Int): Http2ServerSettings = copy(maxResets = n)

  def getMaxResetsInterval: Duration = Duration.ofMillis(maxResetsInterval.toMillis)

  def withMaxResetsInterval(interval: Duration): Http2ServerSettings = copy(maxResetsInterval = interval.toMillis.millis)

  def getGoawayGracePeriod: Duration = Duration.ofMillis(goawayGracePeriod.toMillis)

  def withGoawayGracePeriod(duration: Duration): Http2ServerSettings = copy(goawayGracePeriod = duration.toMillis.millis)

  def getLimitUndeclaredLengthEntities: Boolean = limitUndeclaredLengthEntities
  def withLimitUndeclaredLengthEntities(newValue: Boolean): Http2ServerSettings

}
object Http2ServerSettings extends SettingsCompanion[Http2ServerSettings] {
  def create(config: Config): Http2ServerSettings = scaladsl.settings.Http2ServerSettings(config)
  def create(configOverrides: String): Http2ServerSettings = scaladsl.settings.Http2ServerSettings(configOverrides)
}
