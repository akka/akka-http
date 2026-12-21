/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.engine.http2.FrameEvent.Setting
import akka.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class Http2ComplianceSpec extends AnyWordSpec with Matchers {
  private def messageFor(setting: Setting): String =
    intercept[Http2Compliance.Http2ProtocolException](
      Http2Compliance.validateRemoteSetting(setting, receiverIsClient = false)).getMessage

  "validateRemoteSetting" should {
    "state the allowed range and the unsigned value for a MAX_FRAME_SIZE above 2^31-1" in {
      messageFor(Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, -1)) should ===(
        "MAX_FRAME_SIZE MUST be between 16384 and 16777215, attempted setting to: 4294967295!")
    }
    "state the allowed range for a MAX_FRAME_SIZE below the minimum" in {
      messageFor(Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 100)) should ===(
        "MAX_FRAME_SIZE MUST be between 16384 and 16777215, attempted setting to: 100!")
    }
    "name the setting and the value for an invalid SETTINGS_ENABLE_PUSH" in {
      messageFor(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 2)) should ===("Invalid value for SETTINGS_ENABLE_PUSH: 2")
    }
  }
}
