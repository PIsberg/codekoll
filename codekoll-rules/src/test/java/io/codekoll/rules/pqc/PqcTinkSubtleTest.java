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
 * Tink 1.24's subtle primitives (#150), read with javap: the signers and verifiers
 * ({@code new EcdsaSignJce(...)}, {@code Ed25519Sign.create(key)}), ECIES
 * ({@code EciesAeadHkdfHybridEncrypt.create(key)}, {@code new EciesHkdfSenderKem(key)}) and RSA-KEM
 * ({@code new RsaKemHybridEncrypt(...)}), constructed directly or through their static
 * {@code create}, and the create-only classes of signature.subtle, hybrid.subtle and jwt.subtle
 * ({@code EcdsaSigner.create(key)}). A subtle ECIES KEM beside ML-KEM is the hybrid, as for Bouncy
 * Castle's. Only a class whose qualified name is in Tink's package counts. The stand-ins carry
 * that package.
 */
class PqcTinkSubtleTest {

  private static final String SOURCE = """
      package com.google.crypto.tink.subtle;
      import static com.google.crypto.tink.subtle.T1.Ed25519Verify.create;
      class T1 {
        static class EcdsaSignJce { EcdsaSignJce(Object key) {} static Object create(Object key) { return null; } }
        static class Ed25519Sign { Ed25519Sign(byte[] key) {} static Object create(Object key) { return null; } }
        static class Ed25519Verify { static Object create(Object key) { return null; } }
        static class RsaSsaPssVerifyJce { RsaSsaPssVerifyJce(Object key) {} }
        static class EciesAeadHkdfHybridEncrypt { static Object create(Object key) { return null; } }
        static class EciesHkdfSenderKem { EciesHkdfSenderKem(Object key) {} }
        static class RsaKemHybridEncrypt { RsaKemHybridEncrypt(Object key) {} }
        static class EcdsaSigner { static Object create(Object key) { return null; } }
        static class RsaSsaPssVerifier { static Object create(Object key) { return null; } }
        static class EciesEncrypt { static Object create(Object key) { return null; } }
        static class JwtEcdsaPublicKeySign { static Object create(Object key) { return null; } }
        static class MlDsaSigner { static Object create(Object key) { return null; } }
        void m(Object key) {
          new EcdsaSignJce(key); // sig
          EcdsaSignJce.create(key); // sig
          new Ed25519Sign(new byte[32]); // sig
          Ed25519Sign.create(key); // sig
          create(key); // sig
          new RsaSsaPssVerifyJce(key); // sig
          EciesAeadHkdfHybridEncrypt.create(key); // kex
          new EciesHkdfSenderKem(key); // kex
          new RsaKemHybridEncrypt(key); // kex
          EcdsaSigner.create(key); // sig
          RsaSsaPssVerifier.create(key); // sig
          EciesEncrypt.create(key); // kex
          JwtEcdsaPublicKeySign.create(key); // sig
          MlDsaSigner.create(key);
        }
        void hybridWithMlKem(Object key) throws Exception {
          new EciesHkdfSenderKem(key);
          javax.crypto.KEM.getInstance("ML-KEM-768");
        }
      }
      """;

  @Test
  void reportsSubtlePrimitives() {
    assertTagged("com.google.crypto.tink.subtle.T1", SOURCE);
  }

  @Test
  void namesTheClassAndGivesTinkAdvice() {
    List<String> sig = RuleTestHarness.run(new PqcSignatureRule(), "com.google.crypto.tink.subtle.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(sig.get(0).startsWith("EcdsaSignJce ") && sig.get(0).contains("ML_DSA_65"), sig.get(0));
    List<String> kex = RuleTestHarness.run(new PqcKeyExchangeRule(), "com.google.crypto.tink.subtle.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(kex.get(2).startsWith("RsaKemHybridEncrypt ") && kex.get(2).contains("X_WING"), kex.get(2));
    assertTrue(sig.get(8).startsWith("JwtEcdsaPublicKeySign ") && sig.get(8).contains("JwtMlDsaParameters"),
        sig.get(8));
  }

  /** Classes of the same names outside Tink's package are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideTink() {
    String source = SOURCE.replace("com.google.crypto.tink.subtle", "com.example.crypto")
        .replaceAll(" // (sig|kex)", "");
    assertTagged("com.example.crypto.T1", source);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(Set.of(), lines(new PqcKeyMaterialRule(), className, source), "key material");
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
