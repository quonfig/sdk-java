package com.quonfig.sdk.chaos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.quonfig.sdk.chaos.ExpectationTimeline.Sample;
import com.quonfig.sdk.chaos.ExpectationTimeline.State;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Pins the chaos timeline rules (integration-test-data chaos/README.md "Timeline rules",
 * qfg-goi1.7) on the pure per-tick step shared by both sdk-java chaos loops. Runs in the default
 * test task.
 */
class ExpectationTimelineTest {

  private static ChaosScenario.Expectation exp(int afterMs, int withinMs, int holdMs) {
    ChaosScenario.Expectation e = new ChaosScenario.Expectation();
    e.afterMs = afterMs;
    e.withinMs = withinMs;
    e.mustHoldForMs = holdMs;
    e.assertExpr = "x";
    return e;
  }

  @Test
  void afterMs_trueAtTickZero_doesNotPassBeforeAfterMs() {
    State s = new State(exp(1000, 5000, 0));
    AtomicInteger evals = new AtomicInteger();
    for (long t = 0; t < 1000; t += 250) {
      ExpectationTimeline.step(
          s,
          t,
          () -> {
            evals.incrementAndGet();
            return Sample.TRUE;
          });
      assertFalse(s.passed, "must not PASS at elapsed " + t + " < after_ms 1000");
      assertFalse(s.terminal(), "must not be terminal before after_ms");
      assertEquals(-1, s.heldSinceMs, "no hold may start before after_ms");
    }
    assertEquals(0, evals.get(), "the assertion must not be evaluated before after_ms");

    ExpectationTimeline.step(s, 1000, () -> Sample.TRUE);
    assertTrue(s.passed, "true at after_ms with no hold passes");
    assertEquals(1000, s.hitAtMs);
  }

  @Test
  void afterMs_holdStartsAtOrAfterAfterMs_andFailsPastWithin() {
    // 05 exp[2] shape scaled down: after 1000, hold 2000, within 3500.
    State s = new State(exp(1000, 3500, 2000));
    for (long t = 0; t <= 2500; t += 250) ExpectationTimeline.step(s, t, () -> Sample.TRUE);
    assertFalse(s.passed, "hold started at 1000 has only run 1500ms");
    assertEquals(1000, s.heldSinceMs);
    ExpectationTimeline.step(s, 2750, () -> Sample.FALSE);
    assertEquals(-1, s.heldSinceMs, "a false sample resets the hold");
    for (long t = 3000; t <= 3500; t += 250) ExpectationTimeline.step(s, t, () -> Sample.TRUE);
    assertFalse(s.terminal(), "at within_ms exactly it is not yet failed");
    ExpectationTimeline.step(s, 3750, () -> Sample.TRUE);
    assertTrue(s.failed, "hold incomplete past within_ms must FAIL");
  }

  @Test
  void afterMs_holdCompletes_passesWithHitAtAfterMs() {
    State s = new State(exp(1000, 5000, 2000));
    for (long t = 0; t <= 3000 && !s.terminal(); t += 250)
      ExpectationTimeline.step(s, t, () -> Sample.TRUE);
    assertTrue(s.passed);
    assertEquals(1000, s.hitAtMs, "hold started at after_ms");
  }

  @Test
  void serverMetricWithAfterMs_stillReportsSkipped() {
    State s = new State(exp(1000, 5000, 0));
    ExpectationTimeline.step(s, 0, () -> Sample.SKIPPED);
    assertFalse(s.terminal());
    ExpectationTimeline.step(s, 1000, () -> Sample.SKIPPED);
    assertTrue(s.skipped, "a whole-expression server_metric row is SKIPPED, not PASS/FAIL");
    assertFalse(s.passed);
    assertFalse(s.failed);
  }

  @Test
  void noAfterMs_latchesAtFirstTrueAsBefore() {
    State s = new State(exp(0, 5000, 0));
    ExpectationTimeline.step(s, 0, () -> Sample.TRUE);
    assertTrue(s.passed);
    assertEquals(0, s.hitAtMs);
  }

  // ---- Timeline rule 5: not_applicable (ITD v2026.12.14, case 7) ----

  /** Case 7 of 00-boot-both-down-then-restore.yaml (wait test, exp[1]). */
  private static final String CASE7 =
      "client.initState() == 'pending' AND"
          + " client.getString('config.with.only.default.env.row', 'CODE-DEFAULT') == 'CODE-DEFAULT'";

  private static final String CASE7_REASON = "java constructor is the init call";

  private static ChaosScenario.Expectation case7(boolean withKey) {
    ChaosScenario.Expectation e = exp(0, 5000, 4500);
    e.assertExpr = CASE7;
    if (withKey) {
      e.notApplicable = new ChaosScenario.NotApplicable();
      e.notApplicable.when = ChaosScenario.NotApplicable.NO_CLIENT_OBJECT_WHILE_INIT_PENDING;
      e.notApplicable.reason = CASE7_REASON;
    }
    return e;
  }

  /**
   * Drives {@code s} the way ChaosTest's tick loop does: each tick reads the runner view from the
   * probe and samples the assertion through the real evaluator.
   */
  private static void tick(State s, long t, ChaosProbe probe, ExpressionEvaluator eval) {
    ChaosProbe.RunnerView rv = probe.runnerView();
    ExpectationTimeline.step(
        s,
        t,
        rv.hasClient,
        rv.initState,
        () -> eval.evaluate(s.exp.assertExpr).passed ? Sample.TRUE : Sample.FALSE);
  }

  private static void runTo(State s, long fromMs, long toMs, ChaosProbe p, ExpressionEvaluator e) {
    for (long t = fromMs; t <= toMs && !s.terminal(); t += 250) tick(s, t, p, e);
  }

  @Test
  void notApplicable_neverAClientWhilePending_isNotApplicableAtWithin() {
    try (ChaosProbe probe = new ChaosProbe()) {
      ExpressionEvaluator eval = new ExpressionEvaluator(probe);
      probe.setInitState("pending"); // blocking constructor: no client object the whole window
      State s = new State(case7(true));
      runTo(s, 0, 5000, probe, eval);
      assertFalse(s.terminal(), "not terminal before within_ms");
      assertFalse(s.failed, "a not-applicable tick is not a failure");
      assertEquals(-1, s.heldSinceMs, "a not-applicable tick does not start a hold");
      tick(s, 5250, probe, eval);
      assertTrue(s.notApplicable, "past within_ms with no client while pending: NOT_APPLICABLE");
      assertTrue(s.terminal());
      assertFalse(s.passed, "NOT_APPLICABLE is never PASS");
      assertFalse(s.skipped, "NOT_APPLICABLE is never SKIPPED");
      assertFalse(s.failed);
    }
  }

  @Test
  void notApplicable_ticksDoNotResetARunningHold() {
    // A not-applicable tick neither starts nor resets the hold.
    ChaosScenario.Expectation e = case7(true);
    State s = new State(e);
    ExpectationTimeline.step(s, 0, true, null, () -> Sample.TRUE);
    assertEquals(0, s.heldSinceMs);
    ExpectationTimeline.step(
        s,
        250,
        false,
        "pending",
        () -> {
          throw new AssertionError("a not-applicable tick must not sample the assertion");
        });
    assertEquals(0, s.heldSinceMs, "a not-applicable tick must not reset the hold");
  }

  @Test
  void notApplicable_clientWhilePending_evaluatesNormally_pass() {
    // Construct-then-init SDK shape (node/python/net): the client exists before init returns.
    try (ChaosProbe probe = new ChaosProbe()) {
      ExpressionEvaluator eval = new ExpressionEvaluator(probe);
      probe.setInitState("pending");
      probe.bindView(new ExpressionEvaluatorTest.FakeView()); // getString returns the default
      State s = new State(case7(true));
      runTo(s, 0, 6000, probe, eval);
      assertTrue(s.passed, "client held while pending: the key is inert, a real PASS");
      assertFalse(s.notApplicable);
      assertEquals(0, s.hitAtMs);
      assertEquals(4500, s.passedAtMs);
    }
  }

  @Test
  void notApplicable_clientWhilePending_evaluatesNormally_fail() {
    try (ChaosProbe probe = new ChaosProbe()) {
      ExpressionEvaluator eval = new ExpressionEvaluator(probe);
      probe.setInitState("pending");
      ExpressionEvaluatorTest.FakeView view = new ExpressionEvaluatorTest.FakeView();
      view.strings = java.util.Map.of("config.with.only.default.env.row", "NOT-THE-DEFAULT");
      probe.bindView(view);
      State s = new State(case7(true));
      runTo(s, 0, 6000, probe, eval);
      assertTrue(s.failed, "client held while pending and the getter is wrong: a real FAIL");
      assertFalse(s.notApplicable, "must not be excused as NOT_APPLICABLE");
      assertFalse(s.passed);
    }
  }

  @Test
  void notApplicable_clientAppearsWhilePendingMidWindow_evaluatesNormally() {
    // No client for the first ticks, then one while still pending: from any such tick the
    // expectation is a real test for the whole window, so an incomplete hold FAILS.
    try (ChaosProbe probe = new ChaosProbe()) {
      ExpressionEvaluator eval = new ExpressionEvaluator(probe);
      probe.setInitState("pending");
      State s = new State(case7(true));
      runTo(s, 0, 1000, probe, eval);
      probe.bindView(new ExpressionEvaluatorTest.FakeView());
      runTo(s, 1250, 6000, probe, eval);
      assertTrue(s.failed, "hold started at 1250 cannot complete 4500 by 5000: FAIL");
      assertFalse(s.notApplicable);
    }
  }

  @Test
  void notApplicable_neverInTheDeclaredState_failsNotExcused() {
    // The key never applied (client held and init not pending at every tick): a failed hold is a
    // FAIL, never NOT_APPLICABLE.
    try (ChaosProbe probe = new ChaosProbe()) {
      ExpressionEvaluator eval = new ExpressionEvaluator(probe);
      probe.setInitState("returned");
      probe.bindView(new ExpressionEvaluatorTest.FakeView());
      State s = new State(case7(true));
      runTo(s, 0, 6000, probe, eval);
      assertTrue(s.failed, "initState 'returned' fails the leaf; the key does not excuse it");
      assertFalse(s.notApplicable);
    }
  }

  @Test
  void noKey_noClientWhilePending_fails() {
    // Without the key the honest failure stays: no client object fails the client leaf.
    try (ChaosProbe probe = new ChaosProbe()) {
      ExpressionEvaluator eval = new ExpressionEvaluator(probe);
      probe.setInitState("pending");
      State s = new State(case7(false));
      runTo(s, 0, 6000, probe, eval);
      assertTrue(s.failed, "no key + no client object: FAIL");
      assertFalse(s.notApplicable);
      assertTrue(
          eval.evaluate(CASE7).reason.contains("no client object yet (init call has not returned)"),
          eval.evaluate(CASE7).reason);
    }
  }
}
