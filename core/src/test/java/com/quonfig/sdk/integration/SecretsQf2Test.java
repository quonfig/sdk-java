// AUTO-GENERATED from integration-test-data/tests/eval-qf2/secrets_qf2.yaml. DO NOT EDIT.
// Regenerate with:
//   cd integration-test-data/generators && npm run generate -- --target=java --with=qf2
// Source: integration-test-data/generators/src/targets/java.ts

package com.quonfig.sdk.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.quonfig.sdk.Quonfig;
import com.quonfig.sdk.eval.Qf2Runtime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SecretsQf2Test {
  private static String qf1TestKeyset(String... labels) {
    java.util.List<String> entries = new java.util.ArrayList<>();
    for (String label : labels) {
      try {
        byte[] digest =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(
                    ("qf1 test vector private key: " + label)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        entries.add(
            "qf1-priv-" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest));
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
    return String.join(",", entries);
  }

  private static String qf2TestKeyset(String... labels) {
    java.util.List<String> entries = new java.util.ArrayList<>();
    for (String label : labels) {
      boolean qf2 = label.startsWith("qf2:");
      String input =
          qf2
              ? "quonfig qf2 test vector: key " + label.substring(4) + " #0"
              : "qf1 test vector private key: " + label;
      try {
        byte[] digest =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        entries.add(
            (qf2 ? "qf2-priv-" : "qf1-priv-")
                + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest));
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
    return String.join(",", entries);
  }

  @Test
  @DisplayName("decrypts a qf2 secret on a keyset holding a qf1 and a qf2 key")
  void decryptsAQf2SecretOnAKeysetHoldingAQf1AndAQf2Key() throws Exception {
    if (Qf2Runtime.xwingAvailable()) {
      TestSetup.withEnv(
          TestSetup.map(
              "QUONFIG_KEYSET",
              qf1TestKeyset("QUONFIG_KEYSET/1"),
              "QUONFIG_KEYSETX",
              qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
              "QUONFIG_KEYSET_TEST",
              qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
              "QUONFIG_KEYSET_TEST_MIXED",
              qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
              "QUONFIG_KEYSET_TEST_PROD",
              qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
          () -> {
            Quonfig client = TestSetup.client();
            assertEquals(
                "sk_test_mixed_keyset_value", client.getString("qf2.secret.mixed", "DEFAULT"));
          });
    } else {
      TestSetup.withEnv(
          TestSetup.map(
              "QUONFIG_KEYSET",
              qf1TestKeyset("QUONFIG_KEYSET/1"),
              "QUONFIG_KEYSETX",
              qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
              "QUONFIG_KEYSET_TEST",
              qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
              "QUONFIG_KEYSET_TEST_MIXED",
              qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
              "QUONFIG_KEYSET_TEST_PROD",
              qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
          () -> {
            Quonfig client = TestSetup.client();
            assertEquals("DEFAULT", client.getString("qf2.secret.mixed", "DEFAULT"));
          });
    }
  }

  @Test
  @DisplayName("decrypts a qf1 secret on a keyset that also holds a qf2 key, on every runtime")
  void decryptsAQf1SecretOnAKeysetThatAlsoHoldsAQf2KeyOnEveryRuntime() throws Exception {
    TestSetup.withEnv(
        TestSetup.map(
            "QUONFIG_KEYSET",
            qf1TestKeyset("QUONFIG_KEYSET/1"),
            "QUONFIG_KEYSETX",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST_MIXED",
            qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
            "QUONFIG_KEYSET_TEST_PROD",
            qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
        () -> {
          Quonfig client = TestSetup.client();
          assertEquals(
              "qf1 value, mixed keyset", client.getString("qf2.secret.mixed.legacy", "DEFAULT"));
        });
  }

  @Test
  @DisplayName("qf2 secret whose fingerprint names the keyset's qf1 key returns the default")
  void qf2SecretWhoseFingerprintNamesTheKeysetSQf1KeyReturnsTheDefault() throws Exception {
    TestSetup.withEnv(
        TestSetup.map(
            "QUONFIG_KEYSET",
            qf1TestKeyset("QUONFIG_KEYSET/1"),
            "QUONFIG_KEYSETX",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST_MIXED",
            qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
            "QUONFIG_KEYSET_TEST_PROD",
            qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
        () -> {
          Quonfig client = TestSetup.client();
          assertEquals("DEFAULT", client.getString("qf2.secret.names.legacy", "DEFAULT"));
        });
  }

  @Test
  @DisplayName("qf1 secret whose fingerprint names the keyset's qf2 key returns the default")
  void qf1SecretWhoseFingerprintNamesTheKeysetSQf2KeyReturnsTheDefault() throws Exception {
    TestSetup.withEnv(
        TestSetup.map(
            "QUONFIG_KEYSET",
            qf1TestKeyset("QUONFIG_KEYSET/1"),
            "QUONFIG_KEYSETX",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST_MIXED",
            qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
            "QUONFIG_KEYSET_TEST_PROD",
            qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
        () -> {
          Quonfig client = TestSetup.client();
          assertEquals("DEFAULT", client.getString("qf2.secret.legacy.names.pq", "DEFAULT"));
        });
  }

  @Test
  @DisplayName("qf2 secret on a keyset that holds only a qf1 key returns the default")
  void qf2SecretOnAKeysetThatHoldsOnlyAQf1KeyReturnsTheDefault() throws Exception {
    TestSetup.withEnv(
        TestSetup.map(
            "QUONFIG_KEYSET",
            qf1TestKeyset("QUONFIG_KEYSET/1"),
            "QUONFIG_KEYSETX",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST_MIXED",
            qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
            "QUONFIG_KEYSET_TEST_PROD",
            qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
        () -> {
          Quonfig client = TestSetup.client();
          assertEquals("DEFAULT", client.getString("qf2.secret.keyset.legacy.only", "DEFAULT"));
        });
  }

  @Test
  @DisplayName("secret in a later format (qf3) returns the default")
  void secretInALaterFormatQf3ReturnsTheDefault() throws Exception {
    TestSetup.withEnv(
        TestSetup.map(
            "QUONFIG_KEYSET",
            qf1TestKeyset("QUONFIG_KEYSET/1"),
            "QUONFIG_KEYSETX",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST_MIXED",
            qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
            "QUONFIG_KEYSET_TEST_PROD",
            qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
        () -> {
          Quonfig client = TestSetup.client();
          assertEquals("DEFAULT", client.getString("qf2.secret.future.version", "DEFAULT"));
        });
  }

  @Test
  @DisplayName("qf2 secret whose X25519 ciphertext has the top bit set is refused")
  void qf2SecretWhoseX25519CiphertextHasTheTopBitSetIsRefused() throws Exception {
    TestSetup.withEnv(
        TestSetup.map(
            "QUONFIG_KEYSET",
            qf1TestKeyset("QUONFIG_KEYSET/1"),
            "QUONFIG_KEYSETX",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST",
            qf1TestKeyset("QUONFIG_KEYSET_TEST/1"),
            "QUONFIG_KEYSET_TEST_MIXED",
            qf2TestKeyset("QUONFIG_KEYSET_TEST/1", "qf2:QUONFIG_KEYSET_TEST_MIXED key 2"),
            "QUONFIG_KEYSET_TEST_PROD",
            qf1TestKeyset("QUONFIG_KEYSET_TEST_PROD/new", "QUONFIG_KEYSET_TEST_PROD/old")),
        () -> {
          Quonfig client = TestSetup.client();
          assertEquals("DEFAULT", client.getString("qf2.secret.kem.top.bit", "DEFAULT"));
        });
  }
}
