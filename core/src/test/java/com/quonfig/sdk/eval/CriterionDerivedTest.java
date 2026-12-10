package com.quonfig.sdk.eval;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link Criterion} derives its match data once, when built (qfg-hcu43.5). Every operator must give
 * the same answer with the derived data as with the per-call computation it replaced.
 */
class CriterionDerivedTest {

  private static final List<String> OPERATORS =
      List.of(
          Operators.NOT_SET,
          Operators.ALWAYS_TRUE,
          Operators.PROP_IS_ONE_OF,
          Operators.PROP_IS_NOT_ONE_OF,
          Operators.PROP_STARTS_WITH_ONE_OF,
          Operators.PROP_DOES_NOT_START_WITH_ONE_OF,
          Operators.PROP_ENDS_WITH_ONE_OF,
          Operators.PROP_DOES_NOT_END_WITH_ONE_OF,
          Operators.PROP_CONTAINS_ONE_OF,
          Operators.PROP_DOES_NOT_CONTAIN_ONE_OF,
          Operators.PROP_MATCHES,
          Operators.PROP_DOES_NOT_MATCH,
          Operators.HIERARCHICAL_MATCH,
          Operators.IN_INT_RANGE,
          Operators.PROP_GREATER_THAN,
          Operators.PROP_GREATER_THAN_OR_EQUAL,
          Operators.PROP_LESS_THAN,
          Operators.PROP_LESS_THAN_OR_EQUAL,
          Operators.PROP_BEFORE,
          Operators.PROP_AFTER,
          Operators.PROP_SEMVER_LESS_THAN,
          Operators.PROP_SEMVER_EQUAL,
          Operators.PROP_SEMVER_GREATER_THAN,
          Operators.IN_SEG,
          Operators.NOT_IN_SEG,
          Operators.IS_PRESENT,
          Operators.IS_NOT_PRESENT,
          "SOMETHING_ELSE");

  private static List<Value> matchValues() {
    Map<String, Object> range = new LinkedHashMap<>();
    range.put("start", 10L);
    range.put("end", "20");
    List<Value> out = new ArrayList<>();
    out.add(null);
    out.add(new Value(ValueType.STRING_LIST, Arrays.asList("a", "bc", "1", "2.5", "true")));
    out.add(new Value(ValueType.STRING_LIST, Arrays.asList(1L, 2.0d, null, true)));
    out.add(new Value(ValueType.STRING_LIST, List.of()));
    out.add(new Value(ValueType.STRING, "^a.*c$"));
    out.add(new Value(ValueType.STRING, "(["));
    out.add(new Value(ValueType.STRING, "1.2.3"));
    out.add(new Value(ValueType.STRING, "2026-01-01T00:00:00Z"));
    out.add(new Value(ValueType.STRING, "1767225600000"));
    out.add(new Value(ValueType.STRING, "seg.key"));
    out.add(new Value(ValueType.STRING, "not a date"));
    out.add(new Value(ValueType.INT, 15L));
    out.add(new Value(ValueType.DOUBLE, 15.5d));
    out.add(new Value(ValueType.DOUBLE, new BigDecimal("15.0")));
    out.add(new Value(ValueType.JSON, range));
    out.add(new Value(ValueType.JSON, Map.of()));
    out.add(new Value(ValueType.BOOL, true));
    out.add(new Value(ValueType.STRING, null));
    return out;
  }

  private static final List<Object> CONTEXT_VALUES =
      Arrays.asList(
          null,
          "a",
          "abc",
          "bc",
          "xbcx",
          "1.2.3",
          "1.2.4",
          "1.2.3-beta",
          "2025-06-01T00:00:00Z",
          "2027-06-01T00:00:00Z",
          "15",
          "nope",
          15L,
          15.5d,
          10,
          20L,
          1767225600000L,
          true,
          List.of("a", "zz"),
          List.of(1L, 2L));

  @Test
  void derivedAndPerCallAgreeForEveryOperator() {
    SegmentResolver segs =
        key ->
            "seg.key".equals(key)
                ? SegmentResolver.Result.found(true)
                : SegmentResolver.Result.notFound();
    int compared = 0;
    for (String op : OPERATORS) {
      for (Value mv : matchValues()) {
        Criterion derived = new Criterion("user.prop", op, mv);
        Criterion perCall = new Criterion("user.prop", op, mv, false);
        assertSame(Criterion.NOT_DERIVED, perCall.matchData);
        for (Object cv : CONTEXT_VALUES) {
          for (boolean exists : new boolean[] {true, false}) {
            for (SegmentResolver sr : new SegmentResolver[] {segs, null}) {
              boolean want = Operators.evaluateCriterion(cv, exists, perCall, sr);
              boolean got = Operators.evaluateCriterion(cv, exists, derived, sr);
              assertEquals(want, got, op + " match=" + mv + " ctx=" + cv + " exists=" + exists);
              compared++;
            }
          }
        }
      }
    }
    assertEquals(OPERATORS.size() * 18 * CONTEXT_VALUES.size() * 4, compared);
  }

  @Test
  void invalidRegexBuildsAndEvaluatesFalse() {
    Value bad = new Value(ValueType.STRING, "([");
    Criterion matches = assertDoesNotThrow(() -> new Criterion("u.p", Operators.PROP_MATCHES, bad));
    Criterion doesNot =
        assertDoesNotThrow(() -> new Criterion("u.p", Operators.PROP_DOES_NOT_MATCH, bad));
    assertSame(Criterion.INVALID_PATTERN, matches.matchData);
    assertFalse(Operators.evaluateCriterion("anything", true, matches, null));
    assertFalse(Operators.evaluateCriterion("anything", true, doesNot, null));
  }

  @Test
  void propertyNameIsSplitOnce() {
    Criterion c = new Criterion("user.address.city", Operators.IS_PRESENT, null);
    assertEquals("user", c.contextName);
    assertEquals("address.city", c.contextKey);
    Criterion bare = new Criterion("plan", Operators.IS_PRESENT, null);
    assertEquals("", bare.contextName);
    assertEquals("plan", bare.contextKey);
  }
}
