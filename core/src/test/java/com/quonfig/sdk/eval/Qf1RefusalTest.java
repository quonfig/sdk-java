package com.quonfig.sdk.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.KeyAgreement;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * qf1 reads on a runtime whose JCA provider refuses X25519 (spec 5.2, 9.3): every refusal shape
 * fails only that value as {@code decrypt_failed}, names the runtime restriction, carries no
 * library text, is not cached, and never turns into another class. Uses the package-private {@link
 * Qf1Reader.Jca} hook; no global state.
 */
class Qf1RefusalTest {

  private static JsonNode vectors;

  @BeforeAll
  static void load() throws Exception {
    Path p =
        Paths.get(
                System.getProperty("user.dir"),
                "..",
                "integration-test-data",
                "tests",
                "secrets",
                "qf1-vectors.json")
            .normalize();
    vectors = new ObjectMapper().readTree(Files.readAllBytes(p));
  }

  private static Resolver.EnvLookup positiveEnv() {
    JsonNode env = vectors.get("positiveEnv");
    return name -> {
      JsonNode v = env.get(name);
      return v == null ? Optional.empty() : Optional.of(v.asText());
    };
  }

  private static JsonNode positive(int i) {
    return vectors.get("positive").get(i);
  }

  private static void assertRefusal(Qf1Reader.Qf1Exception e) {
    assertEquals(Qf1Reader.ErrorClass.DECRYPT_FAILED, e.errorClass(), e.getMessage());
    assertTrue(e.getMessage().contains("refused"), e.getMessage());
    assertTrue(e.getMessage().contains("FIPS"), e.getMessage());
    assertFalse(e.getMessage().contains(Qf1TestProviders.LIBRARY_TEXT), e.getMessage());
    assertFalse(e.getMessage().contains("not a qf1 private key"), e.getMessage());
    assertNull(e.getCause());
  }

  @ParameterizedTest
  @EnumSource(Qf1TestProviders.Refusal.class)
  void everyRefusalShapeFailsPerValueAsTheRuntimeRestriction(Qf1TestProviders.Refusal r) {
    Qf1Reader reader = new Qf1Reader(positiveEnv(), Qf1TestProviders.refusingJca(r));
    Qf1Reader.Qf1Exception e =
        assertThrows(
            Qf1Reader.Qf1Exception.class,
            () -> reader.decrypt(positive(0).get("ciphertext").asText()));
    assertRefusal(e);
  }

  @Test
  void aMissingAlgorithmIsTheSameOutcome() {
    Qf1Reader.Jca none =
        new Qf1Reader.Jca() {
          @Override
          public KeyAgreement x25519Agreement() throws GeneralSecurityException {
            throw new NoSuchAlgorithmException(Qf1TestProviders.LIBRARY_TEXT);
          }

          @Override
          public KeyFactory xdhFactory() throws GeneralSecurityException {
            throw new NoSuchAlgorithmException(Qf1TestProviders.LIBRARY_TEXT);
          }
        };
    Qf1Reader reader = new Qf1Reader(positiveEnv(), none);
    assertRefusal(
        assertThrows(
            Qf1Reader.Qf1Exception.class,
            () -> reader.decrypt(positive(0).get("ciphertext").asText())));
  }

  @Test
  void aRefusalIsNotCached() throws Exception {
    AtomicBoolean refuse = new AtomicBoolean(true);
    Qf1Reader.Jca refusing =
        Qf1TestProviders.refusingJca(Qf1TestProviders.Refusal.INIT_PROVIDER_EXCEPTION);
    Qf1Reader.Jca toggling =
        new Qf1Reader.Jca() {
          @Override
          public KeyAgreement x25519Agreement() throws GeneralSecurityException {
            return refuse.get()
                ? refusing.x25519Agreement()
                : Qf1Reader.DEFAULT_JCA.x25519Agreement();
          }

          @Override
          public KeyFactory xdhFactory() throws GeneralSecurityException {
            return Qf1Reader.DEFAULT_JCA.xdhFactory();
          }
        };
    Qf1Reader reader = new Qf1Reader(positiveEnv(), toggling);
    String ct = positive(0).get("ciphertext").asText();
    assertRefusal(assertThrows(Qf1Reader.Qf1Exception.class, () -> reader.decrypt(ct)));
    refuse.set(false);
    assertEquals(positive(0).get("plaintext").asText(), reader.decrypt(ct));
  }

  // ----- D2: spec 6.2 order, every entry parsed before any key is derived -----

  @Test
  void aBadEntryIsKeysetInvalidEvenWhenX25519IsRefused() throws Exception {
    String good = vectors.get("positiveEnv").get("QUONFIG_KEYSET_TEST").asText();
    Qf1Reader.Jca refusing =
        Qf1TestProviders.refusingJca(Qf1TestProviders.Refusal.INIT_INVALID_KEY);
    for (String value : List.of(good + ",not-a-key", "not-a-key," + good, good + ", ," + "x")) {
      Qf1Reader.Qf1Exception e =
          assertThrows(
              Qf1Reader.Qf1Exception.class,
              () -> Qf1Reader.parseKeyset("QUONFIG_KEYSET_TEST", value, refusing));
      assertEquals(Qf1Reader.ErrorClass.KEYSET_INVALID, e.errorClass(), value);
    }
    // Through the reader: the env var holds a good entry then a bad one.
    Qf1Reader reader =
        new Qf1Reader(
            n ->
                "QUONFIG_KEYSET_TEST".equals(n)
                    ? Optional.of(good + ",not-a-key")
                    : Optional.empty(),
            refusing);
    assertEquals(
        Qf1Reader.ErrorClass.KEYSET_INVALID,
        assertThrows(
                Qf1Reader.Qf1Exception.class,
                () -> reader.decrypt(positive(0).get("ciphertext").asText()))
            .errorClass());
  }

  // ----- N7: doPhase's InvalidKeyException means small order ONLY for a small-order point -----

  @Test
  void aDoPhaseRejectionOfAnOrdinaryPointIsNotInvalidEphemeralKey() {
    Qf1Reader reader =
        new Qf1Reader(
            positiveEnv(),
            Qf1TestProviders.refusingJca(Qf1TestProviders.Refusal.DO_PHASE_REJECTS_EVERY_POINT));
    Qf1Reader.Qf1Exception e =
        assertThrows(
            Qf1Reader.Qf1Exception.class,
            () -> reader.decrypt(positive(0).get("ciphertext").asText()));
    assertRefusal(e);
  }

  @Test
  void aDoPhaseRejectionOfASmallOrderPointIsInvalidEphemeralKey() {
    // Same rejecting provider, but the keys parse with the default JCA first, so the small-order
    // vectors reach doPhase: their class must still be invalid_ephemeral_key (the reader checks
    // the point itself before trusting the exception).
    Qf1Reader.Jca rejecting =
        Qf1TestProviders.refusingJca(Qf1TestProviders.Refusal.DO_PHASE_REJECTS_EVERY_POINT);
    int n = 0;
    for (JsonNode c : vectors.get("negative")) {
      if (!"invalid_ephemeral_key".equals(c.get("expectedError").asText())) continue;
      JsonNode env = c.get("env");
      String ct = c.get("ciphertext").asText();
      String ks = ct.split(":", -1)[1];
      Qf1Reader.Keyset parsed;
      try {
        parsed = Qf1Reader.parseKeyset(ks, env.get(ks).asText());
      } catch (Qf1Reader.Qf1Exception ex) {
        throw new AssertionError(ex.getMessage());
      }
      Qf1Reader.Keyset viaRejecting =
          new Qf1Reader.Keyset(
              parsed.name, parsed.keys, parsed.skipped, 0, rejecting, XWing.defaultMlKem());
      Qf1Reader.Qf1Exception e =
          assertThrows(Qf1Reader.Qf1Exception.class, () -> viaRejecting.open(Qf1Reader.parse(ct)));
      assertEquals(
          Qf1Reader.ErrorClass.INVALID_EPHEMERAL_KEY, e.errorClass(), c.get("name").asText());
      n++;
    }
    assertEquals(7, n);
  }

  @Test
  void theSmallOrderMembershipTestMatchesTheVectors() {
    byte[] base = new byte[32];
    base[0] = 9;
    assertFalse(Qf1Reader.isSmallOrder(base));
    int n = 0;
    for (JsonNode c : vectors.get("negative")) {
      if (!"invalid_ephemeral_key".equals(c.get("expectedError").asText())) continue;
      byte[] e =
          java.util.Arrays.copyOf(
              java.util.Base64.getUrlDecoder()
                  .decode(c.get("ciphertext").asText().split(":", -1)[3]),
              32);
      assertTrue(Qf1Reader.isSmallOrder(e), c.get("name").asText());
      n++;
    }
    assertEquals(7, n);
    for (JsonNode p : vectors.get("positive")) {
      assertFalse(
          Qf1Reader.isSmallOrder(
              java.util.HexFormat.of().parseHex(p.get("ephemeralPublicKeyHex").asText())));
    }
  }

  // ----- N5: the cache is proven through an injected counting hook, not a global -----

  @Test
  void countingHookSeesOnlyTheEcdhOnACachedRead() throws Exception {
    AtomicLong agreements = new AtomicLong();
    Qf1Reader.Jca counting =
        new Qf1Reader.Jca() {
          @Override
          public KeyAgreement x25519Agreement() throws GeneralSecurityException {
            agreements.incrementAndGet();
            return Qf1Reader.DEFAULT_JCA.x25519Agreement();
          }

          @Override
          public KeyFactory xdhFactory() throws GeneralSecurityException {
            return Qf1Reader.DEFAULT_JCA.xdhFactory();
          }
        };
    Qf1Reader reader = new Qf1Reader(positiveEnv(), counting);
    String ct = positive(0).get("ciphertext").asText();
    reader.decrypt(ct);
    long first = agreements.get();
    reader.decrypt(ct);
    assertEquals(1, agreements.get() - first);
    assertTrue(first >= 2, "first read derives the held key(s) and runs the ECDH: " + first);
  }

  // ----- N4: the keyset cache bound holds under concurrency -----

  @Test
  void theCacheBoundHoldsUnderConcurrentPuts() throws Exception {
    String entry = Qf1TestSeal.mint().privateEntry;
    for (int round = 0; round < 20; round++) {
      Qf1Reader reader = new Qf1Reader(name -> Optional.of(entry));
      ExecutorService pool = Executors.newFixedThreadPool(32);
      CountDownLatch start = new CountDownLatch(1);
      List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
      for (int t = 0; t < 32; t++) {
        int base = t * 10;
        pool.submit(
            () -> {
              try {
                start.await();
                for (int i = 0; i < 10; i++) reader.keyset("QUONFIG_KEYSET_C" + (base + i));
              } catch (Throwable e) {
                errors.add(e);
              }
            });
      }
      start.countDown();
      pool.shutdown();
      assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
      assertEquals(List.of(), errors);
      assertTrue(
          reader.cachedKeysetCount() <= Qf1Reader.MAX_CACHED_KEYSETS,
          "cache grew to " + reader.cachedKeysetCount());
    }
  }

  // ----- D1 through the Resolver: no reader exception can escape -----

  @Test
  void anUnexpectedReaderErrorBecomesTheUnableToDecryptOutcomeWithoutItsText() throws Exception {
    Qf1Reader.Jca broken =
        new Qf1Reader.Jca() {
          @Override
          public KeyAgreement x25519Agreement() {
            throw new IllegalStateException(Qf1TestProviders.LIBRARY_TEXT);
          }

          @Override
          public KeyFactory xdhFactory() throws GeneralSecurityException {
            return Qf1Reader.DEFAULT_JCA.xdhFactory();
          }
        };
    Resolver r = new Resolver(new Qf1Reader(positiveEnv(), broken), positiveEnv());
    ConfigRow cfg =
        new ConfigRow(
            "s",
            "s",
            ConfigType.SECRET,
            ValueType.STRING,
            false,
            new RuleSet(Collections.emptyList()),
            Collections.emptyList());
    ResolverException ex =
        assertThrows(
            ResolverException.class,
            () ->
                r.resolve(
                    new Value(ValueType.STRING, positive(0).get("ciphertext").asText(), true),
                    cfg,
                    "",
                    new ContextSet()));
    assertEquals(ResolverException.Kind.UNABLE_TO_DECRYPT, ex.kind());
    assertTrue(ex.getMessage().startsWith("qf1 decrypt_failed: "), ex.getMessage());
    assertFalse(ex.getMessage().contains(Qf1TestProviders.LIBRARY_TEXT), ex.getMessage());
    assertNull(ex.getCause());
  }
}
