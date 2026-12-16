package com.quonfig.sdk.eval;

/**
 * SHAKE256 (FIPS 202) with any output length, in plain Java.
 *
 * <p>Why it is here: X-Wing expands its 32-byte seed with {@code SHAKE256(seed, 96 bytes)} (qf2
 * spec 5.2). The JDK's {@code SHAKE256} message digest has a fixed 64-byte output, and the JDK has
 * no public extendable-output API, so the SDK cannot get 96 bytes from it. Adding a crypto package
 * is ruled out (qf2 spec decision B). Keccak-f[1600] is short and fully pinned by the standard; the
 * tests check this against FIPS 202, against the JDK's 64-byte SHAKE256 where present, and against
 * every {@code expandedSeedHex} in the qf2 vectors.
 *
 * <p>Not constant time in any way that matters here: it has no secret-dependent branches or table
 * lookups (Keccak uses only XOR, AND, NOT and fixed rotations).
 */
final class Shake256 {

  private Shake256() {}

  /** SHAKE256 rate in bytes: (1600 - 2 * 256) / 8. */
  private static final int RATE = 136;

  private static final long[] RC = {
    0x0000000000000001L, 0x0000000000008082L, 0x800000000000808AL, 0x8000000080008000L,
    0x000000000000808BL, 0x0000000080000001L, 0x8000000080008081L, 0x8000000000008009L,
    0x000000000000008AL, 0x0000000000000088L, 0x0000000080008009L, 0x000000008000000AL,
    0x000000008000808BL, 0x800000000000008BL, 0x8000000000008089L, 0x8000000000008003L,
    0x8000000000008002L, 0x8000000000000080L, 0x000000000000800AL, 0x800000008000000AL,
    0x8000000080008081L, 0x8000000000008080L, 0x0000000080000001L, 0x8000000080008008L
  };

  /** Rho rotation offsets, indexed {@code x + 5 * y}. */
  private static final int[] ROT = {
    0, 1, 62, 28, 27, 36, 44, 6, 55, 20, 3, 10, 43, 25, 39, 41, 45, 15, 21, 8, 18, 2, 61, 56, 14
  };

  /** {@code SHAKE256(in, outLength bytes)}. */
  static byte[] digest(byte[] in, int outLength) {
    long[] s = new long[25];
    int off = 0;
    while (in.length - off >= RATE) {
      absorb(s, in, off);
      keccakF(s);
      off += RATE;
    }
    byte[] last = new byte[RATE];
    int rest = in.length - off;
    System.arraycopy(in, off, last, 0, rest);
    last[rest] ^= 0x1F; // SHAKE domain separation, then pad10*1
    last[RATE - 1] ^= (byte) 0x80;
    absorb(s, last, 0);
    java.util.Arrays.fill(last, (byte) 0);
    keccakF(s);

    byte[] out = new byte[outLength];
    int o = 0;
    while (true) {
      int n = Math.min(RATE, outLength - o);
      for (int i = 0; i < n; i++) out[o + i] = (byte) (s[i >>> 3] >>> (8 * (i & 7)));
      o += n;
      if (o == outLength) break;
      keccakF(s);
    }
    java.util.Arrays.fill(s, 0L);
    return out;
  }

  private static void absorb(long[] s, byte[] b, int off) {
    for (int i = 0; i < RATE / 8; i++) {
      long v = 0;
      for (int j = 0; j < 8; j++) v |= (b[off + 8 * i + j] & 0xFFL) << (8 * j);
      s[i] ^= v;
    }
  }

  private static void keccakF(long[] s) {
    long[] c = new long[5];
    long[] b = new long[25];
    for (int round = 0; round < 24; round++) {
      // theta
      for (int x = 0; x < 5; x++) c[x] = s[x] ^ s[x + 5] ^ s[x + 10] ^ s[x + 15] ^ s[x + 20];
      for (int x = 0; x < 5; x++) {
        long d = c[(x + 4) % 5] ^ Long.rotateLeft(c[(x + 1) % 5], 1);
        for (int y = 0; y < 25; y += 5) s[x + y] ^= d;
      }
      // rho and pi
      for (int x = 0; x < 5; x++) {
        for (int y = 0; y < 5; y++) {
          b[y + 5 * ((2 * x + 3 * y) % 5)] = Long.rotateLeft(s[x + 5 * y], ROT[x + 5 * y]);
        }
      }
      // chi
      for (int y = 0; y < 25; y += 5) {
        for (int x = 0; x < 5; x++) {
          s[x + y] = b[x + y] ^ (~b[(x + 1) % 5 + y] & b[(x + 2) % 5 + y]);
        }
      }
      // iota
      s[0] ^= RC[round];
    }
    java.util.Arrays.fill(b, 0L);
  }
}
