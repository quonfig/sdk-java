package com.quonfig.sdk.eval;

import java.security.InvalidKeyException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyFactorySpi;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.KeySpec;
import java.util.Arrays;
import javax.crypto.KeyAgreement;
import javax.crypto.KeyAgreementSpi;
import javax.crypto.SecretKey;

/**
 * Test-only JCA providers that refuse X25519 the ways a restricted (for example FIPS) provider can:
 * an {@link InvalidKeyException} or a {@link ProviderException} at {@code init}, a key factory that
 * refuses, or an agreement whose {@code doPhase} rejects every point (a provider mismatch). The
 * library texts below must never reach a qf1 error message.
 */
public final class Qf1TestProviders {

  /** Library text a refusing provider uses; it must never appear in SDK messages. */
  public static final String LIBRARY_TEXT = "LIBTEXT-refusal-detail";

  /** How the provider refuses. */
  public enum Refusal {
    INIT_INVALID_KEY,
    INIT_PROVIDER_EXCEPTION,
    KEY_FACTORY_PROVIDER_EXCEPTION,
    KEY_FACTORY_INVALID_SPEC,
    DO_PHASE_REJECTS_EVERY_POINT
  }

  private Qf1TestProviders() {}

  static volatile Provider realEc;
  static volatile Refusal mode;

  /** A provider registering XDH and X25519 with the given refusal. */
  public static final class RefusingProvider extends Provider {
    private static final long serialVersionUID = 1L;

    public RefusingProvider(Refusal refusal) {
      super("Qf1TestRefusing", "1.0", "refuses X25519 for tests");
      mode = refusal;
      if (realEc == null) realEc = Security.getProvider("SunEC");
      put("KeyFactory.XDH", FactorySpi.class.getName());
      put("KeyAgreement.X25519", AgreementSpi.class.getName());
    }
  }

  /**
   * Runs {@code body} with SunEC removed and a refusing provider first, then restores the provider
   * list exactly.
   */
  public static void withRefusingProvider(Refusal refusal, ThrowingRunnable body) throws Exception {
    Provider ec = Security.getProvider("SunEC");
    realEc = ec;
    int pos = Arrays.asList(Security.getProviders()).indexOf(ec) + 1;
    Security.removeProvider("SunEC");
    Security.insertProviderAt(new RefusingProvider(refusal), 1);
    try {
      body.run();
    } finally {
      Security.removeProvider("Qf1TestRefusing");
      Security.insertProviderAt(ec, pos);
    }
  }

  /** A {@link Qf1Reader.Jca} backed by a refusing provider instance, without touching Security. */
  static Qf1Reader.Jca refusingJca(Refusal refusal) {
    if (realEc == null) realEc = Security.getProvider("SunEC");
    Provider p = new RefusingProvider(refusal);
    return new Qf1Reader.Jca() {
      @Override
      public KeyAgreement x25519Agreement() throws java.security.GeneralSecurityException {
        return KeyAgreement.getInstance("X25519", p);
      }

      @Override
      public KeyFactory xdhFactory() throws java.security.GeneralSecurityException {
        return KeyFactory.getInstance("XDH", p);
      }
    };
  }

  /** A runnable that may throw. */
  @FunctionalInterface
  public interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static final class FactorySpi extends KeyFactorySpi {
    private KeyFactory real() {
      try {
        return KeyFactory.getInstance("XDH", realEc);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    private void maybeRefuse() throws InvalidKeySpecException {
      if (mode == Refusal.KEY_FACTORY_PROVIDER_EXCEPTION) throw new ProviderException(LIBRARY_TEXT);
      if (mode == Refusal.KEY_FACTORY_INVALID_SPEC) throw new InvalidKeySpecException(LIBRARY_TEXT);
    }

    @Override
    protected PublicKey engineGeneratePublic(KeySpec s) throws InvalidKeySpecException {
      maybeRefuse();
      return real().generatePublic(s);
    }

    @Override
    protected PrivateKey engineGeneratePrivate(KeySpec s) throws InvalidKeySpecException {
      maybeRefuse();
      return real().generatePrivate(s);
    }

    @Override
    protected <T extends KeySpec> T engineGetKeySpec(Key k, Class<T> c)
        throws InvalidKeySpecException {
      return real().getKeySpec(k, c);
    }

    @Override
    protected Key engineTranslateKey(Key k) throws InvalidKeyException {
      return real().translateKey(k);
    }
  }

  public static final class AgreementSpi extends KeyAgreementSpi {
    private KeyAgreement real;

    @Override
    protected void engineInit(Key key, SecureRandom random) throws InvalidKeyException {
      if (mode == Refusal.INIT_INVALID_KEY) throw new InvalidKeyException(LIBRARY_TEXT);
      if (mode == Refusal.INIT_PROVIDER_EXCEPTION) throw new ProviderException(LIBRARY_TEXT);
      try {
        real = KeyAgreement.getInstance("X25519", realEc);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      real.init(key);
    }

    @Override
    protected void engineInit(Key key, AlgorithmParameterSpec params, SecureRandom random)
        throws InvalidKeyException {
      engineInit(key, random);
    }

    @Override
    protected Key engineDoPhase(Key key, boolean lastPhase) throws InvalidKeyException {
      if (mode == Refusal.DO_PHASE_REJECTS_EVERY_POINT) {
        throw new InvalidKeyException(LIBRARY_TEXT);
      }
      return real.doPhase(key, lastPhase);
    }

    @Override
    protected byte[] engineGenerateSecret() {
      return real.generateSecret();
    }

    @Override
    protected int engineGenerateSecret(byte[] s, int o) {
      try {
        return real.generateSecret(s, o);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    protected SecretKey engineGenerateSecret(String a) {
      throw new UnsupportedOperationException();
    }
  }
}
