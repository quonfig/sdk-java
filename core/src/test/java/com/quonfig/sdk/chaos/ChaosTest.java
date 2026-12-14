package com.quonfig.sdk.chaos;

import com.quonfig.sdk.OnInitFailure;
import com.quonfig.sdk.Options;
import com.quonfig.sdk.Quonfig;
import com.quonfig.sdk.exceptions.QuonfigInitException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Cross-SDK chaos harness — sdk-java runner (bead qfg-47c2.5).
 *
 * <p>Wires sdk-java's test runner to {@code integration-test-data/chaos/}. The shared launcher
 * ({@code integration-test-data/chaos/start-chaos.sh}) must already have booted toxiproxy and a
 * locally-spawned api-delivery (FIXTURE_DIR mode). This test reconfigures the seeded SSE/HTTP
 * proxies to point at that api-delivery, then runs each scenario against a fresh sdk-java client.
 *
 * <p>Gated on {@code CHAOS_RUN=1} so the default {@code ./gradlew test} does not depend on docker +
 * toxiproxy + api-delivery being on the host.
 *
 * <p>Run via {@code scripts/run-chaos.sh}, which handles the docker boot + api-delivery build +
 * teardown.
 *
 * <p>Environment knobs:
 *
 * <ul>
 *   <li>{@code CHAOS_RUN=1} required, gates the test (JUnit otherwise reports skipped).
 *   <li>{@code TOXIPROXY_URL} admin API base, default {@code http://127.0.0.1:8474}.
 *   <li>{@code CHAOS_SSE_PORT} host SSE port, default {@code 18550}.
 *   <li>{@code CHAOS_HTTP_PORT} host HTTP port, default {@code 18551}.
 *   <li>{@code CHAOS_API_DELIVERY_URL} api-delivery base URL, default {@code
 *       http://127.0.0.1:6550}.
 *   <li>{@code CHAOS_UPSTREAM_HOST} hostname toxiproxy uses, default {@code host.docker.internal}.
 *   <li>{@code CHAOS_ONLY}, {@code CHAOS_SKIP} comma scenario lists (e.g. {@code "02,05,07,09"}).
 *   <li>{@code CHAOS_POLL_MS} expectation poll interval, default 250.
 *   <li>{@code CHAOS_WALL_CLOCK_CAP_S} hard cap on per-scenario wall-clock seconds. Default 0 (no
 *       cap). Useful for fast red baselines: set to {@code 30} to bound long scenarios.
 *   <li>{@code CHAOS_FIXTURE_SDK_KEY} backend SDK key matching api-delivery's fixture key file.
 *       Default {@code test-backend-key}.
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "CHAOS_RUN", matches = "1")
final class ChaosTest {

  /**
   * Every expression leaf the rig skipped this run (e.g. {@code server_metric(...)}), as "scenario
   * exp[i]: leaf". Printed as a run-end tally by {@link #printSkippedTally()} so a skip is never
   * silent (qfg-goi1.1.6).
   */
  private static final List<String> SKIPPED_LEAVES =
      Collections.synchronizedList(new ArrayList<>());

  /**
   * Every expectation that ended NOT_APPLICABLE this run (Timeline rule 5), with its YAML reason.
   * Printed as its own run-end count so it is never mistaken for a PASS or a SKIP.
   */
  private static final List<String> NOT_APPLICABLE =
      Collections.synchronizedList(new ArrayList<>());

  @AfterAll
  static void printNotApplicableTally() {
    synchronized (NOT_APPLICABLE) {
      System.err.printf("chaos not applicable: %d%n", NOT_APPLICABLE.size());
      for (String line : NOT_APPLICABLE) System.err.println("  " + line);
    }
  }

  @AfterAll
  static void printSkippedTally() {
    synchronized (SKIPPED_LEAVES) {
      System.err.printf("chaos skipped expressions: %d%n", SKIPPED_LEAVES.size());
      if (SKIPPED_LEAVES.isEmpty()) return;
      System.err.println("  reason: " + ExpressionEvaluator.SERVER_METRIC_SKIP_REASON);
      for (String leaf : SKIPPED_LEAVES) System.err.println("  " + leaf);
    }
  }

  @TestFactory
  Collection<DynamicTest> chaosScenarios() throws Exception {
    String toxiUrl = envOr("TOXIPROXY_URL", "http://127.0.0.1:8474");
    ToxiproxyClient tp = new ToxiproxyClient(toxiUrl);
    try {
      tp.ping();
    } catch (Exception e) {
      throw new IllegalStateException(
          "toxiproxy not reachable at "
              + toxiUrl
              + ": "
              + e.getMessage()
              + " — run integration-test-data/chaos/start-chaos.sh first",
          e);
    }

    String apiUrl = envOr("CHAOS_API_DELIVERY_URL", "http://127.0.0.1:6550");
    int sseProxyPort = Integer.parseInt(envOr("CHAOS_SSE_PORT", "18550"));
    int httpProxyPort = Integer.parseInt(envOr("CHAOS_HTTP_PORT", "18551"));
    String upstreamHost = envOr("CHAOS_UPSTREAM_HOST", "host.docker.internal");
    int upstreamPort = parsePortFromUrl(apiUrl);

    tp.upsertProxy("sse", "0.0.0.0:" + sseProxyPort, upstreamHost + ":" + upstreamPort);
    tp.upsertProxy("http", "0.0.0.0:" + httpProxyPort, upstreamHost + ":" + upstreamPort);

    Set<String> only = csvSet(System.getenv("CHAOS_ONLY"));
    Set<String> skip = csvSet(System.getenv("CHAOS_SKIP"));
    long pollMs = Long.parseLong(envOr("CHAOS_POLL_MS", "250"));
    int wallClockCapS = Integer.parseInt(envOr("CHAOS_WALL_CLOCK_CAP_S", "0"));

    List<Path> files = listScenarios();
    List<DynamicTest> tests = new ArrayList<>();
    for (Path file : files) {
      String fname = file.getFileName().toString();
      String num = scenarioNumber(fname);
      if (!only.isEmpty() && !only.contains(num)) continue;
      if (skip.contains(num)) continue;

      ChaosScenario scenario = ChaosYamlLoader.load(file);
      String displayBase = fname.replaceFirst("\\.yaml$", "");
      if (scenario.tests == null) continue;
      for (ChaosScenario.Run run : scenario.tests) {
        String testName = displayBase + " / " + safeName(run.name);
        tests.add(
            DynamicTest.dynamicTest(
                testName,
                () ->
                    runScenario(
                        tp,
                        run,
                        sseProxyPort,
                        httpProxyPort,
                        Duration.ofMillis(pollMs),
                        wallClockCapS)));
      }
    }
    if (tests.isEmpty()) {
      throw new IllegalStateException(
          "no chaos scenarios matched CHAOS_ONLY="
              + System.getenv("CHAOS_ONLY")
              + " / CHAOS_SKIP="
              + System.getenv("CHAOS_SKIP"));
    }
    return tests;
  }

  private void runScenario(
      ToxiproxyClient tp,
      ChaosScenario.Run run,
      int sseProxyPort,
      int httpProxyPort,
      Duration poll,
      int wallClockCapS)
      throws Exception {
    // Reset proxy state between scenarios.
    tp.clearToxics("sse");
    tp.clearToxics("http");
    tp.setEnabled("sse", true);
    tp.setEnabled("http", true);

    try (ChaosProbe probe = new ChaosProbe()) {
      runScenario(tp, run, probe, sseProxyPort, httpProxyPort, poll, wallClockCapS);
    }
  }

  private void runScenario(
      ToxiproxyClient tp,
      ChaosScenario.Run run,
      ChaosProbe probe,
      int sseProxyPort,
      int httpProxyPort,
      Duration poll,
      int wallClockCapS)
      throws Exception {
    ExpressionEvaluator eval = new ExpressionEvaluator(probe);

    String sdkKey = envOr("CHAOS_FIXTURE_SDK_KEY", "test-backend-key");
    String httpBase = "http://127.0.0.1:" + httpProxyPort;
    String sseBase = "http://127.0.0.1:" + sseProxyPort;

    Options.Builder ob =
        Options.builder()
            .sdkKey(sdkKey)
            .apiUrls(List.of(httpBase))
            .streamUrls(List.of(sseBase))
            .disableTelemetry(true)
            .initTimeout(Duration.ofSeconds(15))
            // Compressed Layer 1 read watchdog so 02's silent stall trips well inside its window
            // (production default 90s is unchanged). It must stay above scenario 03's injected
            // 5000ms latency plus the rig's 1s heartbeat: at 5s the latency itself tripped the
            // watchdog (~9s, first SSE conn 9.0s), which 03's restart==0 / stays-connected holds
            // catch now that they are anchored (qfg-goi1.10.36). 07 and 09 drop the proxy, so
            // they detect on the closed connection, not the watchdog.
            .sseReadWatchdog(Duration.ofSeconds(10));

    // Init-failure scenarios (00-*, chaos README "Init-failure vocabulary"): the SDK's
    // onInitFailure + initTimeout come from setup, the at_ms<=0 outage is applied BEFORE the init
    // call, and the init call runs on its own thread so the tick loop can observe it pending.
    ChaosScenario.Setup setup = run.setup != null ? run.setup : new ChaosScenario.Setup();
    boolean initFailure = setup.onInitFailure != null;
    if (initFailure) {
      ob.onInitFailure(parseInitFailure(setup.onInitFailure));
      if (setup.initTimeoutMs > 0) ob.initTimeout(Duration.ofMillis(setup.initTimeoutMs));
      if (setup.catchInitFailure && !"fail".equals(setup.onInitFailure)) {
        throw new IllegalArgumentException(
            "catch_init_failure is only valid with on_init_failure: fail");
      }
    } else if (setup.initTimeoutMs > 0 || setup.catchInitFailure) {
      throw new IllegalArgumentException(
          "init_timeout_ms / catch_init_failure need on_init_failure");
    }

    // Chaos-event failures (an unknown inject shape or process action, a toxiproxy error) fail
    // the scenario: a step that silently did nothing would let the expectations run against a
    // healthy network.
    List<String> chaosErrors = Collections.synchronizedList(new ArrayList<>());
    Map<String, InjectionState> injections = new ConcurrentHashMap<>();
    List<ChaosScenario.Event> scheduled = new ArrayList<>();
    if (run.chaos != null) {
      for (ChaosScenario.Event ev : run.chaos) {
        if (initFailure && ev.atMs <= 0) {
          // Confirmed applied before the init call (Timeline rule 2).
          fireEvent(tp, ev, injections, chaosErrors);
        } else {
          scheduled.add(ev);
        }
      }
    }

    boolean throwingCallback = "throw".equals(setup.userCallback);
    // Timeline rule 2: t=0 is taken BEFORE the constructor, which blocks until the first config
    // loads since 2.0.0 (qfg-9p4i.9), so the initial fetch sits inside the window.
    long baselineMs = System.currentTimeMillis();
    Quonfig[] clientBox = new Quonfig[1];
    Thread initThread = null;
    if (initFailure) {
      probe.setInitState("pending");
      boolean keepRaised = setup.catchInitFailure;
      Options.Builder initOb = ob;
      initThread =
          new Thread(
              () -> {
                try {
                  // Bound and marked 'returned' in one step: the client object never appears
                  // to the tick loop as held while init is pending (Timeline rule 5).
                  Quonfig c = newProbedClient(initOb, probe, throwingCallback, "returned");
                  synchronized (clientBox) {
                    clientBox[0] = c;
                  }
                  c.onConfigUpdate(probe::onReadyEvent);
                } catch (QuonfigInitException e) {
                  System.err.println("init raised: " + e.getMessage());
                  Quonfig c = e.client();
                  if (c != null) {
                    synchronized (clientBox) {
                      clientBox[0] = c;
                    }
                    if (keepRaised) {
                      // The runner catches the error and keeps the object (no dead clients).
                      probe.bindClient(c, "raised");
                      c.onConfigUpdate(probe::onReadyEvent);
                    }
                  }
                  probe.setInitState("raised");
                } catch (RuntimeException e) {
                  System.err.println("init raised (no client object): " + e);
                  probe.setInitState("raised");
                }
              },
              "chaos-init");
      initThread.setDaemon(true);
      initThread.start();
    } else {
      try {
        clientBox[0] = newProbedClient(ob, probe, throwingCallback);
      } catch (RuntimeException e) {
        System.err.println("client construction failed: " + e.getMessage());
        probe.log("error", e.getMessage());
      }
    }

    // Schedule chaos events.
    List<Thread> chaosThreads = new ArrayList<>();
    for (ChaosScenario.Event ev : scheduled) {
      long fireAt = baselineMs + ev.atMs;
      Thread t =
          new Thread(
              () -> {
                long delay = fireAt - System.currentTimeMillis();
                if (delay > 0) {
                  try {
                    Thread.sleep(delay);
                  } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                }
                fireEvent(tp, ev, injections, chaosErrors);
              },
              "chaos-event-" + ev.atMs);
      t.setDaemon(true);
      t.start();
      chaosThreads.add(t);
    }

    int wallClockS = setup.wallClockSeconds > 0 ? setup.wallClockSeconds : 30;
    if (wallClockCapS > 0 && wallClockS > wallClockCapS) {
      System.err.printf(
          "scenario \"%s\" wall_clock_seconds=%d capped to %d via CHAOS_WALL_CLOCK_CAP_S%n",
          run.name, wallClockS, wallClockCapS);
      wallClockS = wallClockCapS;
    }
    long deadline = baselineMs + wallClockS * 1000L;

    List<ExpState> states = new ArrayList<>();
    if (run.expectations != null) {
      for (int i = 0; i < run.expectations.size(); i++) {
        states.add(new ExpState(i, run.expectations.get(i)));
      }
    }

    String summary = "";
    try {
      while (System.currentTimeMillis() < deadline) {
        long elapsed = System.currentTimeMillis() - baselineMs;
        boolean allTerminal = true;
        for (ExpState s : states) {
          ChaosProbe.RunnerView rv = probe.runnerView();
          ExpectationTimeline.step(
              s.tl,
              elapsed,
              rv.hasClient,
              rv.initState,
              () -> {
                ExpressionEvaluator.Result r = eval.evaluate(s.exp.assertExpr);
                s.lastReason = r.reason;
                s.skippedLeaves.addAll(r.skippedLeaves);
                // Not observable from this rig: SKIPPED (never a silent pass).
                if (r.skipped) return ExpectationTimeline.Sample.SKIPPED;
                return r.passed
                    ? ExpectationTimeline.Sample.TRUE
                    : ExpectationTimeline.Sample.FALSE;
              });
          if (!s.tl.terminal()) allTerminal = false;
        }
        if (allTerminal) break;
        Thread.sleep(poll.toMillis());
      }
      // Anything still indeterminate is a fail.
      for (ExpState s : states) {
        if (!s.tl.passed && !s.tl.skipped && !s.tl.notApplicable) {
          s.tl.failed = true;
          if (!s.tl.evaluated) s.lastReason = "never evaluated: wall clock ended before after_ms";
        }
      }
      // Snapshot before close(): a closed client reports disconnected.
      summary = summarize(probe);
    } finally {
      // Wait for any in-flight chaos threads to finish (so subsequent scenarios start clean).
      for (Thread t : chaosThreads) {
        t.interrupt();
        try {
          t.join(500);
        } catch (InterruptedException ignored) {
          Thread.currentThread().interrupt();
        }
      }
      if (initThread != null && initThread.isAlive()) {
        // A wait-mode init still blocked at the wall clock: interrupt it so it does not outlive
        // the scenario.
        initThread.interrupt();
        initThread.join(2000);
      }
      Quonfig c;
      synchronized (clientBox) {
        c = clientBox[0];
      }
      if (c != null) c.close();
    }

    int pass = 0;
    int fail = 0;
    int skipped = 0;
    int notApplicable = 0;
    List<String> failures = new ArrayList<>();
    for (ExpState s : states) {
      for (String leaf : s.skippedLeaves) {
        SKIPPED_LEAVES.add(String.format("%s exp[%d]: %s", run.name, s.idx, leaf));
      }
      if (s.tl.notApplicable) {
        // Timeline rule 5: its own status (never PASS, never SKIPPED), printed with the YAML
        // reason.
        notApplicable++;
        String line =
            String.format(
                "NOT_APPLICABLE  exp[%d] within=%dms hold=%dms: %s — when %s (%d ticks): %s",
                s.idx,
                s.exp.withinMs,
                s.exp.mustHoldForMs,
                s.exp.assertExpr,
                s.exp.notApplicable.when,
                s.tl.notApplicableTicks,
                s.exp.notApplicable.reason);
        System.err.println(line);
        NOT_APPLICABLE.add(run.name + " " + line);
      } else if (s.tl.skipped) {
        skipped++;
        System.err.printf(
            "SKIP  exp[%d] within=%dms hold=%dms: %s — %s%n",
            s.idx, s.exp.withinMs, s.exp.mustHoldForMs, s.exp.assertExpr, s.lastReason);
      } else if (s.tl.passed) {
        pass++;
        System.err.printf(
            "PASS  exp[%d] after=%dms within=%dms hold=%dms: %s  (hit at %dms, passed at %dms)%s%n",
            s.idx,
            s.exp.afterMs,
            s.exp.withinMs,
            s.exp.mustHoldForMs,
            s.exp.assertExpr,
            s.tl.hitAtMs,
            s.tl.passedAtMs,
            s.skippedLeaves.isEmpty() ? "" : " " + s.lastReason.trim());
      } else {
        fail++;
        String msg =
            String.format(
                "FAIL  exp[%d] after=%dms within=%dms hold=%dms: %s — last reason: %s",
                s.idx,
                s.exp.afterMs,
                s.exp.withinMs,
                s.exp.mustHoldForMs,
                s.exp.assertExpr,
                s.lastReason);
        System.err.println(msg);
        failures.add(msg);
      }
    }
    for (String err : chaosErrors) {
      String msg = "FAIL  chaos event: " + err;
      System.err.println(msg);
      failures.add(msg);
    }
    System.err.printf(
        "scenario summary: %d passed, %d failed, %d skipped, not applicable: %d, %d chaos-event"
            + " errors (%s)%n",
        pass, fail, skipped, notApplicable, chaosErrors.size(), summary);

    if (!failures.isEmpty()) {
      throw new AssertionError(
          String.format(
              "scenario \"%s\" — %d/%d expectations failed, %d chaos-event errors:%n%s",
              run.name, fail, states.size(), chaosErrors.size(), String.join("\n", failures)));
    }
  }

  /** End-of-scenario SDK snapshot for the log; every value read from the SDK. */
  private static String summarize(ChaosProbe probe) {
    if (!probe.hasClient()) {
      return "no client object, initState=" + probe.initState();
    }
    return String.format(
        "state=%s, restartL1=%.0f, restartL2=%.0f, callbackErrors=%.0f, sseAttempts=%.0f,"
            + " fallback=%b, lastRefreshMs=%d, alive=%b",
        probe.connectionState(),
        probe.sdkMetric("quonfig_sdk_worker_restart_total", "1"),
        probe.sdkMetric("quonfig_sdk_worker_restart_total", "2"),
        probe.sdkMetric("quonfig_sdk_callback_errors_total", null),
        probe.sdkMetric("quonfig_sse_connect_attempts_total", null),
        probe.fallbackPollerActive(),
        probe.lastSuccessfulRefreshMs(),
        probe.processStillAlive());
  }

  /** Applies one chaos step now; any failure is recorded in {@code errors} (fails the scenario). */
  private static void fireEvent(
      ToxiproxyClient tp,
      ChaosScenario.Event ev,
      Map<String, InjectionState> injections,
      List<String> errors) {
    try {
      if (ev.inject != null) {
        InjectionState st = applyInject(tp, ev.inject);
        if (ev.inject.name != null && !ev.inject.name.isEmpty()) {
          injections.put(ev.inject.name, st);
        }
        System.err.printf("[%6dms] inject %s%n", ev.atMs, describeInject(ev.inject));
      } else if (ev.clear != null && !ev.clear.isEmpty()) {
        InjectionState st = injections.remove(ev.clear);
        if (st == null) {
          throw new IllegalArgumentException("clear '" + ev.clear + "': no such active inject");
        }
        clearInject(tp, st);
        System.err.printf("[%6dms] clear %s%n", ev.atMs, ev.clear);
      } else if (ev.process != null) {
        applyProcess(tp, ev.process, errors);
        System.err.printf("[%6dms] process %s/%d%n", ev.atMs, ev.process.action, ev.process.count);
      } else {
        throw new IllegalArgumentException("chaos step has no inject, clear or process");
      }
    } catch (Exception ex) {
      String msg = String.format("[%dms] %s", ev.atMs, ex.getMessage());
      System.err.println("chaos event failed: " + msg);
      errors.add(msg);
    }
  }

  private static OnInitFailure parseInitFailure(String s) {
    switch (s) {
      case "fail":
        return OnInitFailure.FAIL;
      case "wait":
        return OnInitFailure.WAIT;
      case "continue":
        return OnInitFailure.CONTINUE;
      default:
        throw new IllegalArgumentException(
            "on_init_failure '" + s + "': want fail | wait | continue (canonical spellings)");
    }
  }

  /**
   * Wires {@code probe} into the client options (the SDK logger hook, and scenario 10's user
   * callback), constructs the client and binds the probe to it: from then on every value the probe
   * reports is read from this client (qfg-6vno.3). {@code throwingCallback} installs scenario 10's
   * user callback that throws on every config update.
   */
  static Quonfig newProbedClient(Options.Builder ob, ChaosProbe probe, boolean throwingCallback) {
    return newProbedClient(ob, probe, throwingCallback, null);
  }

  /**
   * As {@link #newProbedClient(Options.Builder, ChaosProbe, boolean)}; a non-null {@code
   * initStateAfterBind} is set in the same step as the bind (init_failure scenarios). The probe is
   * bound only after the constructor returns: no half-built client is ever exposed.
   */
  static Quonfig newProbedClient(
      Options.Builder ob, ChaosProbe probe, boolean throwingCallback, String initStateAfterBind) {
    ob =
        ob
            // Route SDK SLF4J output into the probe so log-matching expectations
            // (e.g. scenario 10's exp[3] looking for /callback|onConfigUpdate/i) can fire.
            .logger(new ProbeBridgeLogger(probe));
    if (throwingCallback) {
      // Scenario 10 — user callback throws. sdk-java's Quonfig.fireConfigUpdate catches it, logs
      // it at ERROR and counts it in callback_errors_total{callback=on_config_update}; it is not a
      // worker restart (contract Test 5, qfg-6vno.28). processStillAlive watches for a real thread
      // death.
      ob =
          ob.onConfigUpdate(
              () -> {
                throw new RuntimeException("simulated user-callback panic for chaos scenario 10");
              });
    }
    Quonfig client = new Quonfig(ob.build());
    if (initStateAfterBind != null) {
      probe.bindClient(client, initStateAfterBind);
    } else {
      probe.bindClient(client);
    }
    return client;
  }

  // ---- chaos injection translation ----

  static InjectionState applyInject(ToxiproxyClient tp, ChaosScenario.Inject inj) throws Exception {
    String name = (inj.name == null || inj.name.isEmpty()) ? "anon" : inj.name;
    if (inj.sseSilentStallAfterMs != null) {
      Map<String, Object> attrs = new LinkedHashMap<>();
      attrs.put("timeout", inj.sseSilentStallAfterMs);
      tp.addToxic("sse", name, "timeout", "downstream", attrs);
      return new InjectionState("sse", name, Collections.emptyList());
    }
    if (inj.sseLatencyMs != null) {
      Map<String, Object> attrs = new LinkedHashMap<>();
      attrs.put("latency", inj.sseLatencyMs);
      tp.addToxic("sse", name, "latency", "downstream", attrs);
      return new InjectionState("sse", name, Collections.emptyList());
    }
    if (inj.sseBandwidthKbps != null) {
      Map<String, Object> attrs = new LinkedHashMap<>();
      attrs.put("rate", inj.sseBandwidthKbps);
      tp.addToxic("sse", name, "bandwidth", "downstream", attrs);
      return new InjectionState("sse", name, Collections.emptyList());
    }
    if (inj.sseDownMs != null) {
      tp.setEnabled("sse", false);
      return new InjectionState(null, null, List.of("sse"));
    }
    if (inj.bothDownMs != null) {
      tp.setEnabled("sse", false);
      tp.setEnabled("http", false);
      return new InjectionState(null, null, List.of("sse", "http"));
    }
    if (inj.sseHalfOpenAfterBytes != null) {
      // Toxiproxy is TCP-only and can't truly model "server returns 200 then
      // closes after N bytes" — the limit_data toxic this used to call only
      // trips on the NEXT upstream byte, which for SSE is the 30s heartbeat,
      // outside the typical within_ms=15s window. The closest TCP-only analog
      // is to disable the proxy: existing SSE connections drop, new attempts
      // are refused. Leave it disabled until the matching `clear` step so the
      // SDK's reconnect attempts fail visibly (sdk-ruby's ld-eventsource only
      // fires on_error on ECONNREFUSED, not on clean FIN). qfg-47c2.29.
      tp.setEnabled("sse", false);
      return new InjectionState(null, null, List.of("sse"));
    }
    if (inj.sseHttpStatus != null) {
      // Toxiproxy is TCP-only and cannot return an HTTP status. Fail rather than run the
      // scenario against a healthy stream (qfg-6vno.3).
      throw new IllegalArgumentException(
          "inject sse_http_status=" + inj.sseHttpStatus + ": not supported by the TCP-only rig");
    }
    if (inj.proxy != null && !inj.proxy.isEmpty() && inj.toxic != null) {
      String type = String.valueOf(inj.toxic.get("type"));
      Object rawAttrs = inj.toxic.get("attributes");
      Map<String, Object> attrs =
          rawAttrs instanceof Map ? new LinkedHashMap<>((Map) rawAttrs) : new LinkedHashMap<>();
      tp.addToxic(inj.proxy, name, type, "downstream", attrs);
      return new InjectionState(inj.proxy, name, Collections.emptyList());
    }
    throw new IllegalArgumentException("inject: unknown shape (no recognized key) — " + name);
  }

  private static void clearInject(ToxiproxyClient tp, InjectionState st) throws Exception {
    if (st == null) return;
    if (st.toxic != null && st.proxy != null) {
      tp.removeToxic(st.proxy, st.toxic);
    }
    for (String p : st.enable) {
      tp.setEnabled(p, true);
    }
  }

  static void applyProcess(ToxiproxyClient tp, ChaosScenario.Process p, List<String> errors) {
    if ("kill_sse_proxy".equals(p.action)) {
      int count = Math.max(1, p.count);
      long interval = p.intervalMs > 0 ? p.intervalMs : 1000L;
      Thread t =
          new Thread(
              () -> {
                try {
                  for (int i = 0; i < count; i++) {
                    tp.setEnabled("sse", false);
                    Thread.sleep(200);
                    tp.setEnabled("sse", true);
                    if (i < count - 1) Thread.sleep(Math.max(0, interval - 200));
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } catch (Exception e) {
                  errors.add("process kill_sse_proxy: " + e.getMessage());
                }
              },
              "chaos-kill-sse");
      t.setDaemon(true);
      t.start();
    } else {
      throw new IllegalArgumentException("process: unknown action '" + p.action + "'");
    }
  }

  // ---- helpers ----

  private static String describeInject(ChaosScenario.Inject inj) {
    if (inj.sseSilentStallAfterMs != null)
      return "sse_silent_stall_after_ms=" + inj.sseSilentStallAfterMs;
    if (inj.sseLatencyMs != null) return "sse_latency_ms=" + inj.sseLatencyMs;
    if (inj.sseBandwidthKbps != null) return "sse_bandwidth_kbps=" + inj.sseBandwidthKbps;
    if (inj.sseDownMs != null) return "sse_down_ms=" + inj.sseDownMs;
    if (inj.bothDownMs != null) return "both_down_ms=" + inj.bothDownMs;
    if (inj.sseHalfOpenAfterBytes != null)
      return "sse_half_open_after_bytes=" + inj.sseHalfOpenAfterBytes;
    if (inj.sseHttpStatus != null) return "sse_http_status=" + inj.sseHttpStatus;
    return "?";
  }

  private static String envOr(String key, String def) {
    String v = System.getenv(key);
    return v == null || v.isEmpty() ? def : v;
  }

  private static Set<String> csvSet(String s) {
    if (s == null || s.isEmpty()) return Collections.emptySet();
    return Arrays.stream(s.split(","))
        .map(String::trim)
        .filter(x -> !x.isEmpty())
        .collect(Collectors.toCollection(HashSet::new));
  }

  private static int parsePortFromUrl(String url) {
    int colon = url.lastIndexOf(':');
    if (colon < 0) throw new IllegalArgumentException("no port in URL " + url);
    String rest = url.substring(colon + 1);
    int slash = rest.indexOf('/');
    if (slash >= 0) rest = rest.substring(0, slash);
    return Integer.parseInt(rest);
  }

  private static String scenarioNumber(String filename) {
    int dash = filename.indexOf('-');
    return dash > 0 ? filename.substring(0, dash) : filename;
  }

  private static String safeName(String s) {
    if (s == null) return "";
    return s.replace(' ', '_').replace('/', '_').replace('(', '_').replace(')', '_');
  }

  private static List<Path> listScenarios() throws IOException {
    Path dir = scenariosDir();
    List<Path> out = new ArrayList<>();
    try (Stream<Path> s = Files.list(dir)) {
      s.filter(p -> p.toString().endsWith(".yaml")).sorted().forEach(out::add);
    }
    return out;
  }

  private static Path scenariosDir() {
    String userDir = System.getProperty("user.dir");
    Path candidate =
        Paths.get(userDir, "..", "integration-test-data", "chaos", "scenarios").normalize();
    if (Files.isDirectory(candidate)) return candidate;
    Path alt = Paths.get(userDir, "integration-test-data", "chaos", "scenarios").normalize();
    if (Files.isDirectory(alt)) return alt;
    throw new IllegalStateException(
        "chaos scenarios directory not found relative to "
            + userDir
            + " — expected at ../integration-test-data/chaos/scenarios or integration-test-data/chaos/scenarios");
  }

  // ---- internal state types ----

  private static final class InjectionState {
    final String proxy;
    final String toxic;
    final List<String> enable;

    InjectionState(String proxy, String toxic, List<String> enable) {
      this.proxy = proxy;
      this.toxic = toxic;
      this.enable = enable;
    }
  }

  private static final class ExpState {
    final int idx;
    final ChaosScenario.Expectation exp;
    final ExpectationTimeline.State tl;
    final Set<String> skippedLeaves = new LinkedHashSet<>();
    String lastReason = "";

    ExpState(int idx, ChaosScenario.Expectation exp) {
      this.idx = idx;
      this.exp = exp;
      this.tl = new ExpectationTimeline.State(exp);
    }
  }

  /**
   * SLF4J bridge that forwards every SDK log call into {@link ChaosProbe#log}, so log-matching
   * scenario expectations (e.g. scenario 10 looking for {@code /callback|onConfigUpdate/i}) can
   * observe what the SDK actually wrote. Formats SLF4J's {@code {}} placeholders by hand
   * (qfg-srj8); the SDK is the only writer so {@link org.slf4j.helpers.MessageFormatter} is fine
   * but pulling it in would mean a runtime dep on slf4j-impl in this test path — string-join keeps
   * the bridge self-contained.
   */
  static final class ProbeBridgeLogger extends org.slf4j.helpers.AbstractLogger {

    private final ChaosProbe probe;

    ProbeBridgeLogger(ChaosProbe probe) {
      this.probe = probe;
    }

    @Override
    protected String getFullyQualifiedCallerName() {
      return ProbeBridgeLogger.class.getName();
    }

    @Override
    protected void handleNormalizedLoggingCall(
        org.slf4j.event.Level level,
        org.slf4j.Marker marker,
        String messagePattern,
        Object[] arguments,
        Throwable throwable) {
      String msg = org.slf4j.helpers.MessageFormatter.basicArrayFormat(messagePattern, arguments);
      if (throwable != null) {
        msg = msg + " | " + throwable;
      }
      probe.log(level.name().toLowerCase(), msg);
    }

    @Override
    public boolean isTraceEnabled() {
      return true;
    }

    @Override
    public boolean isTraceEnabled(org.slf4j.Marker marker) {
      return true;
    }

    @Override
    public boolean isDebugEnabled() {
      return true;
    }

    @Override
    public boolean isDebugEnabled(org.slf4j.Marker marker) {
      return true;
    }

    @Override
    public boolean isInfoEnabled() {
      return true;
    }

    @Override
    public boolean isInfoEnabled(org.slf4j.Marker marker) {
      return true;
    }

    @Override
    public boolean isWarnEnabled() {
      return true;
    }

    @Override
    public boolean isWarnEnabled(org.slf4j.Marker marker) {
      return true;
    }

    @Override
    public boolean isErrorEnabled() {
      return true;
    }

    @Override
    public boolean isErrorEnabled(org.slf4j.Marker marker) {
      return true;
    }
  }
}
