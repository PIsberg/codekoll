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
