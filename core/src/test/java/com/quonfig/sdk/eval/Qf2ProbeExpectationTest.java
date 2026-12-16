package com.quonfig.sdk.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.security.Provider;
import java.security.Security;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Pins what the X-Wing capability probe (qf2 spec 9.4) answers on each CI runtime, so a CI step
 * cannot claim to cover one side of the probe while it runs the other. CI passes {@code
 * -PexpectXWing=true|false}; without it (a local run) the check is skipped. The test name carries
 * the runtime and the ML-KEM-768 provider, so the CI log shows which JDK said what.
 */
class Qf2ProbeExpectationTest {

  @TestFactory
  Stream<DynamicTest> probeAnswersWhatThisCiStepExpects() {
    Provider[] mlkem = Security.getProviders("KeyPairGenerator.ML-KEM-768");
    String name =
        "X-Wing probe on "
            + System.getProperty("java.vendor")
            + " "
            + System.getProperty("java.runtime.version")
            + " says "
            + (XWing.available() ? "yes" : "no")
            + " (ML-KEM-768 from "
            + (mlkem == null ? "no provider" : mlkem[0].getName())
            + ")";
    return Stream.of(
        DynamicTest.dynamicTest(
            name,
            () -> {
              String expected = System.getProperty("quonfig.test.expectXWing");
              Assumptions.assumeTrue(
                  expected != null, "no expectation set (CI passes -PexpectXWing=true|false)");
              if (!List.of("true", "false").contains(expected)) {
                fail("-PexpectXWing must be true or false, got " + expected);
              }
              assertEquals(
                  Boolean.parseBoolean(expected),
                  XWing.available(),
                  "this CI step expects the X-Wing probe to say " + expected);
            }));
  }
}
