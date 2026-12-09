package com.quonfig.sdk.bench;

import com.quonfig.sdk.Options;
import com.quonfig.sdk.Quonfig;
import com.quonfig.sdk.Version;
import com.quonfig.sdk.corpus.ItdLocator;
import com.quonfig.sdk.corpus.TelemetrySink;
import com.quonfig.sdk.eval.ContextSet;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.helpers.NOPLogger;
import org.yaml.snakeyaml.Yaml;

/**
 * sdk-java's runner for the canonical benchmark workload in integration-test-data {@code bench/}
 * (rules: {@code bench/README.md}; bead qfg-hcu43.5). A person runs it; it is not a test and not a
 * CI gate:
 *
 * <pre>
 *   ./gradlew :core:bench                          # JSON lines on stdout
 *   ./gradlew :core:bench -PbenchOut=/tmp/b.jsonl  # JSON lines to a file
 * </pre>
 *
 * <p>Loads {@code bench/workspace} through the public datadir option, reads through the public
 * typed getters ({@code getBool} / {@code getString}), and reports one JSON line per scenario x
 * case x telemetry ({@code off}, {@code default}) x context mode ({@code per_call}, {@code reused},
 * or {@code none}). Telemetry {@code default} is the SDK's own HTTP sender pointed at a local sink
 * with the dummy SDK key; the run fails if the sink receives no POST. Bytes per op are exact
 * ({@code com.sun.management.ThreadMXBean#getThreadAllocatedBytes}, the calling thread only, so the
 * telemetry thread's own allocations are not in the number). Object counts are not available on the
 * JVM without an agent, so {@code allocs_per_op} is null.
 *
 * <p>{@code miss} reads with {@code getBool(key, false)}: sdk-java's typed getters report "not
 * found" by returning the default, without throwing.
 */
public final class BenchRunner {
  private static final String SDK_KEY = "123-production-bench-SDK";
  private static final long WARMUP_NS = 2_000_000_000L; // >= 1 s; longer for C2 to settle
  private static final long WARMUP_MIN_OPS = 10_000;
  private static final long RUN_NS = 1_000_000_000L;
  private static final int RUNS = 5;

  private static long blackhole;

  private BenchRunner() {}

  public static void main(String[] args) throws Exception {
    PrintStream out = System.out;
    for (int i = 0; i < args.length; i++) {
      if ("--out".equals(args[i]) && i + 1 < args.length) {
        out = new PrintStream(Files.newOutputStream(Paths.get(args[++i])), true, "UTF-8");
      }
    }
    Path bench = ItdLocator.require("bench/scenarios.yaml").resolve("bench");
    Map<String, Object> doc;
    try (InputStream in = Files.newInputStream(bench.resolve("scenarios.yaml"))) {
      doc = new Yaml().load(in);
    }
    int scenariosVersion = ((Number) doc.get("version")).intValue();
    String workspace = bench.resolve((String) doc.get("workspace")).toString();
    String environment = (String) doc.get("environment");
    Meta meta = new Meta(scenariosVersion);
    System.err.println("bench: " + bench + " (" + meta.sdkVersion + ", " + meta.runtime + ")");

    try (TelemetrySink sink = new TelemetrySink()) {
      for (Object so : (List<?>) doc.get("scenarios")) {
        Map<?, ?> scenario = (Map<?, ?>) so;
        for (String telemetry : new String[] {"off", "default"}) {
          runScenario(scenario, telemetry, workspace, environment, sink, meta, out);
        }
      }
    }
    System.err.println("bench: done (blackhole " + blackhole + ")");
    if (out != System.out) out.close();
  }

  @SuppressWarnings("unchecked")
  private static void runScenario(
      Map<?, ?> scenario,
      String telemetry,
      String workspace,
      String environment,
      TelemetrySink sink,
      Meta meta,
      PrintStream out)
      throws Exception {
    String id = (String) scenario.get("id");
    String key = (String) scenario.get("key");
    String getter = (String) scenario.get("getter");
    Object globalTemplate = scenario.get("global_context");

    Options.Builder b =
        Options.builder()
            .datadir(workspace)
            .environment(environment)
            .enableQuonfigUserContext(false)
            .dataDirAutoReload(false)
            .logger(NOPLogger.NOP_LOGGER)
            // No QUONFIG_* variable from the shell reaches the client.
            .envLookup(
                k ->
                    k.startsWith("QUONFIG_")
                        ? Optional.empty()
                        : Optional.ofNullable(System.getenv(k)));
    if ("off".equals(telemetry)) {
      b.disableTelemetry(true);
    } else {
      b.sdkKey(SDK_KEY).telemetryUrl(sink.url());
    }
    if (globalTemplate != null) {
      b.globalContext(contextSet((Map<String, Object>) globalTemplate));
    }

    try (Quonfig client = new Quonfig(b.build())) {
      List<Map<?, ?>> cases = (List<Map<?, ?>>) scenario.get("cases");
      boolean expectsMissing = false;
      for (Map<?, ?> c : cases) {
        if (((Map<?, ?>) c.get("expected")).containsKey("found")) expectsMissing = true;
      }
      final Boolean boolDefault = expectsMissing ? Boolean.FALSE : null;

      // Correctness first: every case once (log-level c: 200 times), before any warmup.
      for (Map<?, ?> c : cases) {
        Map<String, Object> ctxTemplate = (Map<String, Object>) c.get("context");
        Map<?, ?> expected = (Map<?, ?>) c.get("expected");
        ContextSet ctx = ctxTemplate == null ? null : contextSet(ctxTemplate);
        int times = expected.containsKey("one_of") ? 200 : 1;
        for (int i = 0; i < times; i++) {
          Object got = read(client, key, getter, boolDefault, ctx);
          check(id, (String) c.get("id"), expected, got);
        }
      }
      if ("default".equals(telemetry)) {
        // Prove the SDK's own HTTP sender is running before measuring. A scenario whose reads
        // produce no telemetry record (miss: a missing key read with no context) gives the flush
        // nothing to send; sdk-java then posts nothing, so for it the check is that this run's
        // sink has received a POST from an earlier client built the same way.
        long before = sink.posts();
        client.flush();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (sink.posts() <= before && System.nanoTime() < deadline) Thread.sleep(20);
        if (sink.posts() == 0) {
          throw new IllegalStateException(
              id + ": the telemetry sink received no POST; telemetry=default would be mislabeled");
        }
        if (sink.posts() <= before) {
          System.err.println(
              "bench: "
                  + id
                  + ": the flush sent no POST (nothing to report); the sink has "
                  + sink.posts()
                  + " POSTs from earlier telemetry=default clients");
        }
      }

      for (Map<?, ?> c : cases) {
        String caseId = (String) c.get("id");
        Map<String, Object> ctxTemplate = (Map<String, Object>) c.get("context");
        if (ctxTemplate == null) {
          emit(
              out,
              meta,
              id,
              caseId,
              telemetry,
              "none",
              measure(() -> read(client, key, getter, boolDefault, null)));
        } else {
          emit(
              out,
              meta,
              id,
              caseId,
              telemetry,
              "per_call",
              measure(() -> read(client, key, getter, boolDefault, contextSet(copy(ctxTemplate)))));
          ContextSet reused = contextSet(copy(ctxTemplate));
          emit(
              out,
              meta,
              id,
              caseId,
              telemetry,
              "reused",
              measure(() -> read(client, key, getter, boolDefault, reused)));
        }
      }
    }
  }

  /**
   * The public typed getter the scenario names. A boolean read of a key the scenario expects to be
   * missing ({@code found: false}, the {@code miss} scenario) passes a default of false, the way an
   * application reads an optional key; every other read passes no default.
   */
  private static Object read(
      Quonfig client, String key, String getter, Boolean boolDefault, ContextSet ctx) {
    if ("bool".equals(getter)) {
      return ctx == null ? client.getBool(key, boolDefault) : client.getBool(key, boolDefault, ctx);
    }
    if ("string".equals(getter)) {
      return ctx == null ? client.getString(key, null) : client.getString(key, null, ctx);
    }
    throw new IllegalArgumentException("unknown getter " + getter);
  }

  private static void check(String scenario, String caseId, Map<?, ?> expected, Object got) {
    boolean ok;
    if (expected.containsKey("value")) {
      ok = expected.get("value").equals(got);
    } else if (expected.containsKey("one_of")) {
      ok = ((List<?>) expected.get("one_of")).contains(got);
    } else {
      // found: false. getBool(key, false) on a missing key returns the default.
      ok = Boolean.FALSE.equals(expected.get("found")) && Boolean.FALSE.equals(got);
    }
    if (!ok) {
      throw new IllegalStateException(
          scenario + "/" + caseId + ": got " + got + ", expected " + expected);
    }
  }

  // ---------------------------------------------------------------------------
  // Contexts: a fresh native nested map per op in per_call mode, then the SDK's ContextSet
  // ---------------------------------------------------------------------------

  /** A fresh nested map with the template's literal values (YAML ints stay integers). */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> copy(Map<String, Object> template) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : template.entrySet()) {
      Object v = e.getValue();
      if (v instanceof Map) v = copy((Map<String, Object>) v);
      else if (v instanceof Integer) v = ((Integer) v).longValue();
      out.put(e.getKey(), v);
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static ContextSet contextSet(Map<String, Object> contexts) {
    ContextSet cs = new ContextSet();
    for (Map.Entry<String, Object> e : contexts.entrySet()) {
      cs.withNamedContext(e.getKey(), (Map<String, Object>) e.getValue());
    }
    return cs;
  }

  // ---------------------------------------------------------------------------
  // Measurement
  // ---------------------------------------------------------------------------

  private static final class Measurement {
    final double nsPerOp;
    final double bytesPerOp;

    Measurement(double nsPerOp, double bytesPerOp) {
      this.nsPerOp = nsPerOp;
      this.bytesPerOp = bytesPerOp;
    }
  }

  private static Measurement measure(Supplier<Object> op) {
    com.sun.management.ThreadMXBean mx =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long tid = Thread.currentThread().getId();

    // Warmup: at least WARMUP_NS and WARMUP_MIN_OPS.
    long ops = 0;
    long start = System.nanoTime();
    while (ops < WARMUP_MIN_OPS || System.nanoTime() - start < WARMUP_NS) {
      for (int i = 0; i < 1000; i++) consume(op.get());
      ops += 1000;
    }
    double warmNsPerOp = (double) (System.nanoTime() - start) / ops;
    long batch = Math.max(1000, (long) (RUN_NS / Math.max(warmNsPerOp, 1.0) * 1.1));

    double[] ns = new double[RUNS];
    double[] bytes = new double[RUNS];
    for (int r = 0; r < RUNS; r++) {
      long n = 0;
      long b0 = mx.getThreadAllocatedBytes(tid);
      long t0 = System.nanoTime();
      long elapsed;
      do {
        for (long i = 0; i < batch; i++) consume(op.get());
        n += batch;
        elapsed = System.nanoTime() - t0;
      } while (elapsed < RUN_NS);
      long b1 = mx.getThreadAllocatedBytes(tid);
      ns[r] = (double) elapsed / n;
      bytes[r] = (double) (b1 - b0) / n;
    }
    return new Measurement(median(ns), median(bytes));
  }

  private static void consume(Object o) {
    blackhole += o == null ? 1 : o.hashCode();
  }

  private static double median(double[] xs) {
    double[] s = xs.clone();
    Arrays.sort(s);
    return s[s.length / 2];
  }

  // ---------------------------------------------------------------------------
  // Output (bench/README.md "Output")
  // ---------------------------------------------------------------------------

  private static final class Meta {
    final int scenariosVersion;
    final String sdkVersion;
    final String runtime;
    final String cpu;

    Meta(int scenariosVersion) {
      this.scenariosVersion = scenariosVersion;
      this.sdkVersion = sdkVersion();
      this.runtime =
          System.getProperty("java.vm.name").startsWith("OpenJDK")
              ? "OpenJDK " + System.getProperty("java.version")
              : System.getProperty("java.vm.name") + " " + System.getProperty("java.version");
      this.cpu = cpu();
    }
  }

  private static void emit(
      PrintStream out,
      Meta meta,
      String scenario,
      String caseId,
      String telemetry,
      String mode,
      Measurement m) {
    StringBuilder b = new StringBuilder("{");
    b.append("\"scenario\":").append(q(scenario));
    b.append(",\"case\":").append(q(caseId));
    b.append(",\"telemetry\":").append(q(telemetry));
    b.append(",\"context_mode\":").append(q(mode));
    b.append(",\"ns_per_op\":").append(Math.round(m.nsPerOp * 10) / 10.0);
    b.append(",\"allocs_per_op\":null");
    b.append(",\"bytes_per_op\":").append(Math.round(m.bytesPerOp));
    b.append(",\"alloc_method\":\"exact\"");
    b.append(",\"sdk\":\"sdk-java\"");
    b.append(",\"sdk_version\":").append(q(meta.sdkVersion));
    b.append(",\"runtime\":").append(q(meta.runtime));
    b.append(",\"cpu\":").append(q(meta.cpu));
    b.append(",\"date\":").append(q(Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()));
    b.append(",\"scenarios_version\":").append(meta.scenariosVersion);
    b.append("}");
    out.println(b);
    out.flush();
  }

  private static String q(String s) {
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  /** The released version, or {@code <version>+<short sha>} when HEAD is not that release tag. */
  private static String sdkVersion() {
    String v = Version.get();
    String tagged = git("describe", "--tags", "--exact-match", "HEAD");
    if (tagged != null && tagged.equals("v" + v)) return v;
    String sha = git("rev-parse", "--short", "HEAD");
    return sha == null ? v : v + "+" + sha;
  }

  private static String cpu() {
    String arch = System.getProperty("os.arch");
    if ("aarch64".equals(arch)) arch = "arm64";
    if ("amd64".equals(arch)) arch = "x86_64";
    String model = run("sysctl", "-n", "machdep.cpu.brand_string");
    if (model == null) {
      try {
        for (String line : Files.readAllLines(Paths.get("/proc/cpuinfo"))) {
          if (line.startsWith("model name")) {
            model = line.substring(line.indexOf(':') + 1).trim();
            break;
          }
        }
      } catch (IOException ignored) {
        // not Linux
      }
    }
    return (model == null ? "unknown" : model) + " " + arch;
  }

  private static String git(String... args) {
    List<String> cmd = new ArrayList<>();
    cmd.add("git");
    cmd.addAll(Arrays.asList(args));
    return run(cmd.toArray(new String[0]));
  }

  private static String run(String... cmd) {
    try {
      Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
      String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      return p.waitFor() == 0 && !s.isEmpty() ? s : null;
    } catch (IOException e) {
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }
}
