package com.quonfig.sdk.eval;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.SecretKey;

/**
 * X-Wing ({@code draft-connolly-cfrg-xwing-kem-11}) as the qf2 secret format uses it, read side
 * only: key expansion from the 32-byte seed, decapsulation, and the combiner (qf2 spec 5.2).
 *
 * <p>Spec: {@code project/plans/secrets-qf2-spec.md}; section numbers in comments refer to it.
 *
 * <p>ML-KEM-768 comes from the JDK ({@code KeyPairGenerator}/{@code KEM} "ML-KEM-768", JDK 24 and
 * later, and some older updates with a backport, such as Temurin 17.0.21). The SDK compiles for and
 * runs on Java 17, so {@code javax.crypto.KEM} (Java 21) is reached by reflection, and whether this
 * runtime can do X-Wing is decided once per process by {@link #available()}: a known-answer probe
 * of the primitives, never a version comparison (9.4). On a runtime that fails the probe every qf2
 * value is {@code unsupported_runtime} and nothing else changes; qf1 keeps working.
 *
 * <p>The JDK cannot hand back the public key of an ML-KEM private key imported from a seed, so the
 * key pair is generated with {@code KeyPairGenerator} from a {@link SecureRandom} that returns
 * exactly the 64-byte seed {@code d || z} (FIPS 203 ML-KEM.KeyGen draws {@code d} then {@code z}).
 * The probe checks the resulting public key against a known answer, so a JDK that draws its
 * randomness any other way fails the probe instead of producing wrong keys.
 */
final class XWing {

  private XWing() {}

  static final int SEED_LENGTH = 32;
  static final int MLKEM_PUBLIC_KEY_LENGTH = 1184;
  static final int MLKEM_CIPHERTEXT_LENGTH = 1088;
  static final int X25519_LENGTH = 32;
  static final int PUBLIC_KEY_LENGTH = MLKEM_PUBLIC_KEY_LENGTH + X25519_LENGTH; // 1216
  static final int CIPHERTEXT_LENGTH = MLKEM_CIPHERTEXT_LENGTH + X25519_LENGTH; // 1120

  /** The X-Wing combiner label, ASCII {@code \.//^\} (5.1). */
  static final byte[] LABEL = {0x5c, 0x2e, 0x2f, 0x2f, 0x5e, 0x5c};

  /** HKDF info for qf2 (5.1). */
  static final byte[] HKDF_INFO = "quonfig.com/qf2/X-Wing".getBytes(StandardCharsets.US_ASCII);

  static final String PRIVATE_KEY_PREFIX = "qf2-priv-";

  // -----------------------------------------------------------------------------------------------
  // ML-KEM-768 seam
  // -----------------------------------------------------------------------------------------------

  /** An ML-KEM-768 decapsulation key and its raw 1184-byte encapsulation key. */
  static final class MlKemKey {
    final PrivateKey privateKey;
    final byte[] publicKey;

    MlKemKey(PrivateKey privateKey, byte[] publicKey) {
      this.privateKey = privateKey;
      this.publicKey = publicKey;
    }
  }

  /**
   * Where the reader gets ML-KEM-768. Package-private hook: production uses the JDK through {@link
   * #defaultMlKem()}; tests can pass {@code null} to a reader to force "this runtime cannot do
   * X-Wing" (9.4), with no mutable global state.
   */
  interface MlKem {
    /** ML-KEM-768.KeyGen from the 64-byte seed {@code d || z}. */
    MlKemKey keyFromSeed(byte[] dz) throws GeneralSecurityException;

    /** ML-KEM-768.Decaps; never fails for a 1088-byte ciphertext (implicit rejection, 5.2). */
    byte[] decapsulate(PrivateKey key, byte[] ciphertext) throws GeneralSecurityException;
  }

  /**
   * The JDK's ML-KEM-768 (JDK 24+, or a backport), with {@code javax.crypto.KEM} reached by
   * reflection.
   */
  static final class JdkMlKem implements MlKem {
    /** DER prefix of an X.509 SubjectPublicKeyInfo holding a 1184-byte ML-KEM-768 key. */
    private static final byte[] SPKI_PREFIX =
        HexFormat.of().parseHex("308204b2300b0609608648016503040402038204a100");

    private final Method kemGetInstance;
    private final Method newDecapsulator;
    private final Method decapsulate;

    JdkMlKem() throws ReflectiveOperationException {
      Class<?> kem = Class.forName("javax.crypto.KEM");
      Class<?> decapsulator = Class.forName("javax.crypto.KEM$Decapsulator");
      kemGetInstance = kem.getMethod("getInstance", String.class);
      newDecapsulator = kem.getMethod("newDecapsulator", PrivateKey.class);
      decapsulate = decapsulator.getMethod("decapsulate", byte[].class);
    }

    @Override
    public MlKemKey keyFromSeed(byte[] dz) throws GeneralSecurityException {
      SeedRandom random = new SeedRandom(dz);
      KeyPairGenerator g = KeyPairGenerator.getInstance("ML-KEM-768");
      g.initialize(new NamedParameterSpec("ML-KEM-768"), random);
      KeyPair kp = g.generateKeyPair();
      if (!random.consumedExactly()) {
        throw new GeneralSecurityException("ML-KEM-768 key generation did not use the seed");
      }
      byte[] spki = kp.getPublic().getEncoded();
      if (spki == null
          || spki.length != SPKI_PREFIX.length + MLKEM_PUBLIC_KEY_LENGTH
          || !Arrays.equals(spki, 0, SPKI_PREFIX.length, SPKI_PREFIX, 0, SPKI_PREFIX.length)) {
        throw new GeneralSecurityException("unexpected ML-KEM-768 public key encoding");
      }
      return new MlKemKey(
          kp.getPrivate(), Arrays.copyOfRange(spki, SPKI_PREFIX.length, spki.length));
    }

    @Override
    public byte[] decapsulate(PrivateKey key, byte[] ciphertext) throws GeneralSecurityException {
      try {
        Object kem = kemGetInstance.invoke(null, "ML-KEM-768");
        Object d = newDecapsulator.invoke(kem, key);
        SecretKey ss = (SecretKey) decapsulate.invoke(d, (Object) ciphertext);
        byte[] out = ss.getEncoded();
        if (out == null || out.length != 32) {
          throw new GeneralSecurityException("unexpected ML-KEM-768 shared secret");
        }
        return out;
      } catch (InvocationTargetException e) {
        Throwable c = e.getCause();
        if (c instanceof GeneralSecurityException) throw (GeneralSecurityException) c;
        if (c instanceof RuntimeException) throw (RuntimeException) c;
        throw new GeneralSecurityException("ML-KEM-768 decapsulation failed");
      } catch (IllegalAccessException e) {
        throw new GeneralSecurityException("ML-KEM-768 decapsulation is not accessible");
      }
    }
  }

  /**
   * A {@link SecureRandom} that returns exactly the given bytes, once, and then refuses. Used only
   * to hand ML-KEM key generation its seed; never a source of randomness.
   */
  private static final class SeedRandom extends SecureRandom {
    private static final long serialVersionUID = 1L;
    private final transient byte[] seed;
    private int used;

    SeedRandom(byte[] seed) {
      this.seed = seed.clone();
    }

    @Override
    public void nextBytes(byte[] out) {
      if (used + out.length > seed.length) {
        throw new IllegalStateException("seed exhausted");
      }
      System.arraycopy(seed, used, out, 0, out.length);
      used += out.length;
      if (used == seed.length) Arrays.fill(seed, (byte) 0);
    }

    boolean consumedExactly() {
      return used == seed.length;
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Capability probe (9.4)
  // -----------------------------------------------------------------------------------------------

  /**
   * Probe seed: the first X-Wing draft test vector's seed (a public test value from Appendix C of
   * the draft; it protects nothing), with the SHA-256 of the ML-KEM-768 public key it must give.
   */
  private static final byte[] PROBE_SEED =
      HexFormat.of().parseHex("7f9c2ba4e88f827d616045507605853ed73b8093f6efbc88eb1a6eacfa66ef26");

  private static final byte[] PROBE_MLKEM_PUBLIC_SHA256 =
      HexFormat.of().parseHex("5a2d6b4ef8e254cbd147fc2434e4979bd82e010ef9624cc5a457dc517c365e7a");

  /** Runs the probe once, on first use, per process. */
  private static final class Probe {
    static final MlKem RESULT = probe();
  }

  /** Whether this runtime can perform X-Wing (9.4). Decided once per process. */
  static boolean available() {
    return Probe.RESULT != null;
  }

  /** The JDK's ML-KEM-768 when the probe passed, else {@code null}. */
  static MlKem defaultMlKem() {
    return Probe.RESULT;
  }

  private static MlKem probe() {
    try {
      MlKem candidate = new JdkMlKem();
      return passesProbe(candidate) ? candidate : null;
    } catch (ReflectiveOperationException | LinkageError e) {
      return null; // no javax.crypto.KEM: Java 20 or earlier
    }
  }

  /**
   * Known-answer probe of every primitive a reader needs: SHA3-256, ML-KEM-768 key generation from
   * a seed (checked against the known public key) and decapsulation (checked by implicit rejection:
   * decapsulating 1088 zero bytes must give {@code SHAKE256(z || c, 32)}, FIPS 203). Any exception
   * is a "no".
   */
  static boolean passesProbe(MlKem candidate) {
    try {
      MessageDigest.getInstance("SHA3-256");
      byte[] expanded = expand(PROBE_SEED);
      MlKemKey key = candidate.keyFromSeed(Arrays.copyOfRange(expanded, 0, 64));
      byte[] pkHash = MessageDigest.getInstance("SHA-256").digest(key.publicKey);
      if (!MessageDigest.isEqual(pkHash, PROBE_MLKEM_PUBLIC_SHA256)) return false;
      byte[] zero = new byte[MLKEM_CIPHERTEXT_LENGTH];
      byte[] rejected = candidate.decapsulate(key.privateKey, zero);
      byte[] want = Shake256.digest(concat(Arrays.copyOfRange(expanded, 32, 64), zero), 32);
      return MessageDigest.isEqual(rejected, want);
    } catch (Exception | LinkageError e) {
      return false;
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Keys (5.2, 6.1)
  // -----------------------------------------------------------------------------------------------

  /**
   * Parses {@code qf2-priv-} + 43 canonical base64url characters into the 32-byte seed (6.1). Any
   * 32 bytes are a valid seed. The caller should zero the result when done.
   */
  static byte[] parsePrivateKeyEntry(String s) throws Qf1Reader.Qf1Exception {
    if (!s.startsWith(PRIVATE_KEY_PREFIX) || s.length() != PRIVATE_KEY_PREFIX.length() + 43) {
      throw new Qf1Reader.Qf1Exception(
          "qf2", Qf1Reader.ErrorClass.INVALID_KEY_ENTRY, "not a qf2 private key entry");
    }
    byte[] b = Qf1Reader.decodeBase64url(s.substring(PRIVATE_KEY_PREFIX.length()));
    if (b == null || b.length != SEED_LENGTH) {
      if (b != null) Arrays.fill(b, (byte) 0);
      throw new Qf1Reader.Qf1Exception(
          "qf2", Qf1Reader.ErrorClass.INVALID_KEY_ENTRY, "not a qf2 private key entry");
    }
    return b;
  }

  /** {@code SHAKE256(seed, 96)}: ML-KEM {@code d || z}, then the X25519 scalar. */
  static byte[] expand(byte[] seed) {
    return Shake256.digest(seed, 96);
  }

  /** An expanded X-Wing private key and its 1216-byte public key {@code pk_M || pk_X}. */
  static final class Key {
    final PrivateKey mlkem;
    final PrivateKey x25519;
    final byte[] pkX;
    final byte[] publicKey;

    Key(PrivateKey mlkem, PrivateKey x25519, byte[] pkX, byte[] publicKey) {
      this.mlkem = mlkem;
      this.x25519 = x25519;
      this.pkX = pkX;
      this.publicKey = publicKey;
    }
  }

  /** Tests: {@link #keyFromSeed(Qf1Reader.Jca, MlKem, byte[])} with the runtime's providers. */
  static Key keyFromSeed(byte[] seed) {
    MlKem mlkem = defaultMlKem();
    if (mlkem == null) throw new IllegalStateException("this runtime cannot perform X-Wing");
    return keyFromSeed(Qf1Reader.DEFAULT_JCA, mlkem, seed);
  }

  /** Key expansion (5.2). A provider refusal is a {@link Qf1Reader.JcaRefusal}, per value. */
  static Key keyFromSeed(Qf1Reader.Jca jca, MlKem mlkem, byte[] seed) {
    byte[] expanded = expand(seed);
    byte[] dz = Arrays.copyOfRange(expanded, 0, 64);
    byte[] skX = Arrays.copyOfRange(expanded, 64, 96);
    Arrays.fill(expanded, (byte) 0);
    try {
      MlKemKey m;
      try {
        m = mlkem.keyFromSeed(dz);
      } catch (GeneralSecurityException | ProviderException e) {
        throw new Qf1Reader.JcaRefusal("ML-KEM-768 key generation");
      }
      PrivateKey x = Qf1Reader.privateKey(jca, skX);
      byte[] base = new byte[X25519_LENGTH];
      base[0] = 9;
      byte[] pkX = Qf1Reader.x25519(jca, x, base);
      if (pkX == null) {
        // X25519(k, 9) is never zero for a clamped k; reaching this is a platform bug.
        throw new IllegalStateException("qf2: X25519 base-point multiplication returned zero");
      }
      return new Key(m.privateKey, x, pkX, concat(m.publicKey, pkX));
    } finally {
      Arrays.fill(dz, (byte) 0);
      Arrays.fill(skX, (byte) 0);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Decapsulation and combiner (5.2)
  // -----------------------------------------------------------------------------------------------

  /** The three shared secrets of one decapsulation. */
  static final class Shared {
    final byte[] mlkem;
    final byte[] x25519;
    final byte[] combined;

    Shared(byte[] mlkem, byte[] x25519, byte[] combined) {
      this.mlkem = mlkem;
      this.x25519 = x25519;
      this.combined = combined;
    }

    void wipe() {
      Arrays.fill(mlkem, (byte) 0);
      Arrays.fill(x25519, (byte) 0);
      Arrays.fill(combined, (byte) 0);
    }
  }

  /**
   * Tests: {@link #decapsulate(Qf1Reader.Jca, MlKem, Key, byte[])} with the runtime's providers.
   */
  static Shared decapsulate(Key key, byte[] ct) {
    return decapsulate(Qf1Reader.DEFAULT_JCA, defaultMlKem(), key, ct);
  }

  /**
   * X-Wing decapsulation of the 1120-byte {@code ct}, or {@code null} when {@code ss_X} is all zero
   * (a small-order {@code ct_X}: {@code invalid_ephemeral_key}). {@code ct_X} and {@code pk_X}
   * enter the combiner exactly as transmitted and as derived.
   */
  static Shared decapsulate(Qf1Reader.Jca jca, MlKem mlkem, Key key, byte[] ct) {
    byte[] ctM = Arrays.copyOfRange(ct, 0, MLKEM_CIPHERTEXT_LENGTH);
    byte[] ctX = Arrays.copyOfRange(ct, MLKEM_CIPHERTEXT_LENGTH, CIPHERTEXT_LENGTH);
    byte[] ssX = Qf1Reader.x25519(jca, key.x25519, ctX);
    if (ssX == null) return null;
    byte[] ssM;
    try {
      ssM = mlkem.decapsulate(key.mlkem, ctM);
    } catch (GeneralSecurityException | ProviderException e) {
      // Decaps of a 1088-byte input never fails (implicit rejection): this is the runtime's.
      Arrays.fill(ssX, (byte) 0);
      throw new Qf1Reader.JcaRefusal("ML-KEM-768 decapsulation");
    }
    return new Shared(ssM, ssX, combine(ssM, ssX, ctX, key.pkX));
  }

  /** {@code SHA3-256(ss_M || ss_X || ct_X || pk_X || XWingLabel)}. */
  static byte[] combine(byte[] ssM, byte[] ssX, byte[] ctX, byte[] pkX) {
    MessageDigest sha3;
    try {
      sha3 = MessageDigest.getInstance("SHA3-256");
    } catch (GeneralSecurityException e) {
      throw new Qf1Reader.JcaRefusal("SHA3-256");
    }
    sha3.update(ssM);
    sha3.update(ssX);
    sha3.update(ctX);
    sha3.update(pkX);
    sha3.update(LABEL);
    return sha3.digest();
  }

  static byte[] concat(byte[] a, byte[] b) {
    byte[] out = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }
}
