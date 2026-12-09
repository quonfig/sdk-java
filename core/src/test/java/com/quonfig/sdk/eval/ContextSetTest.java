package com.quonfig.sdk.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextSetTest {

  @Test
  void dottedLookup_findsKeyInNamedContext() {
    Map<String, Object> userData = new LinkedHashMap<>();
    userData.put("email", "a@b.com");
    userData.put("age", 42);
    ContextSet ctx = new ContextSet().withNamedContext("user", userData);

    ContextSet.Lookup result = ctx.getContextValue("user.email");
    assertTrue(result.exists());
    assertEquals("a@b.com", result.value());

    ContextSet.Lookup ageResult = ctx.getContextValue("user.age");
    assertTrue(ageResult.exists());
    assertEquals(42, ageResult.value());
  }

  @Test
  void dottedLookup_missingContextReturnsNotExists() {
    ContextSet ctx = new ContextSet();
    ContextSet.Lookup result = ctx.getContextValue("user.email");
    assertFalse(result.exists());
  }

  @Test
  void dottedLookup_missingKeyInExistingContext() {
    ContextSet ctx = new ContextSet().withNamedContext("user", Map.of("email", "a@b.com"));
    ContextSet.Lookup result = ctx.getContextValue("user.unknown");
    assertFalse(result.exists());
  }

  @Test
  void noDot_returnsNotExists() {
    ContextSet ctx = new ContextSet().withNamedContext("user", Map.of("email", "a"));
    assertFalse(ctx.getContextValue("nodotted").exists());
  }

  @Test
  void presentNullValue_existsButNullValue() {
    Map<String, Object> userData = new LinkedHashMap<>();
    userData.put("email", null);
    ContextSet ctx = new ContextSet().withNamedContext("user", userData);
    ContextSet.Lookup result = ctx.getContextValue("user.email");
    // Java map containsKey vs get distinguishes "key set to null" from "missing".
    // The eval semantics treat null as absent for IS_PRESENT but the lookup itself
    // can report the key as set; what matters is `value()` is null.
    assertTrue(result.exists(), "key was set in the map");
    assertEquals(null, result.value());
  }

  @Test
  void magicCurrentTime_returnsMillisAndExists() {
    ContextSet ctx = new ContextSet();
    long before = System.currentTimeMillis();
    ContextSet.Lookup r = ctx.getContextValue("quonfig.current-time");
    long after = System.currentTimeMillis();
    assertTrue(r.exists());
    assertNotNull(r.value());
    long v = ((Number) r.value()).longValue();
    assertTrue(v >= before && v <= after, "current-time must be wall-clock millis");
  }

  @Test
  void magicCurrentTime_aliasesAlsoWork() {
    ContextSet ctx = new ContextSet();
    assertTrue(ctx.getContextValue("prefab.current-time").exists());
    assertTrue(ctx.getContextValue("reforge.current-time").exists());
  }

  // ---- layered view (qfg-hcu43.5) ----

  /** The merge the client did before the layered view: copy base's contexts, then overlay's. */
  private static ContextSet copyingMerge(ContextSet base, ContextSet overlay) {
    ContextSet out = new ContextSet();
    for (Map.Entry<String, Map<String, Object>> e : base.data().entrySet()) {
      out.withNamedContext(e.getKey(), e.getValue());
    }
    for (Map.Entry<String, Map<String, Object>> e : overlay.data().entrySet()) {
      out.withNamedContext(e.getKey(), e.getValue());
    }
    return out;
  }

  private static ContextSet global() {
    return new ContextSet()
        .withNamedContext("app", Map.of("key", "api"))
        .withNamedContext("user", Map.of("key", "g-user", "plan", "pro"))
        .withNamedContext("team", Map.of("key", "t1"));
  }

  private static ContextSet bound() {
    return new ContextSet()
        .withNamedContext("device", Map.of("os", "ios"))
        .withNamedContext("team", Map.of("key", "t2"));
  }

  private static ContextSet perCall() {
    return new ContextSet()
        .withNamedContext("user", Map.of("key", "c-user"))
        .withNamedContext("request", Map.of("path", "/x"));
  }

  @Test
  void layered_namedContextReplacesWholeContextOfSameName() {
    ContextSet v = ContextSet.layered(global(), perCall());
    assertEquals("c-user", v.getContextValue("user.key").value());
    // global user.plan is gone: the per-call user replaced the whole global user
    assertFalse(v.getContextValue("user.plan").exists());
    assertEquals("api", v.getContextValue("app.key").value());
    assertEquals("/x", v.getContextValue("request.path").value());
    assertFalse(v.getContextValue("missing.x").exists());
  }

  @Test
  void layered_orderGlobalBoundPerCall_matchesCopyingMerge() {
    ContextSet v = ContextSet.layered(global(), ContextSet.layered(bound(), perCall()));
    ContextSet old = copyingMerge(global(), copyingMerge(bound(), perCall()));
    List<String> props =
        List.of("app.key", "user.key", "user.plan", "team.key", "device.os", "request.path", "x.y");
    for (String p : props) {
      assertEquals(old.getContextValue(p).exists(), v.getContextValue(p).exists(), p);
      assertEquals(old.getContextValue(p).value(), v.getContextValue(p).value(), p);
    }
    assertEquals("t2", v.getContextValue("team.key").value());
    // data(): same names, same order, same values as the copying merge
    assertEquals(new ArrayList<>(old.data().keySet()), new ArrayList<>(v.data().keySet()));
    assertEquals(old.data(), v.data());
  }

  @Test
  void layered_nullSideReturnsOtherSide() {
    ContextSet g = global();
    assertSame(g, ContextSet.layered(g, null));
    assertSame(g, ContextSet.layered(null, g));
  }

  @Test
  void layered_withNamedContextWritesTheViewNotTheLayers() {
    ContextSet g = global();
    ContextSet c = perCall();
    ContextSet v = ContextSet.layered(g, c).withNamedContext("extra", Map.of("k", 1));
    assertEquals(1, v.getContextValue("extra.k").value());
    assertFalse(g.data().containsKey("extra"));
    assertFalse(c.data().containsKey("extra"));
  }

  @Test
  void layered_nullNamedContextStillThrowsLikeTheCopyingMerge() {
    ContextSet bad = new ContextSet();
    bad.data().put("user", null);
    assertThrows(NullPointerException.class, () -> copyingMerge(global(), bad));
    assertThrows(NullPointerException.class, () -> ContextSet.layered(global(), bad));
    assertThrows(NullPointerException.class, () -> ContextSet.layered(bad, global()));
  }
}
