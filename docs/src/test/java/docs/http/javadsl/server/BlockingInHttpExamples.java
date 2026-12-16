/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package docs.http.javadsl.server;

import akka.actor.ActorSystem;
import akka.dispatch.MessageDispatcher;
import akka.http.javadsl.Http;
import akka.http.javadsl.model.HttpResponse;
import akka.http.javadsl.server.Route;
import akka.http.javadsl.settings.ServerSettings;
import akka.stream.SystemMaterializer;
import akka.http.javadsl.testkit.JUnitRouteTest;
import org.junit.Test;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

//#blocking-example-in-default-dispatcher
import static akka.http.javadsl.server.Directives.completeWithFuture;
import static akka.http.javadsl.server.Directives.post;

//#blocking-example-in-default-dispatcher
//#blocking-example-in-dedicated-dispatcher
import static akka.http.javadsl.server.Directives.completeWithFuture;
import static akka.http.javadsl.server.Directives.post;

//#blocking-example-in-dedicated-dispatcher
public class BlockingInHttpExamples extends JUnitRouteTest {

    @Test
    public void compileOnlySpec() throws Exception {
        // just making sure for it to be really compiled / run even if empty
    }

    void blockingHttpDefaultDispatcher() {
        //#blocking-example-in-default-dispatcher
        // BAD (due to blocking in Future, on default dispatcher)
        final Route routes = post( () ->
                completeWithFuture(CompletableFuture.supplyAsync(() -> { // uses defaultDispatcher
                    try {
                        Thread.sleep(5000L); // will block on default dispatcher,
                    } catch (InterruptedException e) {
                    }
                    return HttpResponse.create() // Starving the routing infrastructure
                            .withEntity(Long.toString(System.currentTimeMillis()));
                }))
        );
        //#blocking-example-in-default-dispatcher
    }

    void blockingHttpDedicatedDispatcher() {
        final ActorSystem system = ActorSystem.create();
        //#blocking-example-in-dedicated-dispatcher
        // GOOD (the blocking is now isolated onto a dedicated dispatcher):
        final Route routes = post(() -> {
            final MessageDispatcher dispatcher = system.dispatchers().lookup("my-blocking-dispatcher");
            return completeWithFuture(CompletableFuture.supplyAsync(() -> {
                        try {
                            Thread.sleep(5000L);
                        } catch (InterruptedException e) {
                        }
                        return HttpResponse.create()
                                .withEntity(Long.toString(System.currentTimeMillis()));
                    }, dispatcher // uses the good "blocking dispatcher" that we
                    // configured, instead of the default dispatcher to isolate the blocking.
            ));
        });
        //#blocking-example-in-dedicated-dispatcher
    }


    void handlerDispatcher(Route route) {
        final ActorSystem system = ActorSystem.create();
        //#handler-dispatcher
        final MessageDispatcher dispatcher = system.dispatchers().lookup("my-dispatcher");
        Http.get(system).newServerAt("localhost", 8080)
            .withSettings(ServerSettings.create(system).withHandlerDispatcher(Optional.of("my-dispatcher")))
            .bind(route.handler(system, dispatcher, SystemMaterializer.get(system).materializer()));
        //#handler-dispatcher
    }
}
