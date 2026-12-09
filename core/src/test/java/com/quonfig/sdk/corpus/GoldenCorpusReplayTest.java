package com.quonfig.sdk.corpus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quonfig.sdk.BoundQuonfig;
import com.quonfig.sdk.Options;
import com.quonfig.sdk.Quonfig;
import com.quonfig.sdk.eval.ContextSet;
import com.quonfig.sdk.eval.Resolver;
import com.quonfig.sdk.exceptions.QuonfigCoercionException;
import com.quonfig.sdk.exceptions.QuonfigDecryptionException;
import com.quonfig.sdk.exceptions.QuonfigEnvVarNotSetException;
import com.quonfig.sdk.exceptions.QuonfigKeyNotFoundException;
import com.quonfig.sdk.exceptions.QuonfigTypeMismatchException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

/**
 * Replays integration-test-data {@code corpus/golden-v1} (README there) through sdk-java's public
 * client and pins the SHA-256 of sdk-java's own canonical output stream (qfg-hcu43.5).
 *
 * <p>The pin was produced on unmodified code (sdk-java 2.5.0, main de6bd87). A change that alters
 * any output of any read changes the hash and fails this test; that is the guard for read-path
 * performance work. The expected outputs in the corpus are sdk-go's answers: where sdk-java differs
 * from them is written to a report (never a failure, nothing skipped) at {@code
 * core/build/reports/golden-v1/sdk-java-vs-reference.txt}, and reported on bead qfg-gqdob.
 *
 * <p>Output stream: one line per case, the case id then each read's canonical JSON in header read
 * order, tab-separated, {@code \n}-terminated. A read with {@code expected_one_of} (a weighted
 * value with no hash property, random per evaluation) is written as the literal {@code one_of}
 * after checking that the output is a member, so the hash does not depend on the draw; a non-member
 * is written as itself.
 *
 * <p>Set {@code GOLDEN_V1_DUMP=/path/file} to write the full output stream to a file for diffing.
 */
class GoldenCorpusReplayTest {

  /** SHA-256 of sdk-java's canonical output stream on unmodified 2.5.0 (main de6bd87). */
  static final String PINNED_SHA256 =
      "9ef13e0865e9994d9765b6f527ef7317ff7b041f09ed92e0a358736f371dbecd";

  private static final String CORPUS = "corpus/golden-v1";
  private static final String SDK_KEY = "123-production-golden-SDK";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int RANDOM_RETRIES = 64;

  @Test
  void replayMatchesOwnPin() throws Exception {
    Path corpus = ItdLocator.require(CORPUS + "/cases.jsonl.gz").resolve(CORPUS);
    Result r = replay(corpus);

    Path reportDir = Paths.get("core", "build", "reports", "golden-v1");
    if (!Files.isDirectory(Paths.get("core")))
      reportDir = Paths.get("build", "reports", "golden-v1");
    Files.createDirectories(reportDir);
    Path report = reportDir.resolve("sdk-java-vs-reference.txt");
    Files.writeString(report, r.report(), StandardCharsets.UTF_8);

    String dump = System.getenv("GOLDEN_V1_DUMP");
    if (dump != null && !dump.isEmpty()) {
      Files.writeString(Paths.get(dump), r.stream, StandardCharsets.UTF_8);
    }

    System.out.println(
        "golden-v1: "
            + r.cases
            + " cases, "
            + r.reads
            + " reads; "
            + r.diffs.size()
            + " reads differ from the reference (report: "
            + report.toAbsolutePath()
            + "); telemetry POSTs "
            + r.posts
            + "; sha256 "
            + r.sha256);

    assertEquals(r.headerCases, r.cases, "corpus header case count");
    assertTrue(
        r.posts > 0,
        "the telemetry sink received no POST: the replay did not run with telemetry on");
    assertEquals(
        PINNED_SHA256,
        r.sha256,
        "sdk-java's golden-v1 output changed. If the change is intended (a behaviour change, not a"
            + " performance change), it needs sign-off; diff with GOLDEN_V1_DUMP against a run on"
            + " the parent commit.");
  }

  // ---------------------------------------------------------------------------
  // Replay
  // ---------------------------------------------------------------------------

  static final class Diff {
    final String id;
    final String key;
    final String read;
    final String got;
    final String expected;
    final String shape;
    final String doc;

    Diff(
        String id,
        String key,
        String read,
        String got,
        String expected,
        String shape,
        String[] docInfo) {
      this.doc = docInfo == null ? "no such key" : docInfo[0] + "/" + docInfo[1];
      this.id = id;
      this.key = key;
      this.read = read;
      this.got = got;
      this.expected = expected;
      this.shape = shape;
    }
  }

  static final class Result {
    int headerCases;
    int cases;
    int reads;
    long posts;
    String sha256;
    String stream;
    final List<Diff> diffs = new ArrayList<>();

    String report() {
      StringBuilder b = new StringBuilder();
      b.append("sdk-java vs golden-v1 reference (expected outputs are sdk-go v2.2.1's)\n");
      b.append("reads: ").append(reads).append(", differing: ").append(diffs.size()).append("\n\n");
      Map<String, List<Diff>> byShape = new TreeMap<>();
      for (Diff d : diffs) byShape.computeIfAbsent(d.shape, k -> new ArrayList<>()).add(d);
      b.append("## By shape\n\n");
      for (Map.Entry<String, List<Diff>> e : byShape.entrySet()) {
        b.append(e.getValue().size()).append("  ").append(e.getKey()).append('\n');
        Map<String, Integer> perRead = new TreeMap<>();
        for (Diff d : e.getValue()) perRead.merge(d.read, 1, Integer::sum);
        b.append("      per read: ").append(perRead).append('\n');
        int n = 0;
        for (Diff d : e.getValue()) {
          if (n++ == 3) break;
          b.append("      e.g. ")
              .append(d.id)
              .append(" ")
              .append(d.read)
              .append(" key=")
              .append(d.key)
              .append(" (")
              .append(d.doc)
              .append("): got ")
              .append(d.got)
              .append(" expected ")
              .append(d.expected)
              .append('\n');
        }
      }
      b.append("\n## Every differing read\n\n");
      for (Diff d : diffs) {
        b.append(d.id)
            .append('\t')
            .append(d.key)
            .append('\t')
            .append(d.read)
            .append("\tgot ")
            .append(d.got)
            .append("\texpected ")
            .append(d.expected)
            .append('\n');
      }
      return b.toString();
    }
  }

  static Result replay(Path corpus) throws Exception {
    Result res = new Result();
    Map<String, String[]> docs = documentIndex(corpus.resolve("workspace"));
    StringBuilder stream = new StringBuilder(8 << 20);

    try (BufferedReader in =
            new BufferedReader(
                new InputStreamReader(
                    new GZIPInputStream(Files.newInputStream(corpus.resolve("cases.jsonl.gz"))),
                    StandardCharsets.UTF_8));
        TelemetrySink sink = new TelemetrySink()) {
      JsonNode header = JSON.readTree(in.readLine());
      res.headerCases = header.get("cases").asInt();
      String workspace = corpus.resolve(header.get("workspace").asText()).toString();
      String environment = header.get("environment").asText();
      List<String[]> reads = new ArrayList<>();
      for (JsonNode rd : header.get("reads")) {
        reads.add(new String[] {rd.get("function").asText(), rd.path("type").asText(null)});
      }
      Resolver.EnvLookup env = envLookup(header);

      Map<String, Quonfig> clients = new LinkedHashMap<>();
      try {
        String line;
        while ((line = in.readLine()) != null) {
          JsonNode c = JSON.readTree(line);
          String id = c.get("id").asText();
          String key = c.get("key").asText();
          JsonNode ctxs = c.get("contexts");
          JsonNode global = ctxs.get("global");
          String globalKey = global == null ? "<absent>" : global.toString();
          Quonfig client = clients.get(globalKey);
          if (client == null) {
            Options.Builder b =
                Options.builder()
                    .datadir(workspace)
                    .environment(environment)
                    .envLookup(env)
                    .enableQuonfigUserContext(false)
                    .dataDirAutoReload(false)
                    .logger(NOPLogger.NOP_LOGGER)
                    .sdkKey(SDK_KEY)
                    .telemetryUrl(sink.url());
            if (global != null) b.globalContext(contextSet(global));
            client = new Quonfig(b.build());
            clients.put(globalKey, client);
          }
          JsonNode block = ctxs.get("block");
          JsonNode local = ctxs.get("local");
          Reader reader =
              block == null
                  ? new ClientReader(client, local == null ? null : contextSet(local))
                  : new BoundReader(
                      client.withContext(contextSet(block)),
                      local == null ? null : contextSet(local));

          JsonNode caseReads = c.get("reads");
          if (caseReads.size() != reads.size()) {
            throw new IllegalStateException(id + ": read count differs from the header");
          }
          stream.append(id);
          for (int i = 0; i < reads.size(); i++) {
            String[] rd = reads.get(i);
            JsonNode exp = caseReads.get(i);
            if (!rd[0].equals(exp.get("function").asText())) {
              throw new IllegalStateException(id + ": read " + i + " is out of header order");
            }
            String got = doRead(reader, key, rd[0], rd[1]);
            res.reads++;
            String out = got;
            JsonNode gotNode = JSON.readTree(got);
            String readName = rd[1] == null ? rd[0] : rd[0] + " " + rd[1];
            if (exp.has("expected_one_of")) {
              boolean member = false;
              for (JsonNode e : exp.get("expected_one_of")) {
                if (e.equals(gotNode)) member = true;
              }
              if (member) {
                out = "one_of";
              } else {
                res.diffs.add(
                    new Diff(
                        id,
                        key,
                        readName,
                        got,
                        "one of " + exp.get("expected_one_of"),
                        shape(readName, docs.get(key), kindOneOf(exp.get("expected_one_of")), got),
                        docs.get(key)));
              }
            } else {
              JsonNode e = exp.get("expected");
              if (!e.equals(gotNode)) {
                res.diffs.add(
                    new Diff(
                        id,
                        key,
                        readName,
                        got,
                        e.toString(),
                        shape(readName, docs.get(key), kind(e), got),
                        docs.get(key)));
              }
            }
            stream.append('\t').append(out);
          }
          stream.append('\n');
          res.cases++;
        }
      } finally {
        // Closing flushes telemetry through the SDK's own HTTP sender.
        for (Quonfig q : clients.values()) q.close();
      }
      res.posts = sink.posts();
    }
    res.stream = stream.toString();
    res.sha256 =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(res.stream.getBytes(StandardCharsets.UTF_8)));
    return res;
  }

  /** Header env_vars, header unset_env_vars unset, every QUONFIG_* variable cleared. */
  private static Resolver.EnvLookup envLookup(JsonNode header) {
    Map<String, String> set = new HashMap<>();
    Iterator<Map.Entry<String, JsonNode>> it = header.get("env_vars").fields();
    while (it.hasNext()) {
      Map.Entry<String, JsonNode> e = it.next();
      set.put(e.getKey(), e.getValue().asText());
    }
    Set<String> unset = new HashSet<>();
    for (JsonNode n : header.get("unset_env_vars")) unset.add(n.asText());
    return key -> {
      if (set.containsKey(key)) return Optional.of(set.get(key));
      if (unset.contains(key) || key.startsWith("QUONFIG_")) return Optional.empty();
      return Optional.ofNullable(System.getenv(key));
    };
  }

  // ---------------------------------------------------------------------------
  // Contexts (README "Context values")
  // ---------------------------------------------------------------------------

  static ContextSet contextSet(JsonNode tier) {
    ContextSet cs = new ContextSet();
    Iterator<Map.Entry<String, JsonNode>> it = tier.fields();
    while (it.hasNext()) {
      Map.Entry<String, JsonNode> e = it.next();
      Map<String, Object> values = new LinkedHashMap<>();
      Iterator<Map.Entry<String, JsonNode>> f = e.getValue().fields();
      while (f.hasNext()) {
        Map.Entry<String, JsonNode> p = f.next();
        values.put(p.getKey(), value(p.getValue()));
      }
      cs.withNamedContext(e.getKey(), values);
    }
    return cs;
  }

  private static Object value(JsonNode n) {
    if (n.isNull()) return null;
    if (n.isTextual()) return n.asText();
    if (n.isBoolean()) return n.asBoolean();
    if (n.isIntegralNumber()) return n.asLong();
    if (n.isNumber()) return n.asDouble();
    if (n.isArray()) {
      List<Object> out = new ArrayList<>();
      for (JsonNode x : n) out.add(value(x));
      return out;
    }
    throw new IllegalArgumentException("context value has no corpus form: " + n);
  }

  // ---------------------------------------------------------------------------
  // Reads (README "Reads"; getters as tests/eval/get.yaml's generated Java tests use them)
  // ---------------------------------------------------------------------------

  interface Reader {
    Object typed(String type, String key);

    Object orThrow(String type, String key);

    boolean enabled(String key);
  }

  static final class ClientReader implements Reader {
    private final Quonfig c;
    private final ContextSet local;

    ClientReader(Quonfig c, ContextSet local) {
      this.c = c;
      this.local = local;
    }

    @Override
    public Object typed(String type, String key) {
      if (local == null) {
        switch (type) {
          case "STRING":
            return c.getString(key, null);
          case "INT":
            return c.getLong(key, null);
          case "BOOLEAN":
            return c.getBool(key, null);
          case "DOUBLE":
            return c.getDouble(key, null);
          case "STRING_LIST":
            return c.getStringList(key, null);
          case "DURATION":
            return c.getDuration(key, null);
          case "JSON":
            return c.getJson(key, null);
          default:
            throw new IllegalArgumentException(type);
        }
      }
      switch (type) {
        case "STRING":
          return c.getString(key, null, local);
        case "INT":
          return c.getLong(key, null, local);
        case "BOOLEAN":
          return c.getBool(key, null, local);
        case "DOUBLE":
          return c.getDouble(key, null, local);
        case "STRING_LIST":
          return c.getStringList(key, null, local);
        case "DURATION":
          return c.getDuration(key, null, local);
        case "JSON":
          return c.getJson(key, null, local);
        default:
          throw new IllegalArgumentException(type);
      }
    }

    @Override
    public Object orThrow(String type, String key) {
      if (local == null) {
        switch (type) {
          case "STRING":
            return c.getStringOrThrow(key);
          case "INT":
            return c.getLongOrThrow(key);
          case "BOOLEAN":
            return c.getBoolOrThrow(key);
          case "DOUBLE":
            return c.getDoubleOrThrow(key);
          case "STRING_LIST":
            return c.getStringListOrThrow(key);
          case "DURATION":
            return c.getDurationOrThrow(key);
          case "JSON":
            return c.getJsonOrThrow(key);
          default:
            throw new IllegalArgumentException(type);
        }
      }
      switch (type) {
        case "STRING":
          return c.getStringOrThrow(key, local);
        case "INT":
          return c.getLongOrThrow(key, local);
        case "BOOLEAN":
          return c.getBoolOrThrow(key, local);
        case "DOUBLE":
          return c.getDoubleOrThrow(key, local);
        case "STRING_LIST":
          return c.getStringListOrThrow(key, local);
        case "DURATION":
          return c.getDurationOrThrow(key, local);
        case "JSON":
          return c.getJsonOrThrow(key, local);
        default:
          throw new IllegalArgumentException(type);
      }
    }

    @Override
    public boolean enabled(String key) {
      // Quonfig has only featureIsOn(key, ctx); an absent tier is passed as null.
      return c.featureIsOn(key, local);
    }
  }

  static final class BoundReader implements Reader {
    private final BoundQuonfig b;
    private final ContextSet local;

    BoundReader(BoundQuonfig b, ContextSet local) {
      this.b = b;
      this.local = local;
    }

    @Override
    public Object typed(String type, String key) {
      if (local == null) {
        switch (type) {
          case "STRING":
            return b.getString(key, null);
          case "INT":
            return b.getLong(key, null);
          case "BOOLEAN":
            return b.getBool(key, null);
          case "DOUBLE":
            return b.getDouble(key, null);
          case "STRING_LIST":
            return b.getStringList(key, null);
          case "DURATION":
            return b.getDuration(key, null);
          case "JSON":
            return b.getJson(key, null);
          default:
            throw new IllegalArgumentException(type);
        }
      }
      switch (type) {
        case "STRING":
          return b.getString(key, null, local);
        case "INT":
          return b.getLong(key, null, local);
        case "BOOLEAN":
          return b.getBool(key, null, local);
        case "DOUBLE":
          return b.getDouble(key, null, local);
        case "STRING_LIST":
          return b.getStringList(key, null, local);
        case "DURATION":
          return b.getDuration(key, null, local);
        case "JSON":
          return b.getJson(key, null, local);
        default:
          throw new IllegalArgumentException(type);
      }
    }

    @Override
    public Object orThrow(String type, String key) {
      if (local == null) {
        switch (type) {
          case "STRING":
            return b.getStringOrThrow(key);
          case "INT":
            return b.getLongOrThrow(key);
          case "BOOLEAN":
            return b.getBoolOrThrow(key);
          case "DOUBLE":
            return b.getDoubleOrThrow(key);
          case "STRING_LIST":
            return b.getStringListOrThrow(key);
          case "DURATION":
            return b.getDurationOrThrow(key);
          case "JSON":
            return b.getJsonOrThrow(key);
          default:
            throw new IllegalArgumentException(type);
        }
      }
      switch (type) {
        case "STRING":
          return b.getStringOrThrow(key, local);
        case "INT":
          return b.getLongOrThrow(key, local);
        case "BOOLEAN":
          return b.getBoolOrThrow(key, local);
        case "DOUBLE":
          return b.getDoubleOrThrow(key, local);
        case "STRING_LIST":
          return b.getStringListOrThrow(key, local);
        case "DURATION":
          return b.getDurationOrThrow(key, local);
        case "JSON":
          return b.getJsonOrThrow(key, local);
        default:
          throw new IllegalArgumentException(type);
      }
    }

    @Override
    public boolean enabled(String key) {
      if (local == null) return b.featureIsOn(key);
      // BoundQuonfig has no featureIsOn(key, ctx). Same call the generated tests make for a bound
      // client with a per-call context (integration-test-data generators/src/targets/java.ts).
      return Boolean.TRUE.equals(b.getBool(key, Boolean.FALSE, local));
    }
  }

  static String doRead(Reader r, String key, String function, String type) {
    if ("enabled".equals(function)) return Canonical.enabled(r.enabled(key));
    Object v;
    try {
      v = r.typed(type, key);
    } catch (RuntimeException e) {
      return Canonical.notFound("typed_getter_threw:" + e.getClass().getSimpleName());
    }
    if (v != null) return Canonical.found(format(type, v));
    // The typed getter returned null without saying why: take the class from the public raising
    // form of the same read (README "Typed reads"). A weighted value with no hash property is
    // random per evaluation, so the raising form can draw a variant that has a value; draw again
    // until it raises. A deterministic read that returns a value here is reported as is.
    for (int i = 0; i < RANDOM_RETRIES; i++) {
      try {
        r.orThrow(type, key);
      } catch (RuntimeException e) {
        return Canonical.notFound(errorClass(e));
      }
    }
    return Canonical.notFound("null_but_or_throw_returned_a_value");
  }

  static String errorClass(RuntimeException e) {
    if (e instanceof QuonfigCoercionException) return "unable_to_coerce_env_var";
    if (e instanceof QuonfigKeyNotFoundException) return "missing_default";
    if (e instanceof QuonfigEnvVarNotSetException) return "missing_env_var";
    if (e instanceof QuonfigDecryptionException) return "unable_to_decrypt";
    if (e instanceof QuonfigTypeMismatchException) return "type_mismatch";
    return "exception:" + e.getClass().getName();
  }

  private static String format(String type, Object v) {
    switch (type) {
      case "STRING":
        return Canonical.str((String) v);
      case "INT":
        return Long.toString((Long) v);
      case "BOOLEAN":
        return v.toString();
      case "DOUBLE":
        return Canonical.dbl((Double) v);
      case "STRING_LIST":
        return Canonical.stringList((List<?>) v);
      case "DURATION":
        Duration d = (Duration) v;
        if (d.getNano() % 1_000_000 != 0) {
          throw new IllegalStateException("duration " + d + " is not whole milliseconds");
        }
        return Long.toString(d.toMillis());
      case "JSON":
        return Canonical.json(v);
      default:
        throw new IllegalArgumentException(type);
    }
  }

  // ---------------------------------------------------------------------------
  // Report helpers: group differing reads by shape
  // ---------------------------------------------------------------------------

  /** key -> {type, valueType} from the workspace documents, for grouping the report. */
  private static Map<String, String[]> documentIndex(Path workspace) throws IOException {
    Map<String, String[]> out = new HashMap<>();
    for (String dir : new String[] {"configs", "feature-flags", "log-levels", "segments"}) {
      Path d = workspace.resolve(dir);
      if (!Files.isDirectory(d)) continue;
      try (Stream<Path> files = Files.list(d)) {
        for (Path f : (Iterable<Path>) files::iterator) {
          if (!f.toString().endsWith(".json")) continue;
          JsonNode doc = JSON.readTree(f.toFile());
          out.put(
              doc.path("key").asText(),
              new String[] {doc.path("type").asText(), doc.path("valueType").asText()});
        }
      }
    }
    return out;
  }

  private static String kind(JsonNode out) {
    if (out.has("error")) return out.get("error").asText();
    if (out.has("found")) return "found";
    return "value " + out.get("value").asText();
  }

  private static String kindOneOf(JsonNode set) {
    Set<String> kinds = new java.util.TreeSet<>();
    for (JsonNode e : set) kinds.add(kind(e));
    return "one_of{" + String.join(",", kinds) + "}";
  }

  /**
   * The shape a difference is grouped under: what changed (expected class or kind to sdk-java's),
   * and whether the getter's type is the document's declared valueType. The read and the document
   * are in each example line.
   */
  private static String shape(String read, String[] doc, String expectedKind, String got) {
    String gotKind;
    try {
      gotKind = kind(JSON.readTree(got));
    } catch (IOException e) {
      gotKind = got;
    }
    String change =
        expectedKind.equals(gotKind)
            ? expectedKind + ", different value"
            : expectedKind + " -> " + gotKind;
    String typeRel;
    if (doc == null) {
      typeRel = "key does not exist";
    } else if (read.equals("enabled")) {
      typeRel = "enabled";
    } else {
      String getter = read.substring(read.indexOf(' ') + 1);
      boolean same = getter.equals(GETTER_FOR_VALUE_TYPE.get(doc[1]));
      typeRel = same ? "getter type == document valueType" : "getter type != document valueType";
    }
    return change + " (" + typeRel + ")";
  }

  private static final Map<String, String> GETTER_FOR_VALUE_TYPE =
      Map.of(
          "string", "STRING",
          "log_level", "STRING",
          "int", "INT",
          "bool", "BOOLEAN",
          "double", "DOUBLE",
          "string_list", "STRING_LIST",
          "duration", "DURATION",
          "json", "JSON");
}
