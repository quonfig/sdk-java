package com.quonfig.sdk.telemetry;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quonfig.sdk.eval.ContextSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Differential test for the example-context fast key (qfg-hcu43.5): the same pushes, with the fast
 * grouped key on and off, must flush byte-identical payloads, and the fast path must have turned
 * away enough already-recorded contexts to be exercising anything.
 */
class ExampleContextFastKeyDifferentialTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static Map<String, Object> props(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  /** A context drawn from shapes that cover every branch of the grouped key. */
  private static ContextSet context(Random r, ContextSet global) {
    ContextSet c = new ContextSet();
    switch (r.nextInt(12)) {
      case 0: // one keyed context, low cardinality: mostly repeats
        c.withNamedContext("user", props("key", "u" + r.nextInt(20), "plan", "pro"));
        break;
      case 1: // two keyed contexts, names in either order
        if (r.nextBoolean()) {
          c.withNamedContext("user", props("key", "u" + r.nextInt(10)));
          c.withNamedContext("team", props("key", "t" + r.nextInt(3)));
        } else {
          c.withNamedContext("team", props("key", "t" + r.nextInt(3)));
          c.withNamedContext("user", props("key", "u" + r.nextInt(10)));
        }
        break;
      case 2: // the same id in two contexts (TreeSet keeps one)
        c.withNamedContext("user", props("key", "same"));
        c.withNamedContext("device", props("key", "same", "os", "ios"));
        break;
      case 3: // non-string ids
        c.withNamedContext("user", props("key", (long) r.nextInt(5)));
        c.withNamedContext("org", props("key", r.nextInt(3) + 0.5d));
        break;
      case 4: // trackingId only, and a null key falling back to trackingId
        c.withNamedContext("anon", props("trackingId", "trk-" + r.nextInt(5)));
        c.withNamedContext("user", props("key", null, "trackingId", "trk-u"));
        break;
      case 5: // empty and missing ids: no key at all
        c.withNamedContext("user", props("key", ""));
        c.withNamedContext("device", props("os", "android"));
        break;
      case 6: // high cardinality: every push is new
        c.withNamedContext("user", props("key", "hc-" + r.nextLong()));
        break;
      case 7: // five ids: grows the sort array past its first size
        for (int i = 0; i < 5; i++) c.withNamedContext("c" + i, props("key", "k" + r.nextInt(4)));
        break;
      case 8: // the global context merged under a per-call one, as the client builds per call
        c.withNamedContext("user", props("key", "lu" + r.nextInt(8)));
        return merged(global, c);
      case 9: // a per-call context that replaces the global one of the same name
        c.withNamedContext("app", props("key", "override"));
        return merged(global, c);
      case 10: // ids with the separator and unicode
        c.withNamedContext("user", props("key", "a|b"));
        c.withNamedContext("team", props("key", "é" + r.nextInt(2)));
        break;
      default: // no contexts
        break;
    }
    return c;
  }

  /** The client's per-call merge: base's named contexts, then overlay's, each copied. */
  private static ContextSet merged(ContextSet base, ContextSet overlay) {
    ContextSet out = new ContextSet();
    for (Map.Entry<String, Map<String, Object>> e : base.data().entrySet()) {
      out.withNamedContext(e.getKey(), e.getValue());
    }
    for (Map.Entry<String, Map<String, Object>> e : overlay.data().entrySet()) {
      out.withNamedContext(e.getKey(), e.getValue());
    }
    return out;
  }

  private static List<byte[]> run(boolean fast, long seed, ExampleContextCollector[] out)
      throws Exception {
    AtomicLong now = new AtomicLong(1_700_000_000_000L);
    // A small window and a small cap, so the run re-records expired keys and hits the cap.
    ExampleContextCollector c =
        new ExampleContextCollector(ContextUploadMode.PERIODIC_EXAMPLE, 150, 30_000, now::get);
    c.fastKey = fast;
    ContextSet global = new ContextSet().withNamedContext("app", props("key", "api", "v", 2));
    Random r = new Random(seed);
    List<byte[]> flushed = new ArrayList<>();
    for (int i = 0; i < 20_000; i++) {
      c.push(context(r, global));
      now.addAndGet(r.nextInt(50));
      if (i % 997 == 996) {
        Map<String, Object> event = c.drain();
        flushed.add(event == null ? new byte[0] : JSON.writeValueAsBytes(event));
      }
    }
    Map<String, Object> last = c.drain();
    flushed.add(last == null ? new byte[0] : JSON.writeValueAsBytes(last));
    out[0] = c;
    return flushed;
  }

  @Test
  void fastAndSlowKeysFlushByteIdenticalPayloads() throws Exception {
    for (long seed : new long[] {1L, 42L, 20261209L}) {
      ExampleContextCollector[] fast = new ExampleContextCollector[1];
      ExampleContextCollector[] slow = new ExampleContextCollector[1];
      List<byte[]> a = run(true, seed, fast);
      List<byte[]> b = run(false, seed, slow);
      assertEquals(b.size(), a.size());
      int nonEmpty = 0;
      for (int i = 0; i < a.size(); i++) {
        assertArrayEquals(b.get(i), a.get(i), "seed " + seed + " window " + i);
        if (a.get(i).length > 0) nonEmpty++;
      }
      assertTrue(nonEmpty >= 15, "too few non-empty windows to compare: " + nonEmpty);
      System.out.println(
          "seed "
              + seed
              + ": fast path turned away "
              + fast[0].fastKeySkipped
              + " of 20000 pushes");
      assertEquals(0, slow[0].fastKeySkipped);
      // Of 20,000 pushes most are repeats inside the window: the fast path must have turned a
      // large share of them away, or this test is not exercising it.
      assertTrue(
          fast[0].fastKeySkipped >= 10_000,
          "fast path skipped only " + fast[0].fastKeySkipped + " pushes");
    }
  }

  @Test
  void groupedKeyMatchesTheTreeSetKey() {
    Random r = new Random(7);
    ContextSet global = new ContextSet().withNamedContext("app", props("key", "api"));
    Map<String, Integer> seen = new HashMap<>();
    for (int i = 0; i < 50_000; i++) {
      ContextSet c = context(r, global);
      String want = ExampleContextCollector.groupedKeyTreeSet(c);
      assertEquals(want, ExampleContextCollector.groupedKey(c));
      seen.merge(
          want.isEmpty() ? "<empty>" : want.contains("|") ? "<multi>" : "<one>", 1, Integer::sum);
    }
    assertTrue(seen.getOrDefault("<empty>", 0) > 1000, seen.toString());
    assertTrue(seen.getOrDefault("<one>", 0) > 1000, seen.toString());
    assertTrue(seen.getOrDefault("<multi>", 0) > 1000, seen.toString());
  }
}
