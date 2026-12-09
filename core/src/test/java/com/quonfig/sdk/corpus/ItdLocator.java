package com.quonfig.sdk.corpus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds the integration-test-data checkout for the golden corpus replay and the bench runner.
 *
 * <p>Same candidates, in the same order, as the generated integration tests' {@code
 * com.quonfig.sdk.integration.TestSetup#locateDatadir}: {@code user.dir/../integration-test-data}
 * (the CI layout, a sibling of sdk-java), then {@code user.dir/../../integration-test-data}, then
 * {@code user.dir/integration-test-data}. The first candidate that holds {@code relative} wins, so
 * a stale sibling checkout without the corpus does not hide a newer one further down the list.
 *
 * <p>There is no skip path: a missing checkout is an {@link IllegalStateException}, which fails the
 * test (and CI) rather than skipping it.
 */
public final class ItdLocator {
  private ItdLocator() {}

  /** The integration-test-data root that contains {@code relative}, or throws. */
  public static Path require(String relative) {
    String userDir = System.getProperty("user.dir");
    List<Path> candidates = new ArrayList<>();
    candidates.add(Paths.get(userDir, "..", "integration-test-data").normalize());
    candidates.add(Paths.get(userDir, "..", "..", "integration-test-data").normalize());
    candidates.add(Paths.get(userDir, "integration-test-data").normalize());
    for (Path c : candidates) {
      if (Files.exists(c.resolve(relative))) return c;
    }
    throw new IllegalStateException(
        "integration-test-data with "
            + relative
            + " not found; looked in "
            + candidates
            + ". Check out quonfig/integration-test-data at the tag pinned in"
            + " .github/workflows/test.yaml as a sibling of sdk-java.");
  }
}
