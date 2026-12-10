package com.quonfig.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.quonfig.sdk.eval.ContextSet;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

/**
 * The log-level walk-up caches which config keys exist per logger path (qfg-hcu43.5). It must start
 * over on every install, and it must never cache an evaluated level: rules can depend on context.
 */
class LogLevelKeyCacheTest {

  private HttpServer server;

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
  }

  private static String logLevel(String id, String key, String rulesJson) {
    return "{\"id\":\""
        + id
        + "\",\"key\":\""
        + key
        + "\",\"type\":\"log_level\",\"valueType\":\"log_level\",\"default\":{\"rules\":["
        + rulesJson
        + "]},\"environments\":[]}";
  }

  private static String always(String level) {
    return "{\"criteria\":[{\"operator\":\"ALWAYS_TRUE\"}],"
        + "\"value\":{\"type\":\"log_level\",\"value\":\""
        + level
        + "\"}}";
  }

  private static String whenPlan(String plan, String level) {
    return "{\"criteria\":[{\"propertyName\":\"user.plan\",\"operator\":\"PROP_IS_ONE_OF\","
        + "\"valueToMatch\":{\"type\":\"string_list\",\"value\":[\""
        + plan
        + "\"]}}],\"value\":{\"type\":\"log_level\",\"value\":\""
        + level
        + "\"}}";
  }

  private static void respond(HttpExchange ex, int generation, String configs) throws IOException {
    byte[] body =
        ("{\"configs\":["
                + configs
                + "],\"meta\":{\"version\":\"v"
                + generation
                + "\",\"environment\":\"production\",\"workspaceId\":\"ws\",\"generation\":"
                + generation
                + "}}")
            .getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("ETag", "\"v" + generation + "\"");
    ex.sendResponseHeaders(200, body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private Quonfig client(AtomicInteger generation, Map<Integer, String> configsByGeneration)
      throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v2/configs",
        ex -> respond(ex, generation.get(), configsByGeneration.get(generation.get())));
    server.createContext(
        "/api/v2/sse/config",
        ex -> {
          ex.sendResponseHeaders(503, -1);
          ex.close();
        });
    server.start();
    String base = "http://127.0.0.1:" + server.getAddress().getPort();
    return new Quonfig(
        Options.builder()
            .sdkKey("test-sdk")
            .apiUrls(List.of(base))
            .streamUrls(List.of(base))
            .telemetryUrl(base)
            .environment("production")
            .initTimeout(Duration.ofSeconds(5))
            .disableTelemetry(true)
            .build());
  }

  @Test
  void anInstallThatAddsACloserAncestorIsSeenOnTheNextRead() throws Exception {
    AtomicInteger gen = new AtomicInteger(1);
    Map<Integer, String> configs =
        Map.of(
            1,
            logLevel("c1", "com.foo", always("WARN")),
            2,
            logLevel("c1", "com.foo", always("WARN"))
                + ","
                + logLevel("c2", "com.foo.bar", always("DEBUG")));
    try (Quonfig q = client(gen, configs)) {
      q.initFuture().get(5, TimeUnit.SECONDS);
      assertEquals(Optional.of(LogLevel.WARN), q.getLogLevel("com.foo.bar.Baz", null));
      assertEquals(Optional.of(LogLevel.WARN), q.getLogLevel("com.foo.bar.Baz", null));

      gen.set(2);
      q.refresh();
      assertEquals(2, q.heldGeneration());
      assertEquals(Optional.of(LogLevel.DEBUG), q.getLogLevel("com.foo.bar.Baz", null));
      assertFalse(q.shouldLog("com.foo.bar.Baz", Level.TRACE));
      assertTrue(q.shouldLog("com.foo.bar.Baz", Level.DEBUG));
    }
  }

  @Test
  void anInstallThatRemovesTheOnlyKeyLeavesNoOpinion() throws Exception {
    AtomicInteger gen = new AtomicInteger(1);
    Map<Integer, String> configs =
        Map.of(
            1,
            logLevel("c1", "com.foo", always("ERROR")),
            2,
            logLevel("c9", "other", always("INFO")));
    try (Quonfig q = client(gen, configs)) {
      q.initFuture().get(5, TimeUnit.SECONDS);
      assertEquals(Optional.of(LogLevel.ERROR), q.getLogLevel("com.foo.Bar", null));
      gen.set(2);
      q.refresh();
      assertEquals(Optional.empty(), q.getLogLevel("com.foo.Bar", null));
      assertTrue(q.shouldLog("com.foo.Bar", Level.TRACE));
    }
  }

  @Test
  void theLevelIsEvaluatedPerCallNotCached() throws Exception {
    AtomicInteger gen = new AtomicInteger(1);
    // com.foo.bar only answers for enterprise users; otherwise the walk goes on to com.foo.
    Map<Integer, String> configs =
        Map.of(
            1,
            logLevel("c1", "com.foo", always("WARN"))
                + ","
                + logLevel("c2", "com.foo.bar", whenPlan("enterprise", "DEBUG")));
    try (Quonfig q = client(gen, configs)) {
      q.initFuture().get(5, TimeUnit.SECONDS);
      ContextSet ent = new ContextSet().withNamedContext("user", Map.of("plan", "enterprise"));
      ContextSet free = new ContextSet().withNamedContext("user", Map.of("plan", "free"));
      for (int i = 0; i < 3; i++) {
        assertEquals(Optional.of(LogLevel.DEBUG), q.getLogLevel("com.foo.bar.Baz", ent));
        assertEquals(Optional.of(LogLevel.WARN), q.getLogLevel("com.foo.bar.Baz", free));
        assertEquals(Optional.of(LogLevel.WARN), q.getLogLevel("com.foo.bar.Baz", null));
      }
    }
  }

  @Test
  void cacheIsBounded() throws Exception {
    AtomicInteger gen = new AtomicInteger(1);
    Map<Integer, String> configs = Map.of(1, logLevel("c1", "com", always("INFO")));
    try (Quonfig q = client(gen, configs)) {
      q.initFuture().get(5, TimeUnit.SECONDS);
      int n = Quonfig.LoggerKeyCache.MAX_PATHS + 50;
      for (int i = 0; i < n; i++) {
        assertEquals(Optional.of(LogLevel.INFO), q.getLogLevel("com.x" + i + ".Y", null));
      }
      assertEquals(Quonfig.LoggerKeyCache.MAX_PATHS, q.loggerKeyCacheSizeForTest());
    }
  }
}
