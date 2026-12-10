package com.quonfig.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.quonfig.sdk.corpus.ItdLocator;
import com.quonfig.sdk.eval.ContextSet;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;
import org.slf4j.helpers.NOPLogger;

/**
 * Allocation guard for the read path (qfg-hcu43.5). Each case is warmed up with 50,000 calls, then
 * the calling thread's allocated bytes are measured over 10,000 calls (best of three rounds, so a
 * JIT compile landing mid-round does not count). A case fails when it allocates more than its
 * ceiling, which is what the code needed when the ceiling was set, times 1.25.
 *
 * <p>Contexts are built once, outside the measured loop, so the numbers are the SDK's own cost. The
 * workload is integration-test-data's bench/ workspace plus a logger walk-up (two missing ancestors
 * and one hit), the call the logback and log4j2 filters make per log statement.
 *
 * <p>Run by the {@code allocationGuard} Gradle task (which {@code test} depends on) in its own JVM
 * with {@code -XX:-DoEscapeAnalysis}: the count is then every allocation the code makes, identical
 * from run to run, instead of whatever one JIT compile happened to scalar-replace (with escape
 * analysis on, the same case varied by up to 100 bytes between runs). Bytes, never wall-clock.
 * Skipped where {@code com.sun.management.ThreadMXBean} cannot count allocated bytes.
 */
class ReadPathAllocationGuardTest {

  private static final int WARMUP = 50_000;
  private static final int MEASURE = 10_000;
  private static final int ROUNDS = 3;

  /**
   * Ceilings in bytes per call: telemetry off, telemetry on (default collectors). Each is the
   * measured value times 1.25, rounded up to 8, measured with escape analysis off on OpenJDK 17.
   * Before qfg-hcu43.5 the same cases allocated (off / on): log-level/d 2,488 / 2,976; log-level/d
   * details 2,488 / 2,976; flag-targeted/default 2,232 / 2,752; flag-static 904 / 1,368; miss 616 /
   * 616; getLogLevel walk-up 2,488 / 2,944.
   */
  private static final Map<String, long[]> CEILINGS = new LinkedHashMap<>();

  static {
    CEILINGS.put("log-level/a", new long[] {592, 792});
    CEILINGS.put("log-level/b", new long[] {704, 904});
    CEILINGS.put("log-level/c", new long[] {840, 1040});
    CEILINGS.put("log-level/d", new long[] {856, 1056});
    CEILINGS.put("log-level/d details", new long[] {1704, 1904});
    CEILINGS.put("flag-targeted/listed", new long[] {264, 512});
    CEILINGS.put("flag-targeted/segment", new long[] {560, 816});
    CEILINGS.put("flag-targeted/rollout-in", new long[] {1000, 1256});
    CEILINGS.put("flag-targeted/rollout-out", new long[] {1000, 1256});
    CEILINGS.put("flag-targeted/default", new long[] {752, 1000});
    CEILINGS.put("flag-targeted/default featureIsOn", new long[] {752, 1000});
    CEILINGS.put("flag-static", new long[] {296, 544});
    CEILINGS.put("miss", new long[] {64, 64});
    CEILINGS.put("getLogLevel walk-up", new long[] {592, 776});
    CEILINGS.put("shouldLog walk-up", new long[] {592, 776});
  }

  private static com.sun.management.ThreadMXBean mx;

  @BeforeAll
  static void allocationCounting() {
    java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    assumeTrue(
        bean instanceof com.sun.management.ThreadMXBean,
        "no com.sun.management.ThreadMXBean on this JVM");
    mx = (com.sun.management.ThreadMXBean) bean;
    assumeTrue(mx.isThreadAllocatedMemorySupported(), "thread allocation counting unsupported");
    if (!mx.isThreadAllocatedMemoryEnabled()) mx.setThreadAllocatedMemoryEnabled(true);
    assumeTrue(mx.isThreadAllocatedMemoryEnabled(), "thread allocation counting disabled");
  }

  @TempDir static Path loggerWorkspace;

  private static ContextSet ctx(String name, Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return new ContextSet().withNamedContext(name, m);
  }

  private static ContextSet request(int status, String method, String route) {
    return ctx("request", "status", status, "method", method, "route", route);
  }

  private static ContextSet user(String key, String country, String plan) {
    return ctx("user", "key", key, "country", country, "plan", plan);
  }

  private static Quonfig client(String datadir, boolean telemetry, ContextSet global) {
    Options.Builder b =
        Options.builder()
            .datadir(datadir)
            .environment("Production")
            .enableQuonfigUserContext(false)
            .dataDirAutoReload(false)
            .logger(NOPLogger.NOP_LOGGER)
            .envLookup(k -> Optional.empty());
    if (telemetry) {
      b.telemetrySender(payload -> {}); // default collectors, nothing sent
    } else {
      b.disableTelemetry(true);
    }
    if (global != null) b.globalContext(global);
    return new Quonfig(b.build());
  }

  private static long bytesPerCall(IntSupplier op) {
    long tid = Thread.currentThread().getId();
    int sink = 0;
    for (int i = 0; i < WARMUP; i++) sink += op.getAsInt();
    long best = Long.MAX_VALUE;
    for (int r = 0; r < ROUNDS; r++) {
      long a0 = mx.getThreadAllocatedBytes(tid);
      for (int i = 0; i < MEASURE; i++) sink += op.getAsInt();
      long a1 = mx.getThreadAllocatedBytes(tid);
      best = Math.min(best, (a1 - a0) / MEASURE);
    }
    if (sink == 42) System.out.print(""); // keep the results live
    return best;
  }

  private static final class Case {
    final String name;
    final IntSupplier op;

    Case(String name, IntSupplier op) {
      this.name = name;
      this.op = op;
    }
  }

  private void runAll(boolean telemetry) throws Exception {
    String bench = ItdLocator.require("bench/workspace").resolve("bench/workspace").toString();
    Path logDir = loggerWorkspace.resolve("ws");
    if (!Files.exists(logDir)) {
      Files.createDirectories(logDir.resolve("log-levels"));
      Files.createDirectories(logDir.resolve("configs"));
      Files.createDirectories(logDir.resolve("feature-flags"));
      Files.createDirectories(logDir.resolve("segments"));
      Files.writeString(
          logDir.resolve("quonfig.json"),
          "{\"workspace\":\"guard\",\"environments\":[\"Production\"]}");
      Files.writeString(
          logDir.resolve("log-levels").resolve("com.example.json"),
          "{\"key\":\"com.example\",\"type\":\"log_level\",\"valueType\":\"log_level\","
              + "\"default\":{\"rules\":[{\"criteria\":[{\"operator\":\"ALWAYS_TRUE\"}],"
              + "\"value\":{\"type\":\"log_level\",\"value\":\"INFO\"}}]}}");
    }

    ContextSet global = ctx("app", "key", "api", "role", "primary");
    try (Quonfig logLevels = client(bench, telemetry, global);
        Quonfig flags = client(bench, telemetry, null);
        Quonfig loggers = client(logDir.toString(), telemetry, null)) {
      ContextSet a = request(500, "GET", "configs");
      ContextSet b = request(204, "OPTIONS", "configs");
      ContextSet c = request(200, "GET", "eval-with-context");
      ContextSet d = request(200, "GET", "configs");
      ContextSet listed = user("acct-0037", "DE", "free");
      ContextSet segment = user("visitor-3", "DE", "enterprise");
      ContextSet in = user("visitor-1", "US", "free");
      ContextSet out = user("visitor-2", "US", "free");
      ContextSet dflt = user("visitor-3", "DE", "free");

      // Correctness first: a guard that measures a wrong answer measures nothing.
      assertEquals("DEBUG", logLevels.getString("log-level.app", null, a));
      assertEquals("WARN", logLevels.getString("log-level.app", null, b));
      assertTrue(List.of("INFO", "WARN").contains(logLevels.getString("log-level.app", null, c)));
      assertEquals("DEBUG", logLevels.getString("log-level.app", null, d));
      assertEquals(Boolean.TRUE, flags.getBool("bench.flag.targeted", null, listed));
      assertEquals(Boolean.TRUE, flags.getBool("bench.flag.targeted", null, segment));
      assertEquals(Boolean.TRUE, flags.getBool("bench.flag.targeted", null, in));
      assertEquals(Boolean.FALSE, flags.getBool("bench.flag.targeted", null, out));
      assertEquals(Boolean.FALSE, flags.getBool("bench.flag.targeted", null, dflt));
      assertEquals(Boolean.TRUE, flags.getBool("bench.flag.static", null));
      assertEquals(Boolean.FALSE, flags.getBool("bench.does.not.exist", false));
      assertEquals(
          Optional.of(LogLevel.INFO), loggers.getLogLevel("com.example.app.Handler", null));

      List<Case> cases = new ArrayList<>();
      cases.add(
          new Case("log-level/a", () -> logLevels.getString("log-level.app", null, a).length()));
      cases.add(
          new Case("log-level/b", () -> logLevels.getString("log-level.app", null, b).length()));
      cases.add(
          new Case("log-level/c", () -> logLevels.getString("log-level.app", null, c).length()));
      cases.add(
          new Case("log-level/d", () -> logLevels.getString("log-level.app", null, d).length()));
      cases.add(
          new Case(
              "log-level/d details",
              () -> logLevels.getStringDetails("log-level.app", null, d).metadata().size()));
      cases.add(
          new Case(
              "flag-targeted/listed",
              () -> flags.getBool("bench.flag.targeted", null, listed) ? 1 : 0));
      cases.add(
          new Case(
              "flag-targeted/segment",
              () -> flags.getBool("bench.flag.targeted", null, segment) ? 1 : 0));
      cases.add(
          new Case(
              "flag-targeted/rollout-in",
              () -> flags.getBool("bench.flag.targeted", null, in) ? 1 : 0));
      cases.add(
          new Case(
              "flag-targeted/rollout-out",
              () -> flags.getBool("bench.flag.targeted", null, out) ? 1 : 0));
      cases.add(
          new Case(
              "flag-targeted/default",
              () -> flags.getBool("bench.flag.targeted", null, dflt) ? 1 : 0));
      cases.add(
          new Case(
              "flag-targeted/default featureIsOn",
              () -> flags.featureIsOn("bench.flag.targeted", dflt) ? 1 : 0));
      cases.add(new Case("flag-static", () -> flags.getBool("bench.flag.static", null) ? 1 : 0));
      cases.add(new Case("miss", () -> flags.getBool("bench.does.not.exist", false) ? 1 : 0));
      cases.add(
          new Case(
              "getLogLevel walk-up",
              () -> loggers.getLogLevel("com.example.app.Handler", null).get().ordinal()));
      cases.add(
          new Case(
              "shouldLog walk-up",
              () -> loggers.shouldLog("com.example.app.Handler", Level.DEBUG) ? 1 : 0));

      List<String> over = new ArrayList<>();
      StringBuilder report = new StringBuilder();
      for (Case k : cases) {
        long measured = bytesPerCall(k.op);
        long ceiling = CEILINGS.get(k.name)[telemetry ? 1 : 0];
        report.append(
            String.format(
                "alloc-guard telemetry=%s %-36s %6d B/call (ceiling %d)%n",
                telemetry ? "on " : "off", k.name, measured, ceiling));
        if (measured > ceiling) over.add(k.name + ": " + measured + " B > " + ceiling + " B");
      }
      System.out.print(report);
      assertTrue(
          over.isEmpty(),
          "read-path allocation over its ceiling (telemetry "
              + (telemetry ? "on" : "off")
              + "): "
              + over
              + "\n"
              + report);
    }
  }

  @Test
  void telemetryOff() throws Exception {
    runAll(false);
  }

  @Test
  void telemetryOn() throws Exception {
    runAll(true);
  }
}
