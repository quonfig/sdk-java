package com.quonfig.sdk.chaos;

import java.util.List;
import java.util.Map;

/**
 * YAML-shape model for one chaos scenario file under {@code
 * integration-test-data/chaos/scenarios/*.yaml}. Mirrors the {@code chaosScenario} struct in
 * sdk-go's {@code chaos_helpers_test.go}; the schema authority is {@code
 * integration-test-data/chaos/schema/scenario.schema.json}.
 */
final class ChaosScenario {
  String function;
  List<Run> tests;

  static final class Run {
    String name;
    String description;
    Setup setup;
    List<Event> chaos;
    List<Expectation> expectations;
  }

  static final class Setup {
    String sdk;
    String sseEndpoint;
    String httpEndpoint;
    int wallClockSeconds;
    String userCallback;
    // Failover/ordering rigs (qfg-7h5d.1.10): topology selects the rig; upstreams pins each leg's
    // Meta.generation for the ordering rig.
    String topology;
    List<Upstream> upstreams;
    // Init-failure scenarios (00-*): canonical onInitFailure spelling (fail|wait|continue), the
    // initTimeout in ms (0 = unset), and whether the runner keeps the client a raised fail carries.
    String onInitFailure;
    int initTimeoutMs;
    boolean catchInitFailure;
  }

  /**
   * One upstream leg in the ordering rig — a role ("primary"/"secondary") at a pinned generation.
   */
  static final class Upstream {
    String role;
    int generation;
  }

  static final class Event {
    int atMs;
    Inject inject;
    String clear;
    Process process;
  }

  static final class Inject {
    String name;
    // Convenience aliases — null means "not set".
    Integer sseSilentStallAfterMs;
    Integer sseLatencyMs;
    Integer sseBandwidthKbps;
    Integer sseDownMs;
    Integer bothDownMs;
    Integer sseHalfOpenAfterBytes;
    Integer sseHttpStatus;
    // Failover-rig aliases (qfg-7h5d.1.10) — self-restoring faults on the primary HTTP leg, each
    // carrying its own duration in ms.
    Integer primaryRefusedMs;
    Integer primaryHangMs;
    Integer primaryLatencyMs;
    // Raw toxiproxy escape hatch.
    String proxy;
    Map<String, Object> toxic;
  }

  static final class Process {
    String action;
    int count;
    int intervalMs;
  }

  static final class Expectation {
    int withinMs;
    int mustHoldForMs;

    /**
     * Ms from t=0 before which the expectation is not evaluated at all (qfg-goi1.7 timeline rule
     * 1). 0 = from t=0.
     */
    int afterMs;

    String assertExpr;

    /**
     * Optional {@code not_applicable} declaration (integration-test-data chaos README "Timeline
     * rules" 5); null when the key is absent.
     */
    NotApplicable notApplicable;
  }

  /** {@code not_applicable: {when, reason}} on an expectation (Timeline rule 5). */
  static final class NotApplicable {
    /** The only {@code when} value the schema allows today. */
    static final String NO_CLIENT_OBJECT_WHILE_INIT_PENDING = "no_client_object_while_init_pending";

    String when;
    String reason;
  }
}
