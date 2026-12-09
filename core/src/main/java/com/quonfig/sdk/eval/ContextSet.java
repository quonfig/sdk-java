package com.quonfig.sdk.eval;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Named-context bag for evaluation. A {@link ContextSet} holds one or more named contexts (e.g.
 * "user", "device") and supports dotted-property lookup (e.g. "user.email").
 *
 * <p>The magic property names {@code prefab.current-time}, {@code quonfig.current-time}, and {@code
 * reforge.current-time} resolve to the current wall-clock time in milliseconds since the epoch.
 */
public final class ContextSet {
  /**
   * The named contexts. For a layered view (see {@link #layered}) this stays null until something
   * asks for the whole map ({@link #data()} or {@link #withNamedContext}); lookups go through the
   * layers instead.
   */
  private Map<String, Map<String, Object>> data;

  /** Layered view only: the layer whose named contexts win, and the one under it. */
  private final ContextSet over;

  private final ContextSet under;

  public ContextSet() {
    this.data = new LinkedHashMap<>();
    this.over = null;
    this.under = null;
  }

  private ContextSet(ContextSet under, ContextSet over) {
    this.data = null;
    this.over = over;
    this.under = under;
  }

  /**
   * A view of {@code base} with {@code overlay} on top, without copying either: a named context in
   * {@code overlay} replaces the whole named context of the same name in {@code base}. Lookups read
   * the layers in place. {@link #data()} returns the merged map (base's names in base's order, then
   * overlay-only names in overlay's order), built once on first use; the inner maps are the layers'
   * own. Like any ContextSet it is not thread-safe, and the layers must not change while the view
   * is in use. A null argument returns the other one.
   *
   * <p>Used by the client for the global, bound and per-call contexts of one evaluation.
   *
   * @since 2.5.1
   */
  public static ContextSet layered(ContextSet base, ContextSet overlay) {
    if (base == null) return overlay;
    if (overlay == null) return base;
    if (!base.noNullContext() || !overlay.noNullContext()) {
      // A null named context (put straight into data()) cannot be copied: keep the copying merge,
      // and with it the NullPointerException it has always thrown for one.
      ContextSet out = new ContextSet();
      for (Map.Entry<String, Map<String, Object>> e : base.data().entrySet()) {
        out.withNamedContext(e.getKey(), e.getValue());
      }
      for (Map.Entry<String, Map<String, Object>> e : overlay.data().entrySet()) {
        out.withNamedContext(e.getKey(), e.getValue());
      }
      return out;
    }
    return new ContextSet(base, overlay);
  }

  public ContextSet withNamedContext(String name, Map<String, Object> values) {
    data().put(name, new LinkedHashMap<>(values));
    return this;
  }

  public Map<String, Map<String, Object>> data() {
    Map<String, Map<String, Object>> d = data;
    if (d == null) {
      d = new LinkedHashMap<>(under.data());
      d.putAll(over.data());
      data = d;
    }
    return d;
  }

  /** True when every named context, in every layer, is non-null. */
  private boolean noNullContext() {
    if (data != null) return !data.containsValue(null);
    return under.noNullContext() && over.noNullContext();
  }

  /** The named context {@code name}, or null when no layer has it. */
  private Map<String, Object> named(String name) {
    if (data != null) return data.get(name);
    Map<String, Object> m = over.named(name);
    return m != null ? m : under.named(name);
  }

  public Lookup getContextValue(String propertyName) {
    if (propertyName == null) return Lookup.absent();

    if (isCurrentTimeProperty(propertyName)) {
      return Lookup.present(System.currentTimeMillis());
    }

    int dot = propertyName.indexOf('.');
    String contextName;
    String key;
    if (dot < 0) {
      // Bare property name → look up in the unnamed ("") context. Mirrors
      // sdk-go's splitAtFirstDot, which treats `foo` as `("", "foo")`.
      contextName = "";
      key = propertyName;
    } else {
      contextName = propertyName.substring(0, dot);
      key = propertyName.substring(dot + 1);
    }
    Map<String, Object> nc = named(contextName);
    if (nc == null) return Lookup.absent();
    if (!nc.containsKey(key)) return Lookup.absent();
    return Lookup.present(nc.get(key));
  }

  static boolean isCurrentTimeProperty(String propertyName) {
    return "prefab.current-time".equals(propertyName)
        || "quonfig.current-time".equals(propertyName)
        || "reforge.current-time".equals(propertyName);
  }

  /** Returned by {@link #valueOrAbsent} when the property does not exist. */
  static final Object ABSENT = new Object();

  /**
   * {@link #getContextValue} for a property already split at its first dot ({@link Criterion} does
   * that once), without the {@link Lookup}: the value, or {@link #ABSENT}. Not for the current-time
   * properties, which the caller handles.
   */
  Object valueOrAbsent(String contextName, String key) {
    Map<String, Object> nc = named(contextName);
    if (nc == null) return ABSENT;
    Object v = nc.get(key);
    if (v == null && !nc.containsKey(key)) return ABSENT;
    return v;
  }

  /** Result of a context lookup: did the path exist, and what was the value? */
  public static final class Lookup {
    private static final Lookup ABSENT = new Lookup(false, null);

    private final boolean exists;
    private final Object value;

    private Lookup(boolean exists, Object value) {
      this.exists = exists;
      this.value = value;
    }

    public static Lookup present(Object value) {
      return new Lookup(true, value);
    }

    public static Lookup absent() {
      return ABSENT;
    }

    public boolean exists() {
      return exists;
    }

    public Object value() {
      return value;
    }
  }
}
