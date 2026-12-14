package com.quonfig.sdk.chaos;

import java.util.function.Supplier;

/**
 * Pure per-tick step for one chaos expectation, shared by the default suite ({@link ChaosTest}) and
 * the failover/ordering suite ({@link FailoverChaosTest}). Implements the "Timeline rules (every
 * harness)" in {@code integration-test-data/chaos/README.md} (qfg-goi1.7): extracted from the two
 * poll loops so the timing rules are unit-testable without the rig.
 *
 * <p>All times are milliseconds elapsed since the scenario's t=0 baseline.
 */
final class ExpectationTimeline {

  private ExpectationTimeline() {}

  /** One sample of an expectation's assertion. */
  enum Sample {
    TRUE,
    FALSE,
    /** The whole expression is not observable from this rig (e.g. {@code server_metric}). */
    SKIPPED
  }

  /** Mutable per-expectation timeline state. */
  static final class State {
    final ChaosScenario.Expectation exp;

    /** Elapsed ms at which the current hold started; -1 when no hold is running. */
    long heldSinceMs = -1;

    /** Elapsed ms at which the hold that produced PASS started; -1 when never hit. */
    long hitAtMs = -1;

    /** Elapsed ms at which the expectation PASSED; -1 until then. */
    long passedAtMs = -1;

    /** True once the assertion has been sampled at least once. */
    boolean evaluated;

    boolean passed;
    boolean failed;
    boolean skipped;

    /** Timeline rule 5 terminal status NOT_APPLICABLE: never PASS, never SKIPPED, not a failure. */
    boolean notApplicable;

    /**
     * Rule 5: true once any tick saw the runner hold a client object while initState() was
     * 'pending'. From then on the expectation is a real test for the whole window.
     */
    boolean clientWhilePending;

    /** Rule 5: ticks that were not applicable (no client object while init pending). */
    int notApplicableTicks;

    State(ChaosScenario.Expectation exp) {
      this.exp = exp;
    }

    boolean terminal() {
      return passed || failed || skipped || notApplicable;
    }
  }

  /**
   * Advances {@code s} by one tick at {@code elapsedMs}. {@code sample} is invoked at most once,
   * and only when the expectation is actually evaluated this tick.
   *
   * <ul>
   *   <li>Rule 1: before {@code after_ms} the expectation is not evaluated at all: no PASS, no hold
   *       start, not terminal. {@code within_ms} is unchanged.
   *   <li>The first true sample starts the hold, a false sample resets it; PASS once the hold
   *       completes, FAIL past {@code within_ms} (rule 3 holds are plain long holds).
   *   <li>A whole-expression skip (e.g. {@code server_metric}) is SKIPPED (shape-based).
   * </ul>
   */
  static void step(State s, long elapsedMs, Supplier<Sample> sample) {
    // No runner view: the runner always holds a client and has no init_failure state, so a
    // not_applicable key is inert (the failover/ordering suite).
    step(s, elapsedMs, true, null, sample);
  }

  /**
   * As {@link #step(State, long, Supplier)}, plus Timeline rule 5 ({@code not_applicable}, ITD
   * v2026.12.14). {@code hasClient} and {@code initState} are the runner's view this tick, read
   * together ({@link ChaosProbe#runnerView()}).
   *
   * <ul>
   *   <li>A tick with no client object while {@code initState} is 'pending' is not applicable: the
   *       assertion is not sampled, the hold neither starts nor resets, it is not a failure.
   *   <li>Any tick with a client object while 'pending' makes the expectation a normal test for the
   *       whole window.
   *   <li>Past {@code within_ms} with no completed hold: NOT_APPLICABLE if no tick ever had a
   *       client while pending (and at least one tick was not applicable), else the normal FAIL.
   * </ul>
   *
   * Without the key every tick is sampled, so a client leaf with no client object fails.
   */
  static void step(
      State s, long elapsedMs, boolean hasClient, String initState, Supplier<Sample> sample) {
    if (s.terminal()) return;
    boolean declared = s.exp.notApplicable != null;
    boolean pending = "pending".equals(initState);
    if (declared && pending && hasClient) s.clientWhilePending = true;
    if (elapsedMs < s.exp.afterMs) return;
    if (declared && !s.clientWhilePending && pending && !hasClient) {
      s.notApplicableTicks++;
      if (elapsedMs > s.exp.withinMs) s.notApplicable = true;
      return;
    }
    Sample r = sample.get();
    s.evaluated = true;
    if (r == Sample.SKIPPED) {
      s.skipped = true;
      return;
    }
    if (r == Sample.TRUE) {
      if (s.heldSinceMs < 0) {
        s.heldSinceMs = elapsedMs;
        s.hitAtMs = elapsedMs;
      }
      long holdFor = s.exp.mustHoldForMs;
      if (holdFor <= 0 || (elapsedMs - s.heldSinceMs) >= holdFor) {
        s.passed = true;
        s.passedAtMs = elapsedMs;
        return;
      }
    } else {
      s.heldSinceMs = -1;
    }
    if (elapsedMs > s.exp.withinMs) {
      if (declared && !s.clientWhilePending && s.notApplicableTicks > 0) {
        s.notApplicable = true;
      } else {
        s.failed = true;
      }
    }
  }
}
