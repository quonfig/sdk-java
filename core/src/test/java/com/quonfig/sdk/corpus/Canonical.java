package com.quonfig.sdk.corpus;

import com.fasterxml.jackson.core.io.NumberOutput;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The canonical output form of integration-test-data {@code corpus/golden-v1/README.md} ("Canonical
 * output"), written the way the reference generator's {@code canonical.go} writes it so the strings
 * compare byte for byte.
 */
final class Canonical {
  private Canonical() {}

  private static final double MAX_EXACT = 9007199254740992.0; // 2^53

  static String found(String value) {
    return "{\"found\":true,\"value\":" + value + "}";
  }

  static String notFound(String errorClass) {
    return "{\"found\":false,\"error\":\"" + errorClass + "\"}";
  }

  static String enabled(boolean on) {
    return "{\"value\":" + on + "}";
  }

  /**
   * ECMAScript {@code Number::toString} layout of the shortest round-trip digits, with {@code .0}
   * appended when that form has neither '.' nor 'e'. Uses Jackson's Schubfach writer for the
   * shortest digits because {@code Double.toString} is not shortest before JDK 19 and CI runs 17.
   */
  static String dbl(double f) {
    if (Double.isNaN(f) || Double.isInfinite(f)) {
      throw new IllegalArgumentException("non-finite double " + f + " has no canonical form");
    }
    if (f == 0) return (1 / f < 0) ? "-0.0" : "0.0";
    String sign = "";
    if (f < 0) {
      sign = "-";
      f = -f;
    }
    BigDecimal bd = new BigDecimal(NumberOutput.toString(f, true)).stripTrailingZeros();
    String digits = bd.unscaledValue().toString();
    int k = digits.length();
    int n = k - bd.scale(); // value = 0.digits x 10^n
    String s;
    if (k <= n && n <= 21) {
      s = digits + "0".repeat(n - k) + ".0";
    } else if (0 < n && n <= 21) {
      s = digits.substring(0, n) + "." + digits.substring(n);
    } else if (-6 < n && n <= 0) {
      s = "0." + "0".repeat(-n) + digits;
    } else {
      s = digits.substring(0, 1);
      if (k > 1) s += "." + digits.substring(1);
      int e = n - 1;
      s += e >= 0 ? "e+" + e : "e-" + (-e);
    }
    return sign + s;
  }

  /** A JSON string with no HTML escaping, the way Go's encoder with SetEscapeHTML(false) does. */
  static String str(String s) {
    StringBuilder b = new StringBuilder(s.length() + 2).append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          b.append("\\\"");
          break;
        case '\\':
          b.append("\\\\");
          break;
        case '\n':
          b.append("\\n");
          break;
        case '\r':
          b.append("\\r");
          break;
        case '\t':
          b.append("\\t");
          break;
        case '\b':
          b.append("\\b");
          break;
        case '\f':
          b.append("\\f");
          break;
        default:
          if (c < 0x20 || c == ' ' || c == ' ') {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
      }
    }
    return b.append('"').toString();
  }

  static String stringList(List<?> list) {
    List<String> parts = new ArrayList<>(list.size());
    for (Object o : list) parts.add(str(String.valueOf(o)));
    return "[" + String.join(",", parts) + "]";
  }

  /** A json-typed value: sorted keys, no whitespace, whole numbers within 2^53 as integers. */
  static String json(Object v) {
    if (v == null) return "null";
    if (v instanceof Boolean) return v.toString();
    if (v instanceof String) return str((String) v);
    if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
      long l = ((Number) v).longValue();
      if (l > -MAX_EXACT && l < MAX_EXACT) return Long.toString(l);
      return dbl((double) l);
    }
    if (v instanceof BigInteger) {
      BigInteger bi = (BigInteger) v;
      if (bi.abs().compareTo(BigInteger.valueOf(1L << 53)) < 0) return bi.toString();
      return dbl(bi.doubleValue());
    }
    if (v instanceof Number) {
      double d = ((Number) v).doubleValue();
      if (d == Math.rint(d) && Math.abs(d) <= MAX_EXACT && !Double.isInfinite(d)) {
        return Long.toString((long) d);
      }
      return dbl(d);
    }
    if (v instanceof List) {
      List<String> parts = new ArrayList<>();
      for (Object x : (List<?>) v) parts.add(json(x));
      return "[" + String.join(",", parts) + "]";
    }
    if (v instanceof Map) {
      // String keys sort by UTF-16 code units, the corpus order (all keys are ASCII).
      TreeMap<String, Object> sorted = new TreeMap<>();
      for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
        sorted.put(String.valueOf(e.getKey()), e.getValue());
      }
      List<String> parts = new ArrayList<>();
      for (Map.Entry<String, Object> e : sorted.entrySet()) {
        parts.add(str(e.getKey()) + ":" + json(e.getValue()));
      }
      return "{" + String.join(",", parts) + "}";
    }
    // Jackson tree nodes, should the SDK ever hand them out.
    if (v instanceof com.fasterxml.jackson.databind.JsonNode) {
      return json(new com.fasterxml.jackson.databind.ObjectMapper().convertValue(v, Object.class));
    }
    throw new IllegalArgumentException("json value of Java type " + v.getClass() + " has no form");
  }
}
