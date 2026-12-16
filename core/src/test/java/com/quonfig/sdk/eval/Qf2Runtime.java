package com.quonfig.sdk.eval;

/**
 * Test helper: whether this JVM can read qf2 secrets, by the SDK's own once-per-process capability
 * probe (qf2 spec 9.4), never by comparing version numbers. Public so that tests outside this
 * package, including the generated integration tests, can branch on it.
 */
public final class Qf2Runtime {
  private Qf2Runtime() {}

  public static boolean xwingAvailable() {
    return XWing.available();
  }
}
