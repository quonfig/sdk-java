package com.quonfig.sdk.eval;

import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Murmur3-bucketed implementation of {@link WeightedValueResolver}. Mirrors {@code
 * sdk-go/evalcore/weighted.go} and {@code sdk-node/src/weighted.ts} so the same {@code (configKey,
 * contextValue)} pair always picks the same variant across SDKs.
 *
 * <p>Algorithm: hash {@code configKey + propertyValue} with Murmur3-32 (seed 0), normalize the
 * resulting unsigned 32-bit int into a fraction in {@code [0, 1)}, then walk weights cumulatively
 * and return the first bucket whose running total is {@code >= fraction * totalWeight}.
 *
 * <p>If {@code hashByPropertyName} is set but the value is missing from the context (or null), we
 * hash {@code configKey + ""} exactly like a present empty string, so every such caller gets the
 * same variant for the flag (qfg-9dxb.8). If no {@code hashByPropertyName} is configured, each
 * evaluation picks a random variant, weighted by the weights (qfg-t9wo).
 */
public final class Murmur3WeightedValueResolver implements WeightedValueResolver {

  @Override
  public Resolved resolve(String configKey, Value weightedValuesValue, ContextSet contexts) {
    if (weightedValuesValue == null) return null;
    Plan plan = plan(weightedValuesValue);
    if (plan == Plan.NONE) return null;

    String hashByProperty = plan.hashByProperty;
    String missingHashProperty = null;
    double fraction;
    if (hashByProperty != null && !hashByProperty.isEmpty()) {
      // One lookup decides both the bucket fraction and whether the property was missing.
      ContextSet.Lookup lookup = contexts == null ? null : contexts.getContextValue(hashByProperty);
      Object hashValue = lookup != null && lookup.exists() ? lookup.value() : null;
      if (hashValue == null) missingHashProperty = hashByProperty;
      fraction =
          murmur3HashZeroToOne(configKey + (hashValue == null ? "" : String.valueOf(hashValue)));
    } else {
      fraction = ThreadLocalRandom.current().nextDouble();
    }

    if (plan.total <= 0) return null;
    double threshold = fraction * (double) plan.total;

    long running = 0;
    for (int i = 0; i < plan.weights.length; i++) {
      running += plan.weights[i];
      if ((double) running >= threshold) {
        Value subValue = plan.variant(i);
        if (subValue == null) return null;
        return new Resolved(subValue, i, missingHashProperty);
      }
    }
    Value first = plan.variant(0);
    return first == null ? null : new Resolved(first, 0, missingHashProperty);
  }

  /** The weighted-values plan of {@code v}, parsed on first use and kept on the value. */
  private static Plan plan(Value v) {
    Object d = v.derived;
    if (d instanceof Plan) return (Plan) d;
    Plan p = Plan.of(v.value());
    v.derived = p;
    return p;
  }

  /**
   * A weighted_values payload, parsed once: the map entries of {@code weightedValues} in order,
   * their weights and total, and each entry's variant, decoded on first selection. {@link #NONE} is
   * a payload that resolves to nothing (not a map, or no weightedValues list).
   */
  private static final class Plan {
    static final Plan NONE = new Plan(null, new Object[0], new long[0], 0);

    /** A variant whose decode returned null. */
    private static final Object NULL_VARIANT = new Object();

    final String hashByProperty;
    private final Object[] rawVariants;
    final long[] weights;
    final long total;

    /**
     * Decoded variants, filled on first selection. A racy fill is harmless: decoding is
     * deterministic, and a Value's fields are final, so any thread sees a complete one.
     */
    private final Object[] decoded;

    private Plan(String hashByProperty, Object[] rawVariants, long[] weights, long total) {
      this.hashByProperty = hashByProperty;
      this.rawVariants = rawVariants;
      this.weights = weights;
      this.total = total;
      this.decoded = new Object[rawVariants.length];
    }

    @SuppressWarnings("unchecked")
    static Plan of(Object payload) {
      if (!(payload instanceof Map)) return NONE;
      Map<?, ?> wvData = (Map<?, ?>) payload;
      Object weighted = wvData.get("weightedValues");
      if (!(weighted instanceof List) || ((List<?>) weighted).isEmpty()) return NONE;

      String hashByProperty =
          wvData.get("hashByPropertyName") instanceof String
              ? (String) wvData.get("hashByPropertyName")
              : null;
      List<Object> raws = new ArrayList<>();
      List<Long> ws = new ArrayList<>();
      long total = 0;
      for (Object e : (List<?>) weighted) {
        if (!(e instanceof Map)) continue;
        Map<String, Object> entry = (Map<String, Object>) e;
        Object w = entry.get("weight");
        long weight = w instanceof Number ? ((Number) w).longValue() : 0;
        total += weight;
        raws.add(entry.get("value"));
        ws.add(weight);
      }
      long[] weights = new long[ws.size()];
      for (int i = 0; i < weights.length; i++) weights[i] = ws.get(i);
      return new Plan(hashByProperty, raws.toArray(), weights, total);
    }

    /** Entry {@code i}'s variant, decoded once ({@code ValueDecoder.decode}, null if not a map). */
    Value variant(int i) {
      Object d = decoded[i];
      if (d == null) {
        Value v = parseSubValue(rawVariants[i]);
        d = v == null ? NULL_VARIANT : v;
        decoded[i] = d;
      }
      return d == NULL_VARIANT ? null : (Value) d;
    }
  }

  /** Mirrors {@code float64(murmur3.Sum32(value)) / float64(math.MaxUint32)} from sdk-go. */
  private static double murmur3HashZeroToOne(String value) {
    int h = Hashing.murmur3_32_fixed().hashString(value, StandardCharsets.UTF_8).asInt();
    long unsigned = ((long) h) & 0xFFFFFFFFL;
    return (double) unsigned / (double) 0xFFFFFFFFL;
  }

  /**
   * Parse a {@code {type: <vt>, value: <raw>, confidential?, decryptWith?}} variant with the same
   * typed decoder a top-level value uses ({@link ValueDecoder}), so json, duration, log_level and
   * provided variants keep their type (qfg-lrlh) and the variant's own {@code confidential} and
   * {@code decryptWith} decide decryption and telemetry redaction, as in sdk-go (qfg-goi1.10.19).
   */
  private static Value parseSubValue(Object raw) {
    return ValueDecoder.decode(raw);
  }
}
