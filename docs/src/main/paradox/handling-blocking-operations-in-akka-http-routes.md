# Handling blocking operations in Akka HTTP

Sometimes it is difficult to avoid performing the blocking operations and there
are good chances that the blocking is done inside a Future execution, which may
lead to problems. It is important to handle the blocking operations correctly.

## Problem

Using @scala[`context.dispatcher`]@java[`context.dispatcher()`] as the dispatcher on which the blocking Future
executes can be a problem - the same dispatcher is used by the routing
infrastructure to actually handle the incoming requests. 

If all of the available threads are blocked, the routing infrastructure will end up *starving*. 
Therefore, routing infrastructure should not be blocked. Instead, a dedicated dispatcher
for blocking operations should be used.

@@@ note

Blocking APIs should also be avoided if possible. Try to find or build Reactive APIs,
such that blocking is minimised, or moved over to dedicated dispatchers.

Often when integrating with existing libraries or systems it is not possible to
avoid blocking APIs. The following solution explains how to handle blocking
operations properly.

Note that the same hints apply to managing blocking operations anywhere in Akka,
including in Actors etc.

@@@

In the thread state diagrams below the colours have the following meaning:

 * Turquoise - Sleeping state
 * Orange - Waiting state
 * Green - Runnable state

The thread information was recorded using the YourKit profiler, however any good JVM profiler 
has this feature (including the free and bundled with the Oracle JDK VisualVM, as well as Oracle Flight Recorder). 

### Problem example: blocking the default dispatcher

Scala
:   @@snip [BlockingInHttpExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/BlockingInHttpExamplesSpec.scala) { #blocking-example-in-default-dispatcher }

Java
:   @@snip [BlockingInHttpExamples.java](/docs/src/test/java/docs/http/javadsl/server/BlockingInHttpExamples.java) { #blocking-example-in-default-dispatcher }

Here the app is exposed to a load of continuous GET requests and large numbers
of akka.actor.default-dispatcher threads are handling requests. The orange
portion of the thread shows that it is idle. Idle threads are fine -
they're ready to accept new work. However, large amounts of Turquoise (sleeping) threads are very bad!

![DispatcherBehaviourOnBadCode.png](DispatcherBehaviourOnBadCode.png)

@@@ div { .group-scala }
After some time, the app is exposed to the load of POST requests,
which will block these threads.
@@@
@@@ div { .group-java }
Since we're using the Java `CompletableFuture` in this example, the blocking will happen on its
default pool which is the _global_ `ForkJoinPool.commonPool()`. With Scala Futures the in-scope 
provided dispatcher would be used. Both these dispatchers are ForkJoin pools by default, and are 
not best suited for blocking operations.
@@@
For example, the above screenshot shows an Akka FJP dispatchers threads,
named "`default-akka.default-dispatcher2,3,4`" going into the blocking state, after having been idle. 
It can be observed that the number of new threads increases, "`default-akka.actor.default-dispatcher 18,19,20,...`" 
however they go to sleep state immediately, thus wasting the resources.
@java[The same happens to the global `ForkJoinPool` when using Java Futures.]

The number of such new threads depends on the default dispatcher configuration,
but it will likely not exceed 50. Since many POST requests are being processed, the entire
thread pool is starved. The blocking operations dominate such that the routing
infra has no thread available to handle the other requests.

In essence, the @scala[`Thread.sleep`]@java[`Thread.sleep()`] operation has dominated all threads and caused anything 
executing on the default dispatcher to starve for resources (including any Actors
that you have not configured an explicit dispatcher for).

## Solution: Dedicated dispatcher for blocking operations

In `application.conf`, the dispatcher dedicated to blocking behaviour should
be configured as follows:

```conf
my-blocking-dispatcher {
  type = Dispatcher
  executor = "thread-pool-executor"
  thread-pool-executor {
    fixed-pool-size = 16
  }
  throughput = 1
}
```

There are many dispatcher options available which can be found in @extref[Dispatchers](akka-docs:dispatchers.html).

Here `thread-pool-executor` is used, which has a hardcoded limit of threads. It keeps a set number of threads
available that allow for safe isolation of the blocking operations. The size settings should depend on the app's
functionality and the number of cores the server has.

Whenever blocking has to be done, use the above configured dispatcher
instead of the default one:

Scala
:   @@snip [BlockingInHttpExamplesSpec.scala](/docs/src/test/scala/docs/http/scaladsl/server/BlockingInHttpExamplesSpec.scala) { #blocking-example-in-dedicated-dispatcher }

Java
:   @@snip [BlockingInHttpExamples.java](/docs/src/test/java/docs/http/javadsl/server/BlockingInHttpExamples.java) { #blocking-example-in-dedicated-dispatcher }

This forces the app to use the same load, initially normal requests and then
the blocking requests. The thread pool behaviour is shown in the figure.

![DispatcherBehaviourOnGoodCode.png](DispatcherBehaviourOnGoodCode.png)

Initially, the normal requests are easily handled by the default dispatcher - the
green lines, which represent the actual execution.

When blocking operations are issued, the `my-blocking-dispatcher`
starts up to the number of configured threads. It handles sleeping. After
a certain period of nothing happening to the threads, it shuts them down.

If another bunch of operations have to be done, the pool will start new
threads that will take care of putting them into sleep state, but the
threads are not wasted.

In this case, the throughput of the normal GET requests was not impacted -
they were still served on the default dispatcher.

This is the recommended way of dealing with any kind of blocking in reactive
applications. It is referred to as "bulkheading" or "isolating" the bad behaving
parts of an app. In this case, bad behaviour of blocking operations.

There is good documentation available in Akka docs section,
@extref[Blocking needs careful management](akka-docs:dispatchers.html#blocking-needs-careful-management).

## Running the request handler on a separate dispatcher

Instead of isolating individual blocking operations, the request handler (a function, a flow or a route)
can be run on a dispatcher of its own, using the `akka.http.server.handler-dispatcher` setting or
`ServerSettings.withHandlerDispatcher`. This keeps the work of the handler away from the dispatcher
used for the connection handling. Binding fails if the dispatcher does not exist.

For HTTP/1.1 this adds an asynchronous boundary between the connection handling and the handler, which costs
a little for each request, unless the connection stream already runs on that dispatcher, for example because
the server is bound with a materializer using it. The boundary replaces the dispatcher and input buffer attributes of a handler flow.
For HTTP/2 each request is submitted to the dispatcher as a task, instead of to `system.dispatcher`.
Whether tasks are batched with other tasks depends on the dispatcher. A handler that waits for results scheduled
on the same dispatcher needs one that does not batch, for example a dispatcher based on virtual threads.

Only the handler is moved: connection handling, streamed request or response entities and the flows of
WebSocket or other upgrades still run on the dispatcher of the connection. The setting does not apply to
`connectionSource` or `serverLayer`, where the application runs the handler itself.

For a route, the handler dispatcher runs the route up to the first asynchronous step. Futures started in the route,
for example with `onComplete` or `complete(Future)`, and the inner route of asynchronous directives, such as `onSuccess`
or `entity(as[T])` on a streamed body, run on the execution context the route was converted with. To use the
dispatcher there too, convert the route with it and bind the result:

Scala
:   ```scala
    val dispatcher = system.dispatchers.lookup("my-dispatcher")
    Http().newServerAt("localhost", 8080)
      .withSettings(ServerSettings(system).withHandlerDispatcher(Some("my-dispatcher")))
      .bind(Route.toFunction(route, dispatcher, SystemMaterializer(system).materializer))
    ```

Java
:   ```java
    ExecutionContextExecutor dispatcher = system.dispatchers().lookup("my-dispatcher");
    Http.get(system).newServerAt("localhost", 8080)
        .withSettings(ServerSettings.create(system).withHandlerDispatcher(Optional.of("my-dispatcher")))
        .bind(route.handler(system, dispatcher, SystemMaterializer.get(system).materializer()));
    ```

Use `bind` with the function, not `bindFlow`, so that HTTP/2 is used on an HTTP/2 enabled server.

This does not make blocking calls safe on a dispatcher not meant for blocking, it only moves
the handler. Blocking calls still need a dispatcher configured as described above.
