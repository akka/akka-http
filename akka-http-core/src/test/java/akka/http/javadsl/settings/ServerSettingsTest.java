/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.javadsl.settings;

import akka.actor.ActorSystem;
import java.util.Optional;

import org.junit.Test;
import org.scalatestplus.junit.JUnitSuite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class ServerSettingsTest extends JUnitSuite {

    @Test
    public void testCreateWithActorSystem() {
        ActorSystem sys = ActorSystem.create("test");
        ServerSettings settings = ServerSettings.create(sys);
    }

    @Test
    public void testHandlerDispatcher() {
        ActorSystem sys = ActorSystem.create("test");
        ServerSettings settings = ServerSettings.create(sys);
        assertFalse(settings.getHandlerDispatcher().isPresent());
        assertEquals(Optional.of("my-dispatcher"), settings.withHandlerDispatcher(Optional.of("my-dispatcher")).getHandlerDispatcher());
    }
}
