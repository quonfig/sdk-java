package com.quonfig.sdk.chaos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Chaos scenario loader strictness (qfg-goi1.7 timeline rule 4). */
class ChaosYamlLoaderTest {

  @TempDir Path dir;

  private Path write(String expectationsYaml) throws Exception {
    Path p = dir.resolve("s.yaml");
    Files.writeString(
        p,
        "function: sse_resilience\n"
            + "tests:\n"
            + "  - name: t\n"
            + "    setup: { sdk: any, wall_clock_seconds: 10 }\n"
            + "    expectations:\n"
            + expectationsYaml);
    return p;
  }

  @Test
  void loadsAfterMs() throws Exception {
    ChaosScenario s =
        ChaosYamlLoader.load(
            write(
                "      - within_ms: 9000\n"
                    + "        after_ms: 4000\n"
                    + "        must_hold_for_ms: 2000\n"
                    + "        assert: \"client.connectionState() == 'connected'\"\n"));
    ChaosScenario.Expectation e = s.tests.get(0).expectations.get(0);
    assertEquals(4000, e.afterMs);
    assertEquals(9000, e.withinMs);
    assertEquals(2000, e.mustHoldForMs);
  }

  @Test
  void rejectsUnknownExpectationKey_namingIt() throws Exception {
    Path p =
        write(
            "      - within_ms: 9000\n"
                + "        not_before_ms: 4000\n"
                + "        assert: \"client.connectionState() == 'connected'\"\n");
    RuntimeException ex = assertThrows(RuntimeException.class, () -> ChaosYamlLoader.load(p));
    assertTrue(
        ex.getMessage().contains("not_before_ms"),
        "loader error must name the unknown key: " + ex.getMessage());
  }

  // ---- not_applicable (Timeline rule 5, ITD v2026.12.14) ----

  private static final String CASE7_ASSERT =
      "        assert: \"client.initState() == 'pending'\"\n";

  @Test
  void loadsNotApplicable() throws Exception {
    ChaosScenario s =
        ChaosYamlLoader.load(
            write(
                "      - within_ms: 5000\n"
                    + "        must_hold_for_ms: 4500\n"
                    + CASE7_ASSERT
                    + "        not_applicable:\n"
                    + "          when: no_client_object_while_init_pending\n"
                    + "          reason: \"the constructor is the init call\"\n"));
    ChaosScenario.Expectation e = s.tests.get(0).expectations.get(0);
    assertNotNull(e.notApplicable, "not_applicable must be loaded");
    assertEquals("no_client_object_while_init_pending", e.notApplicable.when);
    assertEquals("the constructor is the init call", e.notApplicable.reason);
  }

  @Test
  void absentNotApplicable_isNull() throws Exception {
    ChaosScenario s = ChaosYamlLoader.load(write("      - within_ms: 5000\n" + CASE7_ASSERT));
    assertNull(s.tests.get(0).expectations.get(0).notApplicable);
  }

  private void assertRejected(String notApplicableYaml, String mustMention) throws Exception {
    Path p =
        write(
            "      - within_ms: 5000\n"
                + CASE7_ASSERT
                + "        not_applicable:"
                + notApplicableYaml);
    RuntimeException ex = assertThrows(RuntimeException.class, () -> ChaosYamlLoader.load(p));
    assertTrue(
        ex.getMessage().contains(mustMention),
        "error must mention '" + mustMention + "': " + ex.getMessage());
  }

  @Test
  void rejectsUnknownWhen() throws Exception {
    assertRejected(
        "\n          when: no_client_object_ever\n          reason: \"r\"\n",
        "no_client_object_ever");
  }

  @Test
  void rejectsMissingWhen() throws Exception {
    assertRejected("\n          reason: \"r\"\n", "when");
  }

  @Test
  void rejectsMissingReason() throws Exception {
    assertRejected("\n          when: no_client_object_while_init_pending\n", "reason");
  }

  @Test
  void rejectsEmptyOrBlankReason() throws Exception {
    assertRejected(
        "\n          when: no_client_object_while_init_pending\n          reason: \"\"\n",
        "reason");
    assertRejected(
        "\n          when: no_client_object_while_init_pending\n          reason: \"   \"\n",
        "reason");
  }

  @Test
  void rejectsExtraNotApplicableKey_namingIt() throws Exception {
    assertRejected(
        "\n          when: no_client_object_while_init_pending\n"
            + "          reason: \"r\"\n"
            + "          until_ms: 3000\n",
        "until_ms");
  }

  @Test
  void rejectsNonObjectNotApplicable() throws Exception {
    assertRejected(" true\n", "not_applicable");
  }
}
