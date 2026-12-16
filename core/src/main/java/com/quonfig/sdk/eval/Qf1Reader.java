package com.quonfig.sdk.eval;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.LoggerFactory;

/**
 * The read side of the qf1 secret format: parses a stored {@code
 * qf1:<KEYSET>:<FINGERPRINT>:<PAYLOAD>} value, finds the private key by (keyset name, fingerprint)
 * in the environment variable named by the keyset, and decrypts it with X25519, HKDF-SHA256 and
 * AES-256-GCM.
 *
 * <p>Spec: {@code project/plans/secrets-qf1-spec.md}; section numbers in comments refer to it.
 * There is no writer: SDKs only read. Every regular expression is a full-string match ({@link
 * java.util.regex.Matcher#matches()}), every split keeps trailing empty fields ({@code split(":",
 * -1)}), and the env value is stripped of space, tab, CR and LF only (6.2), never {@link
 * String#trim()} or {@link String#strip()}.
 *
 * <p>Errors are {@link Qf1Exception}s whose text is {@code qf1 <class>: <detail>} (9.2). The text
 * never contains key material, any part of a keyset env value, the payload or the plaintext, and
 * the exception carries no cause and no suppressed exceptions.
 *
 * <p>Thread-safe. A parsed keyset is cached per env var name and reused only while the variable's
 * value is unchanged (the cache compares a SHA-256 of the value, never the value itself). An unset
 * variable is never cached.
 */
final class Qf1Reader {

  /** Normative reader error classes (spec 9.1). */
  enum ErrorClass {
    MALFORMED("malformed"),
    UNSUPPORTED_VERSION("unsupported_version"),
    INVALID_KEYSET_NAME("invalid_keyset_name"),
    KEYSET_MISSING("keyset_missing"),
    KEYSET_INVALID("keyset_invalid"),
    KEY_NOT_HELD("key_not_held"),
    INVALID_EPHEMERAL_KEY("invalid_ephemeral_key"),
    DECRYPT_FAILED("decrypt_failed"),
    INVALID_KEY_ENTRY("invalid_key_entry");

    private final String wireName;

    ErrorClass(String wireName) {
      this.wireName = wireName;
    }

    /** The class name as the spec writes it, e.g. {@code key_not_held}. */
    String wireName() {
      return wireName;
    }
  }

  /**
   * A qf1 or qf2 read failure, {@code <version> <class>: <detail>}. No cause, no suppressed
   * exceptions: the message is all there is.
   */
  static final class Qf1Exception extends Exception {
    private static final long serialVersionUID = 1L;
    private final String version;
    private final ErrorClass errorClass;
    private final String detail;

    Qf1Exception(ErrorClass errorClass, String detail) {
      this("qf1", errorClass, detail);
    }

    /** {@code version} is the format of the value or key being read: {@code qf1} or {@code qf2}. */
    Qf1Exception(String version, ErrorClass errorClass, String detail) {
      super(version + " " + errorClass.wireName() + ": " + detail, null, false, true);
      this.version = version;
      this.errorClass = errorClass;
      this.detail = detail;
    }

    /** The format whose read failed: {@code qf1} or {@code qf2}. */
    String version() {
      return version;
    }

    ErrorClass errorClass() {
      return errorClass;
    }

    String detail() {
      return detail;
    }
  }

  static final String KEYSET_NAME_PATTERN = "^QUONFIG_KEYSET(_[A-Z0-9]+)*$";
  static final byte[] HKDF_INFO = "quonfig.com/qf1/X25519".getBytes(StandardCharsets.US_ASCII);

  private static final String VERSION_PREFIX = "qf1:";
  private static final String PRIVATE_KEY_PREFIX = "qf1-priv-";
  private static final int KEY_LENGTH = 32;
  private static final int TAG_BITS = 128;
  private static final int MIN_PAYLOAD_LENGTH = 48;
  private static final int OKM_LENGTH = 44;
  private static final int AES_KEY_LENGTH = 32;
  private static final int NAME_QUOTE_LIMIT = 64;

  private static final Pattern KEYSET_NAME = Pattern.compile("QUONFIG_KEYSET(?:_[A-Z0-9]+)*");
  private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{8}");
  private static final Pattern OTHER_VERSION = Pattern.compile("qf[1-9][0-9]*:");
  private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]+");

  /**
   * A private entry of a FUTURE qf version (qf2, qf3, ..., qf10, ...), spec 6.2 step 4 (revised by
   * qfg-0wbpl.1). Such an entry is skipped, not parsed and not counted, so a keyset can hold a qf2
   * key next to its qf1 keys before this SDK reads qf2. Anything else that is not a qf1 private key
   * (qf0, a leading zero, upper case, a public entry, a bad character, whitespace inside) is still
   * keyset_invalid.
   */
  private static final Pattern FUTURE_PRIVATE_ENTRY =
      Pattern.compile("(qf(?:[2-9]|[1-9][0-9]+))-priv-[A-Za-z0-9_-]+");

  /** X25519 base point u = 9, little-endian. */
  private static final byte[] BASE_POINT = basePoint();

  /**
   * Where the reader gets its X25519 JCA objects. Package-private hook: production uses {@link
   * #DEFAULT_JCA}; tests inject a counting or refusing one per reader, so there is no mutable
   * global state.
   */
  interface Jca {
    KeyAgreement x25519Agreement() throws GeneralSecurityException;

    KeyFactory xdhFactory() throws GeneralSecurityException;
  }

  /** The runtime's installed providers. */
  static final Jca DEFAULT_JCA =
      new Jca() {
        @Override
        public KeyAgreement x25519Agreement() throws GeneralSecurityException {
          return KeyAgreement.getInstance("X25519");
        }

        @Override
        public KeyFactory xdhFactory() throws GeneralSecurityException {
          return KeyFactory.getInstance("XDH");
        }
      };

  /** Where the one warning about skipped future-version entries goes by default. */
  private static final Consumer<String> DEFAULT_WARN =
      LoggerFactory.getLogger("com.quonfig.sdk")::warn;

  private final Resolver.EnvLookup envLookup;
  private final Jca jca;
  private final Consumer<String> warn;
  private final Map<String, CachedKeyset> cache = new ConcurrentHashMap<>();

  /** Most keyset names cached per reader; names are writer-chosen, so the map is bounded. */
  static final int MAX_CACHED_KEYSETS = 64;

  Qf1Reader(Resolver.EnvLookup envLookup) {
    this(envLookup, DEFAULT_JCA, DEFAULT_WARN);
  }

  Qf1Reader(Resolver.EnvLookup envLookup, Jca jca) {
    this(envLookup, jca, DEFAULT_WARN);
  }

  /** Tests only: a reader whose skipped-entry warning goes to {@code warn}. */
  Qf1Reader(Resolver.EnvLookup envLookup, Consumer<String> warn) {
    this(envLookup, DEFAULT_JCA, warn);
  }

  private Qf1Reader(Resolver.EnvLookup envLookup, Jca jca, Consumer<String> warn) {
    if (envLookup == null) throw new IllegalArgumentException("envLookup is required");
    this.envLookup = envLookup;
    this.jca = jca;
    this.warn = warn;
  }

  // ---------------------------------------------------------------------------------------------
  // Decrypt (spec 8)
  // ---------------------------------------------------------------------------------------------

  /**
   * Decrypts one stored qf1 value. Only the env var named by the value's keyset field is read, and
   * only after that name passes spec 2.
   */
  String decrypt(String value) throws Qf1Exception {
    Ciphertext ct = parse(value);
    try {
      return decryptParsed(ct);
    } catch (JcaRefusal u) {
      // The runtime's JCA provider refuses an algorithm (for example a FIPS-restricted provider
      // without X25519). Nothing is wrong with the value or the keyset; say so, per value.
      throw new Qf1Exception(
          ErrorClass.DECRYPT_FAILED,
          "this Java runtime refused "
              + u.algorithm
              + " (a restricted JCA provider, for example FIPS mode), so it cannot read qf1"
              + " secrets; the value and the "
              + shown(ct.keyset)
              + " entries are not at fault");
    }
  }

  private String decryptParsed(Ciphertext ct) throws Qf1Exception {
    Keyset ks;
    try {
      ks = keyset(ct.keyset);
    } catch (Qf1Exception e) {
      if (e.errorClass() == ErrorClass.KEYSET_MISSING) {
        throw new Qf1Exception(
            ErrorClass.KEYSET_MISSING,
            "value is encrypted to "
                + shown(ct.keyset)
                + " fingerprint "
                + ct.fingerprint
                + "; "
                + e.detail());
      }
      throw e;
    }
    return ks.open(ct);
  }

  Keyset keyset(String name) throws Qf1Exception {
    Optional<String> found = envLookup.lookup(name);
    if (found == null || found.isEmpty()) {
      throw new Qf1Exception(ErrorClass.KEYSET_MISSING, "this runtime has no " + shown(name));
    }
    String value = found.get();
    byte[] digest = sha256(value.getBytes(StandardCharsets.UTF_8));
    CachedKeyset cached = cache.get(name);
    if (cached != null && MessageDigest.isEqual(cached.valueDigest, digest)) {
      return cached.get();
    }
    CachedKeyset fresh;
    try {
      Keyset parsed = parseKeyset(name, value, jca);
      // One warning per parse (a new env value), never per read; positions and versions only.
      if (!parsed.skipped.isEmpty()) warn.accept(skippedEntriesWarning(name, parsed.skipped));
      fresh = new CachedKeyset(digest, parsed, null, null);
    } catch (Qf1Exception e) {
      fresh = new CachedKeyset(digest, null, e.errorClass(), e.detail());
    }
    synchronized (cache) {
      // Check and put under one lock, so concurrent first reads cannot grow past the bound.
      if (cache.containsKey(name) || cache.size() < MAX_CACHED_KEYSETS) cache.put(name, fresh);
    }
    return fresh.get();
  }

  private static final class CachedKeyset {
    final byte[] valueDigest;
    final Keyset keyset;
    final ErrorClass errorClass;
    final String errorDetail;

    CachedKeyset(byte[] valueDigest, Keyset keyset, ErrorClass errorClass, String errorDetail) {
      this.valueDigest = valueDigest;
      this.keyset = keyset;
      this.errorClass = errorClass;
      this.errorDetail = errorDetail;
    }

    /** A fresh exception per call, so no thread rethrows another thread's instance. */
    Keyset get() throws Qf1Exception {
      if (keyset == null) throw new Qf1Exception(errorClass, errorDetail);
      return keyset;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Parse (spec 3.5)
  // ---------------------------------------------------------------------------------------------

  /** A parsed qf1 value. */
  static final class Ciphertext {
    final String keyset;
    final String fingerprint;
    final byte[] aad;
    final byte[] ephemeral;
    final byte[] sealed;

    Ciphertext(String keyset, String fingerprint, byte[] ephemeral, byte[] sealed) {
      this.keyset = keyset;
      this.fingerprint = fingerprint;
      this.aad = ("qf1:" + keyset + ":" + fingerprint + ":").getBytes(StandardCharsets.US_ASCII);
      this.ephemeral = ephemeral;
      this.sealed = sealed;
    }
  }

  /** Applies spec 3.5 in order; the first failing step decides the class. Reads no env. */
  static Ciphertext parse(String v) throws Qf1Exception {
    if (v == null || !v.startsWith(VERSION_PREFIX)) {
      if (v != null && OTHER_VERSION.matcher(v).lookingAt()) {
        throw new Qf1Exception(
            ErrorClass.UNSUPPORTED_VERSION,
            "value uses an unsupported qf version; this SDK reads qf1 only");
      }
      throw new Qf1Exception(ErrorClass.MALFORMED, "value is not a qf1 string");
    }
    String[] fields = v.split(":", -1);
    if (fields.length != 4) {
      throw new Qf1Exception(
          ErrorClass.MALFORMED, "value has " + fields.length + " colon-separated fields, want 4");
    }
    String keyset = fields[1];
    String fp = fields[2];
    if (!KEYSET_NAME.matcher(keyset).matches()) {
      // Field 2 is writer-controlled and failed the name rule, so it may hold anything (a pasted
      // key or plaintext): report only its length, never its text.
      throw new Qf1Exception(
          ErrorClass.INVALID_KEYSET_NAME,
          "keyset field ("
              + keyset.length()
              + " characters) does not match "
              + KEYSET_NAME_PATTERN);
    }
    if (!FINGERPRINT.matcher(fp).matches()) {
      throw new Qf1Exception(
          ErrorClass.MALFORMED, "fingerprint field is not 8 lowercase hex characters");
    }
    byte[] payload = decodeBase64url(fields[3]);
    if (payload == null) {
      throw new Qf1Exception(ErrorClass.MALFORMED, "payload is not canonical unpadded base64url");
    }
    if (payload.length < MIN_PAYLOAD_LENGTH) {
      throw new Qf1Exception(
          ErrorClass.MALFORMED,
          "payload is " + payload.length + " bytes, want at least " + MIN_PAYLOAD_LENGTH);
    }
    if ((payload[KEY_LENGTH - 1] & 0x80) != 0) {
      throw new Qf1Exception(ErrorClass.MALFORMED, "ephemeral key has its top bit set");
    }
    return new Ciphertext(
        keyset,
        fp,
        Arrays.copyOfRange(payload, 0, KEY_LENGTH),
        Arrays.copyOfRange(payload, KEY_LENGTH, payload.length));
  }

  int cachedKeysetCount() {
    return cache.size();
  }

  /** Spec 2, full-string match. */
  static boolean isValidKeysetName(String name) {
    return name != null && KEYSET_NAME.matcher(name).matches();
  }

  /**
   * A VALID keyset name as echoed in an error: at most 64 characters (9.2). Only names that passed
   * spec 2 reach this, so they hold only {@code A-Z 0-9 _}.
   */
  static String shown(String name) {
    return name.length() > NAME_QUOTE_LIMIT ? name.substring(0, NAME_QUOTE_LIMIT) + "..." : name;
  }

  /**
   * The strict canonical unpadded base64url decoder of spec 3.4: alphabet only (so no {@code =},
   * whitespace or {@code +/}), {@code length mod 4 != 1}, and decode-then-re-encode equality (which
   * rejects non-zero unused trailing bits). {@code null} means invalid. The JDK's URL decoder alone
   * accepts padding, so the checks come first.
   */
  static byte[] decodeBase64url(String s) {
    if (s.isEmpty() || s.length() % 4 == 1 || !BASE64URL.matcher(s).matches()) return null;
    byte[] b;
    try {
      b = Base64.getUrlDecoder().decode(s);
    } catch (IllegalArgumentException e) {
      return null;
    }
    if (!Base64.getUrlEncoder().withoutPadding().encodeToString(b).equals(s)) {
      Arrays.fill(b, (byte) 0);
      return null;
    }
    return b;
  }

  // ---------------------------------------------------------------------------------------------
  // Key entries and the keyset env var (spec 6)
  // ---------------------------------------------------------------------------------------------

  /**
   * Parses {@code qf1-priv-} + 43 canonical base64url characters into the raw (unclamped) 32-byte
   * X25519 scalar (6.1). The caller should zero the result when done.
   */
  static byte[] parsePrivateKeyEntry(String s) throws Qf1Exception {
    if (!s.startsWith(PRIVATE_KEY_PREFIX) || s.length() != PRIVATE_KEY_PREFIX.length() + 43) {
      throw new Qf1Exception(ErrorClass.INVALID_KEY_ENTRY, "not a qf1 private key entry");
    }
    byte[] b = decodeBase64url(s.substring(PRIVATE_KEY_PREFIX.length()));
    if (b == null || b.length != KEY_LENGTH) {
      if (b != null) Arrays.fill(b, (byte) 0);
      throw new Qf1Exception(ErrorClass.INVALID_KEY_ENTRY, "not a qf1 private key entry");
    }
    return b;
  }

  /** Strips leading and trailing space, tab, CR and LF only (6.2 step 2). */
  static String stripEnvWhitespace(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && isEnvWhitespace(s.charAt(start))) start++;
    while (end > start && isEnvWhitespace(s.charAt(end - 1))) end--;
    return s.substring(start, end);
  }

  private static boolean isEnvWhitespace(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n';
  }

  /** One held key: the private key and its derived 32-byte public key. */
  static final class HeldKey {
    final PrivateKey privateKey;
    final byte[] publicKey;

    HeldKey(PrivateKey privateKey, byte[] publicKey) {
      this.privateKey = privateKey;
      this.publicKey = publicKey;
    }
  }

  /** A skipped future-version entry: its 1-based position and version prefix. Never its body. */
  static final class SkippedEntry {
    private final int position;
    private final String version;

    SkippedEntry(int position, String version) {
      this.position = position;
      this.version = version;
    }

    int position() {
      return position;
    }

    String version() {
      return version;
    }
  }

  /** The one warning for a parse that skipped entries: the keyset, positions and versions only. */
  static String skippedEntriesWarning(String name, List<SkippedEntry> skipped) {
    StringBuilder where = new StringBuilder();
    for (SkippedEntry e : skipped) {
      if (where.length() > 0) where.append(", ");
      where.append("entry ").append(e.position).append(" (").append(e.version).append(")");
    }
    boolean one = skipped.size() == 1;
    return "qf1: "
        + shown(name)
        + " "
        + where
        + (one ? " is a private key" : " are private keys")
        + " of a newer secret format than this version of the SDK reads; "
        + (one ? "it is" : "they are")
        + " ignored";
  }

  /** A parsed keyset env var: fingerprint to key (6.2). Immutable. */
  static final class Keyset {
    final String name;
    final Map<String, HeldKey> keys;
    final List<SkippedEntry> skipped;
    private final Jca jca;

    Keyset(String name, Map<String, HeldKey> keys, List<SkippedEntry> skipped, Jca jca) {
      this.name = name;
      this.keys = keys;
      this.skipped = skipped;
      this.jca = jca;
    }

    /** Held fingerprints, sorted. Fingerprints are public. */
    List<String> fingerprints() {
      return new ArrayList<>(new TreeSet<>(keys.keySet()));
    }

    /** Future-version entries the env var also holds, skipped (6.2 step 4), in order. */
    List<SkippedEntry> skipped() {
      return skipped;
    }

    /** Spec 8 steps 3 to 7. Looks the key up by fingerprint; never tries keys one by one. */
    String open(Ciphertext ct) throws Qf1Exception {
      HeldKey held = keys.get(ct.fingerprint);
      if (held == null) {
        throw new Qf1Exception(
            ErrorClass.KEY_NOT_HELD,
            "value is encrypted to "
                + shown(ct.keyset)
                + " fingerprint "
                + ct.fingerprint
                + "; this runtime holds "
                + shown(name)
                + " fingerprints ["
                + String.join(" ", fingerprints())
                + "]");
      }
      byte[] shared = x25519(jca, held.privateKey, ct.ephemeral);
      if (shared == null) {
        throw new Qf1Exception(
            ErrorClass.INVALID_EPHEMERAL_KEY,
            "X25519 shared secret for "
                + shown(ct.keyset)
                + " fingerprint "
                + ct.fingerprint
                + " is all zero");
      }
      byte[] okm = deriveOkm(shared, ct.ephemeral, held.publicKey);
      Arrays.fill(shared, (byte) 0);
      byte[] plain;
      try {
        plain = gcmOpen(okm, ct.aad, ct.sealed);
      } catch (AEADBadTagException e) {
        throw new Qf1Exception(
            ErrorClass.DECRYPT_FAILED,
            "authentication failed for " + shown(ct.keyset) + " fingerprint " + ct.fingerprint);
      } finally {
        Arrays.fill(okm, (byte) 0);
      }
      try {
        return decodeUtf8Strict(plain);
      } catch (CharacterCodingException e) {
        throw new Qf1Exception(
            ErrorClass.DECRYPT_FAILED,
            "plaintext for "
                + shown(ct.keyset)
                + " fingerprint "
                + ct.fingerprint
                + " is not UTF-8");
      } finally {
        Arrays.fill(plain, (byte) 0);
      }
    }
  }

  /** Parses the value of the env var named {@code name} (6.2 steps 2 to 5). */
  static Keyset parseKeyset(String name, String value) throws Qf1Exception {
    return parseKeyset(name, value, DEFAULT_JCA);
  }

  /** {@link #parseKeyset(String, String)} with the given JCA source. */
  static Keyset parseKeyset(String name, String value, Jca jca) throws Qf1Exception {
    List<String> entries = new ArrayList<>();
    for (String piece : value.split(",", -1)) {
      String p = stripEnvWhitespace(piece);
      if (!p.isEmpty()) entries.add(p);
    }
    if (entries.isEmpty()) {
      throw new Qf1Exception(ErrorClass.KEYSET_MISSING, shown(name) + " is set but holds no keys");
    }
    // Spec 6.2 step 4 before step 5: every entry must parse before any key is derived, so a bad
    // entry is keyset_invalid even on a runtime that would refuse the derivation.
    List<byte[]> raws = new ArrayList<>(entries.size());
    List<SkippedEntry> skipped = new ArrayList<>();
    try {
      for (int i = 0; i < entries.size(); i++) {
        java.util.regex.Matcher future = FUTURE_PRIVATE_ENTRY.matcher(entries.get(i));
        if (future.matches()) {
          skipped.add(new SkippedEntry(i + 1, future.group(1)));
          continue;
        }
        try {
          raws.add(parsePrivateKeyEntry(entries.get(i)));
        } catch (Qf1Exception e) {
          throw new Qf1Exception(
              ErrorClass.KEYSET_INVALID,
              shown(name) + " entry " + (i + 1) + " is not a qf1 private key");
        }
      }
      Map<String, HeldKey> keys = new LinkedHashMap<>();
      for (byte[] raw : raws) {
        PrivateKey priv = privateKey(jca, raw);
        byte[] pub = x25519(jca, priv, BASE_POINT);
        if (pub == null) {
          // X25519(k, 9) is never zero for a clamped k; reaching this is a platform bug.
          throw new IllegalStateException("qf1: X25519 base-point multiplication returned zero");
        }
        String fp = fingerprint(pub);
        HeldKey existing = keys.get(fp);
        if (existing != null) {
          if (MessageDigest.isEqual(existing.publicKey, pub)) continue; // same key, collapse (4)
          throw new Qf1Exception(
              ErrorClass.KEYSET_INVALID,
              shown(name) + " holds two different keys with fingerprint " + fp);
        }
        keys.put(fp, new HeldKey(priv, pub));
      }
      return new Keyset(name, Map.copyOf(keys), List.copyOf(skipped), jca);
    } finally {
      for (byte[] raw : raws) Arrays.fill(raw, (byte) 0);
    }
  }

  /** {@code lowercase-hex(SHA-256(pub)[0:4])} (spec 4). */
  static String fingerprint(byte[] publicKey) {
    return HexFormat.of().formatHex(sha256(publicKey), 0, 4);
  }

  // ---------------------------------------------------------------------------------------------
  // Primitives (spec 5)
  // ---------------------------------------------------------------------------------------------

  /**
   * The runtime's JCA provider refused an algorithm or a key (no provider, a FIPS-restricted
   * provider). Carries only the fixed algorithm name, never library text. Never cached; per value.
   */
  static final class JcaRefusal extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final String algorithm;

    JcaRefusal(String algorithm) {
      super("qf1: this Java runtime refused " + algorithm, null, false, false);
      this.algorithm = algorithm;
    }
  }

  /** A JDK X25519 private key from the raw 32-byte scalar; the JDK clamps it at use (5.2). */
  static PrivateKey privateKey(byte[] raw) {
    return privateKey(DEFAULT_JCA, raw);
  }

  static PrivateKey privateKey(Jca jca, byte[] raw) {
    try {
      return jca.xdhFactory()
          .generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, raw));
    } catch (GeneralSecurityException | ProviderException e) {
      // Any 32 bytes are a valid X25519 scalar (5.2): a refusal here is the runtime's, not the
      // entry's (no provider, a restricted provider, or one that rejects the key spec).
      throw new JcaRefusal("X25519 keys");
    }
  }

  /**
   * {@code X25519(priv, u)} over the 32 little-endian bytes of {@code u}, or {@code null} when the
   * result is all zero. The JDK refuses a small-order {@code u} at {@code doPhase} with {@code
   * InvalidKeyException: Point has small order}; that refusal IS the all-zero failure of 5.2. The
   * JDK reduces a non-canonical u mod p (RFC 7748); it does not mask the top bit, which {@link
   * #parse} has already rejected (3.5 step 6), so building u from all 32 bytes cannot diverge.
   */
  static byte[] x25519(PrivateKey priv, byte[] uLittleEndian) {
    return x25519(DEFAULT_JCA, priv, uLittleEndian);
  }

  static byte[] x25519(Jca jca, PrivateKey priv, byte[] uLittleEndian) {
    byte[] be = new byte[KEY_LENGTH];
    for (int i = 0; i < KEY_LENGTH; i++) be[i] = uLittleEndian[KEY_LENGTH - 1 - i];
    try {
      KeyFactory xdh;
      PublicKey pub;
      KeyAgreement ka;
      try {
        xdh = jca.xdhFactory();
        pub =
            xdh.generatePublic(
                new XECPublicKeySpec(NamedParameterSpec.X25519, new BigInteger(1, be)));
        ka = jca.x25519Agreement();
        ka.init(priv);
      } catch (GeneralSecurityException e) {
        // No provider, or a provider that refuses the key spec or the private key at init: the
        // runtime refuses X25519 (for example FIPS mode). Inputs here are always well-formed.
        throw new JcaRefusal("X25519 key agreement");
      }
      try {
        ka.doPhase(pub, true);
      } catch (InvalidKeyException rejected) {
        // The JDK refuses a small-order point here, which IS the all-zero failure of 5.2. Trust the
        // refusal only when the point really is of small order; any other rejection (a provider
        // mismatch, a restricted provider) is the runtime's, not the value's.
        if (isSmallOrder(uLittleEndian)) return null;
        throw new JcaRefusal("X25519 key agreement");
      }
      byte[] shared = ka.generateSecret();
      if (allZero(shared)) {
        Arrays.fill(shared, (byte) 0);
        return null;
      }
      return shared;
    } catch (ProviderException e) {
      throw new JcaRefusal("X25519 key agreement");
    }
  }

  /**
   * AES-256-GCM decrypt with key {@code okm[0:32]} and nonce {@code okm[32:44]}. Only a failed tag
   * ({@link AEADBadTagException}) is a {@code decrypt_failed}; any other JCA error (bad key length,
   * missing provider) is a bug and surfaces as {@link IllegalStateException}, never as a qf1 class.
   */
  static byte[] gcmOpen(byte[] okm, byte[] aad, byte[] sealed) throws AEADBadTagException {
    try {
      Cipher gcm;
      try {
        gcm = Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(
            Cipher.DECRYPT_MODE,
            new SecretKeySpec(okm, 0, AES_KEY_LENGTH, "AES"),
            new GCMParameterSpec(TAG_BITS, okm, AES_KEY_LENGTH, OKM_LENGTH - AES_KEY_LENGTH));
      } catch (NoSuchAlgorithmException | NoSuchPaddingException | InvalidKeyException e) {
        // A 32-byte AES key is always valid: a refusal is the runtime's (no or restricted
        // provider).
        throw new JcaRefusal("AES/GCM/NoPadding");
      }
      gcm.updateAAD(aad);
      return gcm.doFinal(sealed);
    } catch (AEADBadTagException e) {
      throw e;
    } catch (ProviderException e) {
      throw new JcaRefusal("AES/GCM/NoPadding");
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException(
          "qf1: AES-GCM failed unexpectedly (" + e.getClass().getSimpleName() + ")");
    }
  }

  private static final BigInteger P =
      BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));

  /** The five small-order u-coordinates mod p (spec 6.1): 0, 1, p-1 and the two order-8 points. */
  private static final List<BigInteger> SMALL_ORDER_U =
      List.of(
          BigInteger.ZERO,
          BigInteger.ONE,
          P.subtract(BigInteger.ONE),
          new BigInteger(
              "325606250916557431795983626356110631294008115727848805560023387167927233504"),
          new BigInteger(
              "39382357235489614581723060781553021112529911719440698176882885853963445705823"));

  /**
   * Whether the 32 little-endian bytes of {@code u} (top bit cleared) name a small-order point, by
   * membership after reduction mod p (spec 6.1's equivalent test). Lets the reader tell a genuine
   * small-order refusal at {@code doPhase} from any other provider refusal.
   */
  static boolean isSmallOrder(byte[] uLittleEndian) {
    byte[] be = new byte[KEY_LENGTH];
    for (int i = 0; i < KEY_LENGTH; i++) be[i] = uLittleEndian[KEY_LENGTH - 1 - i];
    be[0] &= 0x7f;
    return SMALL_ORDER_U.contains(new BigInteger(1, be).mod(P));
  }

  /** HKDF-SHA256 Extract (RFC 5869), written out over HMAC-SHA256 as spec 5.3 requires. */
  static byte[] hkdfExtract(byte[] salt, byte[] ikm) {
    return hmacSha256(salt, ikm);
  }

  /** HKDF-SHA256 Expand (RFC 5869) to {@code length} bytes. */
  static byte[] hkdfExpand(byte[] prk, byte[] info, int length) {
    byte[] okm = new byte[length];
    byte[] t = new byte[0];
    int filled = 0;
    for (int i = 1; filled < length; i++) {
      byte[] next = hmacSha256(prk, t, info, new byte[] {(byte) i});
      Arrays.fill(t, (byte) 0);
      t = next;
      int n = Math.min(t.length, length - filled);
      System.arraycopy(t, 0, okm, filled, n);
      filled += n;
    }
    Arrays.fill(t, (byte) 0);
    return okm;
  }

  /**
   * {@code OKM = HKDF(salt = E || pub_r, ikm = S, info = INFO, L = 44)}; key [0:32], nonce rest.
   */
  static byte[] deriveOkm(byte[] shared, byte[] ephemeral, byte[] recipientPublic) {
    return deriveOkm(shared, ephemeral, recipientPublic, HKDF_INFO);
  }

  /**
   * HKDF with {@code salt = ephemeral || recipientPublic} and the given info: qf1 passes {@code E}
   * and {@code pub_r}, qf2 the 1120-byte X-Wing ciphertext and the 1216-byte public key (qf2 5.3).
   */
  static byte[] deriveOkm(byte[] shared, byte[] ephemeral, byte[] recipientPublic, byte[] info) {
    byte[] salt = new byte[ephemeral.length + recipientPublic.length];
    System.arraycopy(ephemeral, 0, salt, 0, ephemeral.length);
    System.arraycopy(recipientPublic, 0, salt, ephemeral.length, recipientPublic.length);
    byte[] prk = hkdfExtract(salt, shared);
    try {
      return hkdfExpand(prk, info, OKM_LENGTH);
    } finally {
      Arrays.fill(prk, (byte) 0);
    }
  }

  private static byte[] hmacSha256(byte[] key, byte[]... parts) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      for (byte[] p : parts) mac.update(p);
      return mac.doFinal();
    } catch (GeneralSecurityException | ProviderException e) {
      // HMAC keys of any non-empty length are valid: a refusal is the runtime's.
      throw new JcaRefusal("HmacSHA256");
    }
  }

  /** Strict UTF-8: malformed or unmappable input is an error, never replaced; a BOM is kept. */
  static String decodeUtf8Strict(byte[] bytes) throws CharacterCodingException {
    CharsetDecoder d =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    return d.decode(ByteBuffer.wrap(bytes)).toString();
  }

  private static byte[] sha256(byte[] in) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(in);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("qf1: SHA-256 is unavailable");
    }
  }

  private static boolean allZero(byte[] b) {
    int acc = 0;
    for (byte x : b) acc |= x;
    return acc == 0;
  }

  private static byte[] basePoint() {
    byte[] u = new byte[KEY_LENGTH];
    u[0] = 9;
    return u;
  }
}
