package com.quonfig.sdk.eval;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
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

  // ----- the reader: decrypt, dispatching on the value's prefix (spec 8) -----

  static Resolver.EnvLookup envOf(JsonNode env) {
    return name -> {
      JsonNode v = env == null ? null : env.get(name);
      return v == null || v.isNull() ? Optional.empty() : Optional.of(v.asText());
    };
  }

  /**
   * The error prefix for a value: {@code qf2 } for a qf2 string, else the qf1 path's {@code qf1 }.
   */
  static String prefixOf(String value) {
    return value.startsWith("qf2:") ? "qf2 " : "qf1 ";
  }

  @TestFactory
  Stream<DynamicTest> positiveDecrypts() {
    return list("positive").stream()
        .map(
            p ->
                DynamicTest.dynamicTest(
                    p.get("name").asText(),
                    () -> {
                      requireXWing();
                      Qf1Reader reader = new Qf1Reader(envOf(vectors.get("positiveEnv")));
                      String out = reader.decrypt(p.get("ciphertext").asText());
                      assertEquals(p.get("plaintext").asText(), out);
                      assertEquals(
                          p.get("plaintextHex").asText(),
                          HEX.formatHex(out.getBytes(StandardCharsets.UTF_8)));
                    }));
  }

  @TestFactory
  Stream<DynamicTest> decryptOnly() {
    List<JsonNode> cases = list("decryptOnly");
    assertEquals(4, cases.size(), "vector count changed: review new cases");
    return cases.stream()
        .map(
            d ->
                DynamicTest.dynamicTest(
                    d.get("name").asText(),
                    () -> {
                      if (d.get("ciphertext").asText().startsWith("qf2:")) requireXWing();
                      String out =
                          new Qf1Reader(envOf(d.get("env"))).decrypt(d.get("ciphertext").asText());
                      assertEquals(d.get("plaintext").asText(), out);
                      assertEquals(
                          d.get("plaintextHex").asText(),
                          HEX.formatHex(out.getBytes(StandardCharsets.UTF_8)));
                    }));
  }

  @TestFactory
  Stream<DynamicTest> negatives() {
    List<JsonNode> cases = list("negative");
    assertEquals(25, cases.size(), "vector count changed: review new cases");
    assertEquals(11, cases.stream().filter(c -> c.get("mustReject").asBoolean()).count());
    return cases.stream()
        .map(
            n ->
                DynamicTest.dynamicTest(
                    n.get("name").asText()
                        + (n.get("mustReject").asBoolean() ? " [mustReject]" : ""),
                    () -> {
                      String value = n.get("ciphertext").asText();
                      if (value.startsWith("qf2:")) requireXWing();
                      Qf1Reader reader = new Qf1Reader(envOf(n.get("env")));
                      Qf1Reader.Qf1Exception e =
                          assertThrows(Qf1Reader.Qf1Exception.class, () -> reader.decrypt(value));
                      String expected = n.get("expectedError").asText();
                      assertEquals(expected, e.errorClass().wireName(), e.getMessage());
                      assertTrue(
                          e.getMessage().startsWith(prefixOf(value) + expected + ": "),
                          e.getMessage());
                      Qf1VectorsTest.assertNoLeak(e, n.get("env"), value);
                    }));
  }

  // ----- key entries and env values (6.1, 6.2); readers never parse public entries -----

  /** Fingerprint to version ({@code qf1} or {@code qf2}) of every key in the vector keysets. */
  static Map<String, String> versionByFingerprint() {
    Map<String, String> out = new HashMap<>();
    for (JsonNode ks : vectors.get("keysets")) {
      for (JsonNode k : ks.get("keys")) {
        out.put(k.get("fingerprint").asText(), k.get("version").asText());
      }
    }
    return out;
  }

  @TestFactory
  Stream<DynamicTest> keyEntryCases() {
    List<DynamicTest> out = new ArrayList<>();
    for (JsonNode c : list("keyEntryCases")) {
      String kind = c.get("kind").asText();
      if ("publicKeyEntry".equals(kind)) continue; // readers never parse public entries
      out.add(
          DynamicTest.dynamicTest(
              kind + ": " + c.get("name").asText(),
              () -> {
                String input = c.get("input").asText();
                if ("privateKeyEntry".equals(kind)) {
                  if (c.has("expectedHex")) {
                    assertEquals(
                        c.get("expectedHex").asText(),
                        HEX.formatHex(XWing.parsePrivateKeyEntry(input)));
                  } else {
                    Qf1Reader.Qf1Exception e =
                        assertThrows(
                            Qf1Reader.Qf1Exception.class, () -> XWing.parsePrivateKeyEntry(input));
                    assertEquals(c.get("expectedError").asText(), e.errorClass().wireName());
                    assertFalse(e.getMessage().contains(input));
                  }
                } else if ("envValue".equals(kind)) {
                  String ks = c.get("keyset").asText();
                  if (c.has("expectedFingerprints")) {
                    requireXWing();
                    Qf1Reader.Keyset parsed = Qf1Reader.parseKeyset(ks, input);
                    TreeSet<String> want = new TreeSet<>();
                    c.get("expectedFingerprints").forEach(f -> want.add(f.asText()));
                    assertEquals(new ArrayList<>(want), parsed.fingerprints());
                    List<String> wantSkipped = new ArrayList<>();
                    if (c.has("expectedSkipped")) {
                      c.get("expectedSkipped")
                          .forEach(
                              s ->
                                  wantSkipped.add(
                                      s.get("position").asInt() + ":" + s.get("version").asText()));
                    }
                    List<String> gotSkipped = new ArrayList<>();
                    parsed.skipped().forEach(s -> gotSkipped.add(s.position() + ":" + s.version()));
                    assertEquals(wantSkipped, gotSkipped);
                    assertEquals(0, parsed.heldNotUsable());
                  } else {
                    if (c.get("name").asText().contains("collision")) requireXWing();
                    Qf1Reader.Qf1Exception e =
                        assertThrows(
                            Qf1Reader.Qf1Exception.class, () -> Qf1Reader.parseKeyset(ks, input));
                    assertEquals(c.get("expectedError").asText(), e.errorClass().wireName());
                    assertTrue(e.getMessage().contains(ks), e.getMessage());
                    Qf1VectorsTest.assertNoEnvLeak(e.getMessage(), input);
                  }
                } else {
                  fail("unknown keyEntryCases kind " + kind);
                }
              }));
    }
    assertEquals(14, out.size());
    return out.stream();
  }

  // ----- a runtime without X-Wing (9.4), forced by the probe seam: runs on every JDK -----

  @TestFactory
  Stream<DynamicTest> withoutXWingEveryQf2ValueIsUnsupportedRuntimeAfterParsing() {
    List<JsonNode> all = new ArrayList<>();
    all.addAll(list("positive"));
    all.addAll(list("decryptOnly"));
    all.addAll(list("negative"));
    return all.stream()
        .filter(c -> c.get("ciphertext").asText().startsWith("qf2:"))
        .map(
            c ->
                DynamicTest.dynamicTest(
                    c.get("name").asText(),
                    () -> {
                      String value = c.get("ciphertext").asText();
                      List<String> read = new ArrayList<>();
                      JsonNode env = c.has("env") ? c.get("env") : vectors.get("positiveEnv");
                      Resolver.EnvLookup counting =
                          name -> {
                            read.add(name);
                            return envOf(env).lookup(name);
                          };
                      Qf1Reader.Qf1Exception e =
                          assertThrows(
                              Qf1Reader.Qf1Exception.class,
                              () -> Qf1Reader.withoutXWing(counting).decrypt(value));
                      // Spec 8: parse first (its classes win), then unsupported_runtime, before
                      // any env var is read.
                      String want;
                      try {
                        Qf1Reader.parseQf2(value);
                        want = "unsupported_runtime";
                      } catch (Qf1Reader.Qf1Exception parseError) {
                        want = parseError.errorClass().wireName();
                      }
                      assertEquals(want, e.errorClass().wireName(), e.getMessage());
                      assertTrue(e.getMessage().startsWith("qf2 " + want + ": "), e.getMessage());
                      assertEquals(List.of(), read, "no env var is read");
                      Qf1VectorsTest.assertNoLeak(e, env, value);
                    }));
  }

  @Test
  void unsupportedRuntimeNamesWhatIsMissingTheVersionThatHasItAndTheKey() {
    JsonNode p = list("positive").get(0);
    Qf1Reader.Qf1Exception e =
        assertThrows(
            Qf1Reader.Qf1Exception.class,
            () ->
                Qf1Reader.withoutXWing(envOf(vectors.get("positiveEnv")))
                    .decrypt(p.get("ciphertext").asText()));
    String m = e.getMessage();
    assertTrue(m.startsWith("qf2 unsupported_runtime: value is encrypted to "), m);
    assertTrue(
        m.contains(p.get("keyset").asText() + " fingerprint " + p.get("fingerprint").asText()), m);
    assertTrue(m.contains("ML-KEM-768"), m);
    assertTrue(m.contains("Java 24 or later"), m);
    assertTrue(m.contains("running Java " + System.getProperty("java.version")), m);
  }

  @Test
  void withoutXWingAQf1ValueStillDecryptsBesideAHeldButNotUsableQf2Entry() throws Exception {
    JsonNode d =
        list("decryptOnly").stream()
            .filter(c -> "qf1-value-in-mixed-keyset".equals(c.get("name").asText()))
            .findFirst()
            .orElseThrow();
    List<String> warnings = new ArrayList<>();
    Qf1Reader reader = Qf1Reader.withoutXWing(envOf(d.get("env")), warnings::add);
    assertEquals(d.get("plaintext").asText(), reader.decrypt(d.get("ciphertext").asText()));
    assertEquals(List.of(), warnings, "a held-but-not-usable entry emits no warning (6.2)");
  }

  @TestFactory
  Stream<DynamicTest> withoutXWingQf2EntriesAreFormCheckedAndHeldNotUsable() {
    Map<String, String> versions = versionByFingerprint();
    List<DynamicTest> out = new ArrayList<>();
    for (JsonNode c : list("keyEntryCases")) {
      if (!"envValue".equals(c.get("kind").asText())) continue;
      out.add(
          DynamicTest.dynamicTest(
              c.get("name").asText(),
              () -> {
                String ks = c.get("keyset").asText();
                String input = c.get("input").asText();
                boolean collision = c.get("name").asText().contains("collision");
                if (c.has("expectedFingerprints") || collision) {
                  // Only qf1 keys are derived; each qf2 entry is kept as held, not usable, and
                  // left out of the collision check, so the cross-format collision parses.
                  Qf1Reader.Keyset parsed = Qf1Reader.parseKeyset(ks, input, (XWing.MlKem) null);
                  List<String> qf1Fps = new ArrayList<>();
                  if (c.has("expectedFingerprints")) {
                    c.get("expectedFingerprints")
                        .forEach(
                            f -> {
                              if ("qf1".equals(versions.get(f.asText()))) qf1Fps.add(f.asText());
                            });
                  } else {
                    qf1Fps.add("c169acfd");
                  }
                  assertEquals(new ArrayList<>(new TreeSet<>(qf1Fps)), parsed.fingerprints());
                  long qf2Entries =
                      Arrays.stream(input.split(","))
                          .map(Qf1Reader::stripEnvWhitespace)
                          .filter(x -> x.startsWith("qf2-priv-"))
                          .distinct()
                          .count();
                  assertEquals(qf2Entries, parsed.heldNotUsable());
                } else {
                  Qf1Reader.Qf1Exception e =
                      assertThrows(
                          Qf1Reader.Qf1Exception.class,
                          () -> Qf1Reader.parseKeyset(ks, input, (XWing.MlKem) null));
                  assertEquals(c.get("expectedError").asText(), e.errorClass().wireName());
                }
              }));
    }
    assertEquals(10, out.size());
    return out.stream();
  }

  // ----- error text (9.2) and lookup by keyset + format + fingerprint -----

  @Test
  void keyNotHeldListsEveryHeldFingerprintMarkedWithItsFormat() {
    requireXWing();
    JsonNode n = negativeNamed("fingerprint-names-a-qf1-key");
    Qf1Reader.Qf1Exception e =
        assertThrows(
            Qf1Reader.Qf1Exception.class,
            () -> new Qf1Reader(envOf(n.get("env"))).decrypt(n.get("ciphertext").asText()));
    assertTrue(
        e.getMessage().endsWith("fingerprints [b0e76c9b (qf2) b3f48931 (qf1)]"), e.getMessage());
    // The other direction: a qf1 value naming the qf2 key is key_not_held on the qf1 path.
    JsonNode q = negativeNamed("qf1-value-fingerprint-names-a-qf2-key");
    e =
        assertThrows(
            Qf1Reader.Qf1Exception.class,
            () -> new Qf1Reader(envOf(q.get("env"))).decrypt(q.get("ciphertext").asText()));
    assertTrue(e.getMessage().startsWith("qf1 key_not_held: "), e.getMessage());
    assertTrue(
        e.getMessage().endsWith("fingerprints [b0e76c9b (qf2) b3f48931 (qf1)]"), e.getMessage());
  }

  @Test
  void aQf1AndAQf2ValueShareOneParsedKeysetCacheEntry() throws Exception {
    requireXWing();
    JsonNode qf2 =
        list("positive").stream()
            .filter(c -> "mixed-keyset-qf2-key".equals(c.get("name").asText()))
            .findFirst()
            .orElseThrow();
    JsonNode qf1 =
        list("decryptOnly").stream()
            .filter(c -> "qf1-value-in-mixed-keyset".equals(c.get("name").asText()))
            .findFirst()
            .orElseThrow();
    Qf1Reader reader = new Qf1Reader(envOf(vectors.get("positiveEnv")));
    assertEquals(qf2.get("plaintext").asText(), reader.decrypt(qf2.get("ciphertext").asText()));
    assertEquals(qf1.get("plaintext").asText(), reader.decrypt(qf1.get("ciphertext").asText()));
    assertEquals(1, reader.cachedKeysetCount());
  }

  @Test
  void aQf2ParserGivenAnotherVersionSaysUnsupportedVersion() {
    String payload = list("positive").get(0).get("ciphertext").asText().split(":", -1)[3];
    for (String v : List.of("qf1:", "qf3:", "qf10:")) {
      Qf1Reader.Qf1Exception e =
          assertThrows(
              Qf1Reader.Qf1Exception.class,
              () -> Qf1Reader.parseQf2(v + "QUONFIG_KEYSET_TEST:65b39b9c:" + payload));
      assertEquals(Qf1Reader.ErrorClass.UNSUPPORTED_VERSION, e.errorClass(), v);
    }
  }

  static JsonNode negativeNamed(String name) {
    return list("negative").stream()
        .filter(c -> name.equals(c.get("name").asText()))
        .findFirst()
        .orElseThrow();
  }
}
