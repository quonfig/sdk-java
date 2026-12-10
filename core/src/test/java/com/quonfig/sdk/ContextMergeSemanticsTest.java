package com.quonfig.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.quonfig.sdk.eval.ContextSet;
import com.quonfig.sdk.eval.Murmur3WeightedValueResolver;
import com.quonfig.sdk.eval.WeightedValueResolver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * When a global or bound context is present, the client evaluates against a private merged copy of
 * the global, bound and per-call contexts. Two consequences callers can see, pinned here so a read
 * path optimisation cannot change them (qfg-hcu43.5 review):
 *
 * <ul>
 *   <li>a custom {@link WeightedValueResolver} that writes to the context it is handed changes only
 *       that copy, never the global context or the caller's own ContextSet;
 *   <li>lookups use the copy's (LinkedHashMap) key rules, not those of a Map the caller put
 *       straight into {@link ContextSet#data()}.
 * </ul>
 */
class ContextMergeSemanticsTest {
  @TempDir Path ws;

  private static String crit(String prop, String op, String vtype, String val) {
    return "{\"propertyName\":\""
        + prop
        + "\",\"operator\":\""
        + op
        + "\",\"valueToMatch\":{\"type\":\""
        + vtype
        + "\",\"value\":"
        + val
        + "}}";
  }

  private static String rule(String critJson, String valueJson) {
    return "{\"criteria\":[" + critJson + "],\"value\":" + valueJson + "}";
  }

  private static final String ALWAYS = "{\"operator\":\"ALWAYS_TRUE\"}";

  private void write(String dir, String key, String type, String valueType, String... rules)
      throws Exception {
    Files.writeString(
        ws.resolve(dir).resolve(key + ".json"),
        "{\"id\":\"id-"
            + key
            + "\",\"key\":\""
            + key
            + "\",\"type\":\""
            + type
            + "\",\"valueType\":\""
            + valueType
            + "\",\"default\":{\"rules\":["
            + String.join(",", rules)
            + "]},\"environments\":[]}");
  }

  private void workspace() throws Exception {
    Files.writeString(
        ws.resolve("quonfig.json"), "{\"workspace\":\"t\",\"environments\":[\"production\"]}");
    for (String d : List.of("configs", "feature-flags", "segments", "log-levels")) {
      Files.createDirectories(ws.resolve(d));
    }
    write(
        "feature-flags",
        "f.ops",
        "feature_flag",
        "string",
        rule(
            crit("user.email", "PROP_ENDS_WITH_ONE_OF", "string_list", "[\"@x.com\"]"),
            "{\"type\":\"string\",\"value\":\"ends\"}"),
        rule(
            crit("app.version", "PROP_SEMVER_GREATER_THAN", "string", "\"1.2.3\""),
            "{\"type\":\"string\",\"value\":\"semver\"}"),
        rule(ALWAYS, "{\"type\":\"string\",\"value\":\"default\"}"));
    String wjson =
        "{\"type\":\"weighted_values\",\"value\":{\"weightedValues\":["
            + "{\"weight\":50,\"value\":{\"type\":\"json\",\"value\":{\"b\":\"x\"}}},"
            + "{\"weight\":50,\"value\":{\"type\":\"json\",\"value\":{\"b\":\"y\"}}}],"
            + "\"hashByPropertyName\":\"user.key\"}}";
    write("configs", "w.json", "config", "json", rule(ALWAYS, wjson));
  }

  private Quonfig client(ContextSet global, WeightedValueResolver wvr) {
    Options.Builder b =
        Options.builder()
            .datadir(ws.toString())
            .environment("production")
            .enableQuonfigUserContext(false)
            .globalContext(global);
    if (wvr != null) b.weightedValueResolver(wvr);
    return new Quonfig(b.build());
  }

  @Test
  void customResolverWritesStayInThePrivateCopy() throws Exception {
    workspace();
    ContextSet global = new ContextSet().withNamedContext("user", Map.of("key", "gk", "plan", "x"));
    WeightedValueResolver mutating =
        (k, v, ctx) -> {
          Map<String, Object> u = ctx.data().get("user");
          if (u != null) u.put("touched", true);
          Map<String, Object> d = ctx.data().get("device");
          if (d != null) d.put("touched", true);
          return new Murmur3WeightedValueResolver().resolve(k, v, ctx);
        };
    try (Quonfig q = client(global, mutating)) {
      ContextSet perCall =
          new ContextSet().withNamedContext("user", new LinkedHashMap<>(Map.of("key", "pc")));
      q.getJson("w.json", null, perCall);
      ContextSet device = new ContextSet().withNamedContext("device", Map.of("key", "d1"));
      q.getJson("w.json", null, device);
      ContextSet bound = new ContextSet().withNamedContext("team", Map.of("key", "t1"));
      q.withContext(bound).getJson("w.json", null, device);

      assertEquals(Map.of("user", Map.of("key", "gk", "plan", "x")), global.data());
      assertEquals(Map.of("user", Map.of("key", "pc")), perCall.data());
      assertEquals(Map.of("device", Map.of("key", "d1")), device.data());
      assertEquals(Map.of("team", Map.of("key", "t1")), bound.data());
    }
  }

  @Test
  void lookupsUseTheCopyNotTheCallersMapRules() throws Exception {
    workspace();
    ContextSet global = new ContextSet().withNamedContext("app", Map.of("version", "1.3.0"));
    ContextSet ci = new ContextSet();
    TreeMap<String, Object> tm = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    tm.put("EMAIL", "a@x.com");
    tm.put("key", "ci");
    ci.data().put("user", tm);
    try (Quonfig q = client(global, null)) {
      // The merged copy is a LinkedHashMap: "email" does not find "EMAIL", so rule 0 misses.
      assertEquals("semver", q.getString("f.ops", "d", ci));
      assertEquals("semver", q.withContext(ci).getString("f.ops", "d"));
    }
  }
}
