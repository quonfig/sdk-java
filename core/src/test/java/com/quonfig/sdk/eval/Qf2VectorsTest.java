package com.quonfig.sdk.eval;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Drives the qf2 (X-Wing) read path with the qf2 known-answer vectors (qf2 spec 14), read from the
 * sibling integration-test-data checkout ({@code tests/secrets/qf2-vectors.json}). No key material
 * is written in this file: every private key entry comes from the vectors file at run time.
 *
 * <p>Cases that need X-Wing run only where the runtime's capability probe (qf2 spec 9.4) says yes.
 * On a JDK of feature version 24 or later the probe MUST say yes, so a broken probe can never turn
 * this suite into a silent skip on the runtime CI uses to check it.
 */
class Qf2VectorsTest {

  private static final HexFormat HEX = HexFormat.of();
  static JsonNode vectors;

  @BeforeAll
  static void load() throws Exception {
    Path p =
        Paths.get(
                System.getProperty("user.dir"),
                "..",
                "integration-test-data",
                "tests",
                "secrets",
                "qf2-vectors.json")
            .normalize();
    assertTrue(Files.isRegularFile(p), "qf2 vectors not found at " + p);
    vectors = new ObjectMapper().readTree(Files.readAllBytes(p));
    assertEquals("qf2", vectors.get("format").asText());
  }

  /** Skips on a runtime without X-Wing; fails instead on JDK 24+, where it must be available. */
  static void requireXWing() {
    if (Runtime.version().feature() >= 24) {
      assertTrue(XWing.available(), "JDK 24+ must pass the X-Wing capability probe");
    }
    Assumptions.assumeTrue(XWing.available(), "this runtime cannot perform X-Wing");
  }

  static byte[] hex(JsonNode n) {
    return HEX.parseHex(n.asText());
  }

  static List<JsonNode> list(String member) {
    List<JsonNode> out = new ArrayList<>();
    vectors.get(member).forEach(out::add);
    return out;
  }

  // ----- constants -----

  @Test
  void constantsMatchTheSpec() {
    JsonNode c = vectors.get("constants");
    assertEquals(c.get("hkdfInfoHex").asText(), HEX.formatHex(XWing.HKDF_INFO));
    assertEquals(c.get("xwingLabelHex").asText(), HEX.formatHex(XWing.LABEL));
    assertEquals(c.get("publicKeyLength").asInt(), XWing.PUBLIC_KEY_LENGTH);
    assertEquals(c.get("kemCiphertextLength").asInt(), XWing.CIPHERTEXT_LENGTH);
    assertEquals(c.get("minPayloadLength").asInt(), XWing.CIPHERTEXT_LENGTH + 16);
    assertEquals(c.get("keysetNamePattern").asText(), Qf1Reader.KEYSET_NAME_PATTERN);
  }

  // ----- SHAKE256 (pure Java; the JDK's SHAKE256 digest stops at 64 bytes) -----

  @Test
  void shake256MatchesTheFips202EmptyInputVector() {
    // FIPS 202 / NIST CAVP: SHAKE256("") first 32 bytes.
    assertEquals(
        "46b9dd2b0ba88d13233b3feb743eeb243fcd52ea62b81b82b50c27646ed5762f",
        HEX.formatHex(Shake256.digest(new byte[0], 32)));
  }

  @Test
  void shake256AgreesWithTheJdkAcrossBlockBoundaries() throws Exception {
    MessageDigest jdk;
    try {
      jdk = MessageDigest.getInstance("SHAKE256-512");
    } catch (java.security.NoSuchAlgorithmException e) {
      Assumptions.abort("this JDK has no SHAKE256-512 digest to compare with");
      return;
    }
    for (int len : new int[] {0, 1, 135, 136, 137, 271, 272, 273, 1000}) {
      byte[] in = new byte[len];
      for (int i = 0; i < len; i++) in[i] = (byte) (i * 7 + 3);
      byte[] want = jdk.digest(in);
      assertArrayEquals(want, Shake256.digest(in, 64), "length " + len);
      // A longer output starts with the shorter one (an XOF), across the 136-byte rate.
      byte[] longer = Shake256.digest(in, 300);
      assertArrayEquals(want, Arrays.copyOf(longer, 64), "prefix, length " + len);
    }
  }

  @Test
  void seedExpansionMatchesEveryVectorKey() throws Exception {
    for (JsonNode ks : vectors.get("keysets")) {
      for (JsonNode k : ks.get("keys")) {
        if (!"qf2".equals(k.get("version").asText())) continue;
        byte[] seed = XWing.parsePrivateKeyEntry(k.get("privateKeyEntry").asText());
        assertEquals(k.get("privateKeyHex").asText(), HEX.formatHex(seed));
        assertEquals(k.get("expandedSeedHex").asText(), HEX.formatHex(XWing.expand(seed)));
      }
    }
  }

  // ----- X-Wing alone: the draft's three vectors -----

  @TestFactory
  Stream<DynamicTest> xwingDraftVectors() {
    List<JsonNode> checks = list("xwingChecks");
    assertEquals(3, checks.size());
    return checks.stream()
        .map(
            c ->
                DynamicTest.dynamicTest(
                    "xwing draft vector " + c.get("seedHex").asText().substring(0, 8),
                    () -> {
                      requireXWing();
                      XWing.Key key = XWing.keyFromSeed(hex(c.get("seedHex")));
                      assertEquals(c.get("publicKeyHex").asText(), HEX.formatHex(key.publicKey));
                      XWing.Shared ss = XWing.decapsulate(key, hex(c.get("ciphertextHex")));
                      assertEquals(c.get("sharedSecretHex").asText(), HEX.formatHex(ss.combined));
                    }));
  }

  // ----- keys: entry -> seed -> public key -> fingerprint -----

  @TestFactory
  Stream<DynamicTest> vectorKeysDeriveTheirPublicKeyAndFingerprint() {
    List<DynamicTest> out = new ArrayList<>();
    for (JsonNode ks : vectors.get("keysets")) {
      for (JsonNode k : ks.get("keys")) {
        if (!"qf2".equals(k.get("version").asText())) continue;
        out.add(
            DynamicTest.dynamicTest(
                k.get("label").asText(),
                () -> {
                  requireXWing();
                  XWing.Key key =
                      XWing.keyFromSeed(
                          XWing.parsePrivateKeyEntry(k.get("privateKeyEntry").asText()));
                  assertEquals(k.get("publicKeyHex").asText(), HEX.formatHex(key.publicKey));
                  assertEquals(k.get("fingerprint").asText(), Qf1Reader.fingerprint(key.publicKey));
                }));
      }
    }
    assertEquals(2, out.size());
    return out.stream();
  }

  // ----- positive: every intermediate -----

  @TestFactory
  Stream<DynamicTest> positiveIntermediates() {
    List<JsonNode> cases = list("positive");
    assertEquals(7, cases.size(), "vector count changed: review new cases");
    return cases.stream()
        .map(
            p ->
                DynamicTest.dynamicTest(
                    p.get("name").asText(),
                    () -> {
                      requireXWing();
                      XWing.Key key =
                          XWing.keyFromSeed(
                              XWing.parsePrivateKeyEntry(
                                  p.get("recipientPrivateKeyEntry").asText()));
                      assertEquals(
                          p.get("recipientPublicKeyHex").asText(), HEX.formatHex(key.publicKey));
                      assertEquals(
                          p.get("fingerprint").asText(), Qf1Reader.fingerprint(key.publicKey));

                      byte[] ct = hex(p.get("kemCiphertextHex"));
                      XWing.Shared ss = XWing.decapsulate(key, ct);
                      assertEquals(p.get("mlkemSharedSecretHex").asText(), HEX.formatHex(ss.mlkem));
                      assertEquals(
                          p.get("x25519SharedSecretHex").asText(), HEX.formatHex(ss.x25519));
                      assertEquals(p.get("sharedSecretHex").asText(), HEX.formatHex(ss.combined));

                      byte[] salt = XWing.concat(ct, key.publicKey);
                      assertEquals(2336, salt.length);
                      assertEquals(
                          p.get("hkdfSaltSha256Hex").asText(),
                          HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(salt)));
                      byte[] prk = Qf1Reader.hkdfExtract(salt, ss.combined);
                      assertEquals(p.get("prkHex").asText(), HEX.formatHex(prk));
                      byte[] okm =
                          Qf1Reader.deriveOkm(ss.combined, ct, key.publicKey, XWing.HKDF_INFO);
                      assertEquals(p.get("okmHex").asText(), HEX.formatHex(okm));
                      assertEquals(p.get("aesKeyHex").asText(), HEX.formatHex(okm, 0, 32));
                      assertEquals(p.get("nonceHex").asText(), HEX.formatHex(okm, 32, 44));

                      String aad = p.get("aadAscii").asText();
                      assertEquals(
                          "qf2:"
                              + p.get("keyset").asText()
                              + ":"
                              + p.get("fingerprint").asText()
                              + ":",
                          aad);
                      byte[] plain =
                          Qf1Reader.gcmOpen(
                              okm,
                              aad.getBytes(StandardCharsets.US_ASCII),
                              hex(p.get("ciphertextAndTagHex")));
                      assertEquals(p.get("plaintextHex").asText(), HEX.formatHex(plain));

                      byte[] payload = XWing.concat(ct, hex(p.get("ciphertextAndTagHex")));
                      assertEquals(
                          p.get("payloadSha256Hex").asText(),
                          HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(payload)));
                      String field = p.get("ciphertext").asText().split(":", -1)[3];
                      assertArrayEquals(payload, Qf1Reader.decodeBase64url(field));
                    }));
  }
}
