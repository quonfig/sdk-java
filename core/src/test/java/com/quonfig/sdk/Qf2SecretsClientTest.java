package com.quonfig.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quonfig.sdk.eval.Qf2Runtime;
import com.quonfig.sdk.exceptions.QuonfigDecryptionException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * qf2 secrets through the public client, over the integration-test-data corpus documents {@code
 * secrets/qf2.secret.*.json}. Every expectation that depends on the runtime branches on the SDK's
 * own capability probe: with X-Wing a qf2 value decrypts, without it the value fails with {@code
 * unsupported_runtime} and qf1 values on the same mixed keyset keep working. Keys come from the
 * vectors files, never from the machine's env.
 */
class Qf2SecretsClientTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static Map<String, String> keysetEnv;

  @BeforeAll
  static void loadVectors() throws Exception {
    keysetEnv = new HashMap<>();
    for (String file : new String[] {"qf1-vectors.json", "qf2-vectors.json"}) {
      JsonNode v = MAPPER.readTree(Files.readAllBytes(itdRoot().resolve("tests/secrets/" + file)));
      Iterator<Map.Entry<String, JsonNode>> it = v.get("positiveEnv").fields();
      while (it.hasNext()) {
        Map.Entry<String, JsonNode> e = it.next();
        // qf1's QUONFIG_KEYSET_TEST wins: the corpus encrypts to the qf1 vectors' key there.
        keysetEnv.putIfAbsent(e.getKey(), e.getValue().asText());
      }
    }
  }

  private static Path itdRoot() {
    return Paths.get(System.getProperty("user.dir"), "..", "integration-test-data").normalize();
  }

  private static Quonfig client() {
    return new Quonfig(
        Options.builder()
            .datadir(itdRoot().resolve("data/integration-tests").toString())
            .environment("Production")
            .envLookup(k -> Optional.ofNullable(keysetEnv.get(k)))
            .enableQuonfigUserContext(false)
            .disableTelemetry(true)
            .build());
  }

  private static String errorClassOf(Quonfig q, String key) {
    return assertThrows(QuonfigDecryptionException.class, () -> q.getStringOrThrow(key))
        .errorClass();
  }

  @Test
  void aQf2ValueOnAMixedKeysetDecryptsOrIsUnsupportedRuntime() {
    try (Quonfig q = client()) {
      if (Qf2Runtime.xwingAvailable()) {
        assertEquals("sk_test_mixed_keyset_value", q.getString("qf2.secret.mixed", "DEFAULT"));
      } else {
        assertEquals("DEFAULT", q.getString("qf2.secret.mixed", "DEFAULT"));
        QuonfigDecryptionException e =
            assertThrows(
                QuonfigDecryptionException.class, () -> q.getStringOrThrow("qf2.secret.mixed"));
        assertEquals("unsupported_runtime", e.errorClass());
        assertTrue(e.getMessage().contains("ML-KEM-768"), e.getMessage());
        assertFalse(e.getMessage().contains("qf2-priv-"), e.getMessage());
      }
    }
  }

  @Test
  void aQf1ValueOnTheSameMixedKeysetDecryptsOnEveryRuntime() {
    try (Quonfig q = client()) {
      assertEquals("qf1 value, mixed keyset", q.getString("qf2.secret.mixed.legacy", "DEFAULT"));
    }
  }

  @Test
  void errorClassesAreExposedForQf2Values() {
    boolean xwing = Qf2Runtime.xwingAvailable();
    try (Quonfig q = client()) {
      // A qf2 value naming the keyset's qf1 key, or a keyset holding only qf1 keys.
      String lookup = xwing ? "key_not_held" : "unsupported_runtime";
      assertEquals(lookup, errorClassOf(q, "qf2.secret.names.legacy"));
      assertEquals(lookup, errorClassOf(q, "qf2.secret.keyset.legacy.only"));
      // A qf1 value naming the qf2 key: the qf1 path never tries a key of the other format.
      assertEquals("key_not_held", errorClassOf(q, "qf2.secret.legacy.names.pq"));
      // Parse-stage classes win on every runtime (spec 8 step 1 before step 2).
      assertEquals("unsupported_version", errorClassOf(q, "qf2.secret.future.version"));
      assertEquals("malformed", errorClassOf(q, "qf2.secret.kem.top.bit"));
    }
  }
}
