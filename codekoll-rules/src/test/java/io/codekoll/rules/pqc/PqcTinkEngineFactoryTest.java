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
 * Google Tink 1.24.0's {@code EngineFactory} wraps the JCA factories (#150), read with javap:
 * {@code EngineFactory.KEY_AGREEMENT.getInstance("ECDH")} is {@code KeyAgreement.getInstance("ECDH")}
 * through Tink's provider list, so each asymmetric one is reported as its JCA factory is; so is an
 * {@code EngineWrapper<T>} it builds on, {@code new EngineWrapper.TKeyAgreement().getInstance("ECDH",
 * provider)}. The stand-in carries Tink's package, which the matcher requires.
 */
class PqcTinkEngineFactoryTest {

  private static final String SOURCE = """
      package com.google.crypto.tink.subtle;
      import static com.google.crypto.tink.subtle.T1.EngineFactory.KEY_AGREEMENT;
      class T1 {
        static final class EngineFactory<W, T> {
          static final EngineFactory<Object, javax.crypto.Cipher> CIPHER = new EngineFactory<>();
          static final EngineFactory<Object, javax.crypto.Mac> MAC = new EngineFactory<>();
          static final EngineFactory<Object, java.security.Signature> SIGNATURE = new EngineFactory<>();
          static final EngineFactory<Object, java.security.MessageDigest> MESSAGE_DIGEST = new EngineFactory<>();
          static final EngineFactory<Object, javax.crypto.KeyAgreement> KEY_AGREEMENT = new EngineFactory<>();
          static final EngineFactory<Object, java.security.KeyPairGenerator> KEY_PAIR_GENERATOR =
              new EngineFactory<>();
          static final EngineFactory<Object, java.security.KeyFactory> KEY_FACTORY = new EngineFactory<>();
          T getInstance(String algorithm) { return null; }
        }
        interface EngineWrapper<T> {
          T getInstance(String algorithm, java.security.Provider provider);
          class TKeyAgreement implements EngineWrapper<javax.crypto.KeyAgreement> {
            public javax.crypto.KeyAgreement getInstance(String algorithm, java.security.Provider provider) {
              return null;
            }
          }
          class TSignature implements EngineWrapper<java.security.Signature> {
            public java.security.Signature getInstance(String algorithm, java.security.Provider provider) {
              return null;
            }
          }
          class TKeyPairGenerator implements EngineWrapper<java.security.KeyPairGenerator> {
            public java.security.KeyPairGenerator getInstance(String algorithm, java.security.Provider provider) {
              return null;
            }
          }
          class TMac implements EngineWrapper<javax.crypto.Mac> {
            public javax.crypto.Mac getInstance(String algorithm, java.security.Provider provider) {
              return null;
            }
          }
        }
        static final class Other {
          static final Other KEY_AGREEMENT = new Other();
          Object getInstance(String algorithm) { return null; }
        }
        void m(String fromConfig) throws Exception {
          EngineFactory.KEY_AGREEMENT.getInstance("ECDH"); // kex
          EngineFactory.CIPHER.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding"); // kex
          EngineFactory.SIGNATURE.getInstance("SHA256withECDSA"); // sig
          EngineFactory.KEY_PAIR_GENERATOR.getInstance("EC"); // key
          EngineFactory.KEY_FACTORY.getInstance("RSA"); // key
          KEY_AGREEMENT.getInstance("X25519"); // kex
          EngineFactory.CIPHER.getInstance("AES/GCM/NoPadding");
          EngineFactory.MAC.getInstance("HmacSHA256");
          EngineFactory.MESSAGE_DIGEST.getInstance("SHA-256");
          EngineFactory.KEY_PAIR_GENERATOR.getInstance("ML-DSA-65");
          EngineFactory.KEY_AGREEMENT.getInstance(fromConfig);
          Other.KEY_AGREEMENT.getInstance("ECDH");
        }
        void held(EngineFactory<Object, java.security.Signature> parameter) throws Exception {
          EngineFactory<Object, javax.crypto.Cipher> cipher = EngineFactory.CIPHER;
          cipher.getInstance("RSA/ECB/PKCS1Padding"); // kex
          parameter.getInstance("SHA256withRSA"); // sig
          new EngineFactory<Object, javax.crypto.KeyAgreement>().getInstance("DH"); // kex
        }
        void wrappers(java.security.Provider provider, EngineWrapper<java.security.KeyFactory> held,
            EngineWrapper.TSignature signatures) throws Exception {
          new EngineWrapper.TKeyAgreement().getInstance("ECDH", provider); // kex
          signatures.getInstance("SHA256withRSA", provider); // sig
          held.getInstance("EC", provider); // key
          new EngineWrapper.TMac().getInstance("HmacSHA256", provider);
          held.getInstance("ML-DSA-65", provider);
        }
        @SuppressWarnings({"rawtypes", "unchecked"})
        void rawReceivers(EngineWrapper rawWrapper, EngineFactory rawFactory, java.security.Provider provider)
            throws Exception {
          rawWrapper.getInstance("ECDH", provider);
          rawFactory.getInstance("ECDH");
        }
        void wrapperHybrid(java.security.Provider provider) throws Exception {
          new EngineWrapper.TKeyAgreement().getInstance("X25519", provider);
          new EngineWrapper.TKeyPairGenerator().getInstance("ML-KEM-768", provider);
        }
        void hybridWithJcaMlKem() throws Exception {
          EngineFactory.KEY_AGREEMENT.getInstance("ECDH");
          javax.crypto.KEM.getInstance("ML-KEM-768");
        }
        void hybridWithTinkMlKem() throws Exception {
          javax.crypto.KeyAgreement.getInstance("X25519"); // partner
          EngineFactory.KEY_PAIR_GENERATOR.getInstance("ML-KEM-768");
        }
      }
      """;

  @Test
  void reportsEachEngineAsItsJcaFactory() {
    assertTagged("com.google.crypto.tink.subtle.T1", SOURCE);
  }

  @Test
  void namesTheJcaAlgorithm() {
    List<String> key = RuleTestHarness.run(new PqcKeyMaterialRule(), "com.google.crypto.tink.subtle.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(key.get(0).startsWith("EC "), key.get(0));
    assertTrue(key.get(1).startsWith("RSA "), key.get(1));
  }

  /**
   * The same calls outside Tink's package are somebody else's; the JDK agreement that Tink's ML-KEM
   * generator made a hybrid is then reported.
   */
  @Test
  void ignoresTheSameCallsOutsideTink() {
    String source = SOURCE.replace("package com.google.crypto.tink.subtle;", "package com.example.crypto;")
        .replace("import static com.google.crypto.tink.subtle.", "import static com.example.crypto.")
        .replaceAll(" // (sig|kex|key)", "")
        // Without Tink's ML-KEM generator beside it, the JDK's X25519 agreement has no hybrid partner.
        .replace(" // partner", " // kex");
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
