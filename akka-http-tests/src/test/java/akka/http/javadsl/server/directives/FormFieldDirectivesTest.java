/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.javadsl.server.directives;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.Test;

import akka.http.javadsl.model.ContentTypes;
import akka.http.javadsl.model.HttpEntities;
import akka.http.javadsl.model.HttpRequest;
import akka.http.javadsl.model.MediaTypes;
import akka.http.javadsl.server.Route;
import akka.http.javadsl.testkit.JUnitRouteTest;
import akka.http.javadsl.testkit.TestRoute;
import akka.http.javadsl.unmarshalling.Unmarshaller;

public class FormFieldDirectivesTest extends JUnitRouteTest {

  private HttpRequest form(int fields) {
    String body = IntStream.rangeClosed(1, fields).mapToObj(i -> "f" + i + "=v").collect(Collectors.joining("&"));
    return HttpRequest.POST("/").withEntity(HttpEntities.create(ContentTypes.APPLICATION_X_WWW_FORM_URLENCODED, body));
  }

  private TestRoute routeWithLimit(int limit) {
    Route route = mapRequestContext(
      ctx -> ctx.withParserSettings(ctx.getParserSettings().withMaxFormFieldCount(limit)),
      () -> formField("f1", value -> complete(value)));
    return testRoute(route);
  }

  @Test
  public void testFormFieldCountLimit() {
    TestRoute route = routeWithLimit(3);

    route.run(form(3)).assertStatusCode(200).assertEntity("v");
    route.run(form(4)).assertStatusCode(400);
  }

  @Test
  public void testFormDataUnmarshallerWithParserSettings() {
    Route route = extractParserSettings(settings ->
      entity(
        Unmarshaller.entityToWwwUrlEncodedFormData(settings.withMaxFormFieldCount(3)),
        formData -> complete(Integer.toString(formData.getFields().toMap().size()))));
    TestRoute testRoute = testRoute(route);

    testRoute.run(form(3)).assertStatusCode(200).assertEntity("3");
    testRoute.run(form(4)).assertStatusCode(400);
  }
}
