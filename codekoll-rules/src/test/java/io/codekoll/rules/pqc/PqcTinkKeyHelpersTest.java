package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.engine.testing.RuleTestHarness;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Google Tink 1.24.0's subtle key generation and raw agreement helpers (#150), read with javap:
 * {@code EllipticCurves.generateKeyPair(CurveType.NIST_P256)}, {@code X25519.generatePrivateKey()},
 * {@code Ed25519Sign.KeyPair.newKeyPair()} and the two {@code computeSharedSecret} methods choose a
 * classical algorithm without any Tink parameters class, so each is the JCA request it stands for:
 * {@code EllipticCurves.getEcPublicKey}/{@code getEcPrivateKey} load a key as a key factory does, and
 * {@code getNistP256Params()}/{@code getCurveSpec(...)} describe one like {@code new ECParameterSpec}.
 * The stand-ins carry Tink's package, which the matcher requires.
 */
class PqcTinkKeyHelpersTest {

  private static final String SOURCE = """
      package com.google.crypto.tink.subtle;
      import static com.google.crypto.tink.subtle.T1.X25519.generatePrivateKey;
      class T1 {
        static final class EllipticCurves {
          enum CurveType { NIST_P256 }
          static Object generateKeyPair(CurveType curve) { return null; }
          static Object getNistP256Params() { return null; }
          static Object getNistP384Params() { return null; }
          static Object getNistP521Params() { return null; }
          static Object getCurveSpec(CurveType curve) { return null; }
          static Object getEcPublicKey(byte[] encoded) { return null; }
          static Object getEcPrivateKey(CurveType curve, byte[] encoded) { return null; }
          static byte[] computeSharedSecret(Object privateKey, Object publicKey) { return null; }
        }
        static final class X25519 {
          static byte[] generatePrivateKey() { return null; }
          static byte[] computeSharedSecret(byte[] privateKey, byte[] peer) { return null; }
          static byte[] publicFromPrivate(byte[] privateKey) { return null; }
        }
        static final class Ed25519Sign {
          static final class KeyPair {
            static KeyPair newKeyPair() { return null; }
            static KeyPair newKeyPairFromSeed(byte[] seed) { return null; }
          }
        }
        static final class Other {
          static byte[] generatePrivateKey() { return null; }
          static byte[] computeSharedSecret(byte[] privateKey, byte[] peer) { return null; }
          static final class KeyPair {
            static KeyPair newKeyPair() { return null; }
          }
        }
        static final class HybridInternal {
          interface X25519 {
            byte[] computeSharedSecret(byte[] privateKey, byte[] peer);
          }
        }
        void m(Object privateKey, Object publicKey, byte[] secret, byte[] peer) throws Exception {
          EllipticCurves.generateKeyPair(EllipticCurves.CurveType.NIST_P256); // key
          EllipticCurves.computeSharedSecret(privateKey, publicKey); // kex
          X25519.generatePrivateKey(); // key
          X25519.computeSharedSecret(secret, peer); // kex
          Ed25519Sign.KeyPair.newKeyPair(); // key
          Ed25519Sign.KeyPair.newKeyPairFromSeed(secret); // key
          generatePrivateKey(); // key
          EllipticCurves.getEcPublicKey(secret); // key
          EllipticCurves.getEcPrivateKey(EllipticCurves.CurveType.NIST_P256, secret); // key
          X25519.publicFromPrivate(secret);
          Other.generatePrivateKey();
          Other.computeSharedSecret(secret, peer);
          Other.KeyPair.newKeyPair();
        }
        void instanceAgreement(HybridInternal.X25519 x25519, byte[] secret, byte[] peer) {
          x25519.computeSharedSecret(secret, peer);
        }
        void curveParametersAlone() throws Exception {
          EllipticCurves.getNistP256Params(); // key
          EllipticCurves.getNistP384Params(); // key
          EllipticCurves.getNistP521Params(); // key
          EllipticCurves.getCurveSpec(EllipticCurves.CurveType.NIST_P256); // key
        }
        void curveParametersBesideGeneration() throws Exception {
          EllipticCurves.getNistP256Params();
          EllipticCurves.getNistP384Params();
          EllipticCurves.getNistP521Params();
          EllipticCurves.getCurveSpec(EllipticCurves.CurveType.NIST_P256);
          EllipticCurves.generateKeyPair(EllipticCurves.CurveType.NIST_P256); // key
        }
        void castBesideGeneration() throws Exception {
          Object pair = EllipticCurves.generateKeyPair(EllipticCurves.CurveType.NIST_P256); // key
          java.security.interfaces.ECPublicKey key = (java.security.interfaces.ECPublicKey) pair; // cast
        }
        void hybridWithMlKem(byte[] secret, byte[] peer) throws Exception {
          X25519.computeSharedSecret(secret, peer);
          javax.crypto.KEM.getInstance("ML-KEM-768");
        }
      }
      """;

  @Test
  void reportsEachHelperAsItsJcaRequest() {
    assertTagged("com.google.crypto.tink.subtle.T1", SOURCE);
  }

  @Test
  void namesTheJcaAlgorithm() {
    List<String> key = RuleTestHarness.run(new PqcKeyMaterialRule(), "com.google.crypto.tink.subtle.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    List<String> kex = RuleTestHarness.run(new PqcKeyExchangeRule(), "com.google.crypto.tink.subtle.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(key.get(0).startsWith("EC "), key.get(0));
    assertTrue(key.get(1).startsWith("X25519 "), key.get(1));
    assertTrue(key.get(2).startsWith("Ed25519 "), key.get(2));
    assertTrue(key.get(3).startsWith("Ed25519 "), key.get(3));
    assertTrue(key.get(5).startsWith("EC "), key.get(5));
    assertTrue(key.get(7).startsWith("EC "), key.get(7));
    assertTrue(kex.get(0).startsWith("ECDH "), kex.get(0));
    assertTrue(kex.get(1).startsWith("X25519 "), kex.get(1));
  }

  /**
   * The same calls outside Tink's package are somebody else's; the cast beside the generation call is
   * then reported, since no request of its family exempts it.
   */
  @Test
  void ignoresTheSameCallsOutsideTink() {
    String source = SOURCE.replace("package com.google.crypto.tink.subtle;", "package com.example.crypto;")
        .replace("import static com.google.crypto.tink.subtle.", "import static com.example.crypto.")
        .replaceAll(" // (sig|kex|key)", "")
        // Without the generation call in Tink, nothing exempts the cast.
        .replace(" // cast", " // key");
    assertTagged("com.example.crypto.T1", source);
  }

  /**
   * {@code internal.EllipticCurvesUtil.NIST_P256_PARAMS} and its P-384 and P-521 siblings (1.24.0, read
   * with javap) are the {@code ECParameterSpec} that {@code getNistP256Params()} returns, so a use that
   * picks one describes an EC key the same way. A comparison only tests a spec already chosen, also
   * through its curve or in parentheses, and so does one of the helper's result.
   */
  private static final String CURVE_PARAMS = """
      package com.google.crypto.tink.internal;
      import static com.google.crypto.tink.internal.T5.EllipticCurvesUtil.NIST_P384_PARAMS;
      class T5 {
        static final class Spec { Object getCurve() { return null; } }
        static final class EllipticCurvesUtil {
          static final Spec NIST_P256_PARAMS = null;
          static final Spec NIST_P384_PARAMS = null;
          static final Spec NIST_P521_PARAMS = null;
          static final Spec TWO = null;
          static boolean isSameEcParameterSpec(Object a, Object b) { return false; }
          static boolean isNistEcParameterSpec(Object spec) { return false; }
        }
        static final class EllipticCurves {
          static Spec getNistP256Params() { return null; }
          static Spec getNistP384Params() { return null; }
        }
        static final class Other { static final Object NIST_P256_PARAMS = null; }
        Object m() {
          Object a = EllipticCurvesUtil.NIST_P256_PARAMS; // key
          Object b = NIST_P384_PARAMS; // key
          Object curve = EllipticCurvesUtil.NIST_P384_PARAMS.getCurve(); // key
          Object two = EllipticCurvesUtil.TWO;
          return EllipticCurvesUtil.NIST_P521_PARAMS; // key
        }
        boolean compared(Spec spec, java.util.List<Spec> specs) {
          return spec == EllipticCurvesUtil.NIST_P256_PARAMS
              || spec != EllipticCurvesUtil.NIST_P256_PARAMS
              || spec == (EllipticCurvesUtil.NIST_P521_PARAMS)
              || EllipticCurvesUtil.isSameEcParameterSpec(spec, EllipticCurvesUtil.NIST_P384_PARAMS)
              || EllipticCurvesUtil.isNistEcParameterSpec(EllipticCurvesUtil.NIST_P384_PARAMS)
              || spec.equals(NIST_P384_PARAMS)
              || EllipticCurvesUtil.NIST_P521_PARAMS.equals(spec)
              || (EllipticCurvesUtil.NIST_P521_PARAMS).equals(spec)
              || specs.contains(NIST_P384_PARAMS)
              || spec.getCurve().equals(EllipticCurvesUtil.NIST_P256_PARAMS.getCurve())
              || NIST_P384_PARAMS.getCurve().equals(spec.getCurve());
        }
        boolean helperCompared(Spec spec) {
          return spec == EllipticCurves.getNistP256Params()
              || spec.equals(EllipticCurves.getNistP384Params())
              || EllipticCurvesUtil.isSameEcParameterSpec(spec, EllipticCurves.getNistP256Params());
        }
        Object other() {
          return Other.NIST_P256_PARAMS;
        }
        void beside() throws Exception {
          java.security.KeyPairGenerator.getInstance("EC"); // key
          Object spec = EllipticCurvesUtil.NIST_P256_PARAMS;
        }
      }
      """;

  @Test
  void reportsTinkCurveParameterConstants() {
    assertTagged("com.google.crypto.tink.internal.T5", CURVE_PARAMS);
  }

  @Test
  void ignoresCurveParameterConstantsOutsideTink() {
    // Only the generator beside them stays reported.
    String source = CURVE_PARAMS.replace("com.google.crypto.tink.internal", "com.example.crypto")
        .replaceAll("(NIST_P\\d+_PARAMS[^;]*;) // key", "$1");
    assertTagged("com.example.crypto.T5", source);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(tagged(source, "// key"), lines(new PqcKeyMaterialRule(), className, source), "key material");
  }

  private static Set<Long> lines(Rule rule, String className, String source) {
    var result = RuleTestHarness.run(rule, className, source);
    assertTrue(result.skippedFiles().isEmpty(), result.skippedFiles()::toString);
    assertTrue(result.ruleFailures().isEmpty(), result.ruleFailures()::toString);
    return result.findings().stream().map(Finding::line).collect(Collectors.toCollection(TreeSet::new));
  }

  private static Set<Long> tagged(String source, String tag) {
    Set<Long> lines = new TreeSet<>();
    String[] text = source.split("\n", -1);
    for (int i = 0; i < text.length; i++) {
      if (text[i].endsWith(tag)) {
        lines.add(i + 1L);
      }
    }
    return lines;
  }
}
