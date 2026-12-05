package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.engine.testing.RuleTestHarness;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The Bouncy Castle 1.87 lightweight classes #150 listed as still unclassified: pairing-based
 * (SM9, SAKKE, BLS), elliptic-curve Schnorr (BIP340), RSA blind signatures, Cramer-Shoup and
 * Naccache-Stern. Most have no drop-in post-quantum replacement, and their advice says what is
 * missing; Cramer-Shoup gets the usual ML-KEM advice.
 */
class PqcBouncyCastleClassesTest {

  private static final String FIXTURE = """
      package org.bouncycastle.crypto;
      class T1 {
        static class SM9Signer {} static class BLSSigner {} static class BIP340Signer {}
        static class RSABlindSignatureClient { RSABlindSignatureClient(Object p, Object k) {} }
        static class RSABlindSignatureServer { RSABlindSignatureServer(Object k) {} }
        static class RSABlindingEngine { void init(boolean forEncryption, Object params) {} }
        static class ECCSISigner {} static class MLKEMGenerator {}
        static class CramerShoupParametersGenerator {}
        static class PSSSigner { PSSSigner(Object engine, Object digest, int salt) {} }
        static class SM9KeyExchange {} static class SM9KEMGenerator {} static class SM9KEMExtractor {}
        static class SAKKEKEMSGenerator {} static class SAKKEKEMExtractor {} static class SM9Engine {}
        static class CramerShoupCoreEngine {} static class NaccacheSternEngine {}
        static class BLSKeyPairGenerator {} static class SM9SigMasterKeyPairGenerator {}
        static class SM9EncMasterKeyPairGenerator {} static class CramerShoupKeyPairGenerator {}
        static class NaccacheSternKeyPairGenerator {}
        void sign(Object params, Object key) {
          new SM9Signer(); // sig
          new BLSSigner(); // sig
          new BIP340Signer(); // sig
          new RSABlindSignatureClient(params, key); // sig
          new RSABlindSignatureServer(key); // sig
          new PSSSigner(new RSABlindingEngine(), null, 20); // sig
          RSABlindingEngine unblind = new RSABlindingEngine(); // sig
          new ECCSISigner(); // sig
        }
        void blindThroughLocals(Object params) {
          RSABlindingEngine blinding = new RSABlindingEngine();
          new PSSSigner(blinding, null, 20); // sig
          RSABlindingEngine unblinding = new RSABlindingEngine(); // sig
          unblinding.init(false, params);
        }
        void hybridIdentityBasedKem() {
          new SM9KEMGenerator();
          new MLKEMGenerator();
        }
        void jcaSignature() throws Exception {
          java.security.Signature.getInstance("SM9"); // sig
        }
        void jcaAgreement() throws Exception {
          javax.crypto.KeyAgreement.getInstance("SM9"); // kex
          javax.crypto.KEM.getInstance("SM9-KEM"); // kex
        }
        void jcaKeys() throws Exception {
          java.security.KeyPairGenerator.getInstance("SM9-SIGN"); // km
        }
        void cramerShoupParameters() {
          new CramerShoupParametersGenerator(); // km
        }
        void establish() {
          new SM9KeyExchange(); // kex
          new SM9KEMGenerator(); // kex
          new SM9KEMExtractor(); // kex
          new SAKKEKEMSGenerator(); // kex
          new SAKKEKEMExtractor(); // kex
          new SM9Engine(); // kex
          new CramerShoupCoreEngine(); // kex
          new NaccacheSternEngine(); // kex
        }
        void blsKeys() {
          new BLSKeyPairGenerator(); // km
        }
        void sm9SigningKeys() {
          new SM9SigMasterKeyPairGenerator(); // km
        }
        void sm9EncryptionKeys() {
          new SM9EncMasterKeyPairGenerator(); // km
        }
        void cramerShoupKeys() {
          new CramerShoupKeyPairGenerator(); // km
        }
        void naccacheSternKeys() {
          new NaccacheSternKeyPairGenerator(); // km
        }
      }
      """;

  /** One finding per tagged line: the engine inside PSSSigner is the signer's, not a second one. */
  @Test
  void reportsTheRemainingClassicalClassesOncePerSite() {
    assertEquals(tagged("// sig"), lines(new PqcSignatureRule()));
    assertEquals(tagged("// kex"), lines(new PqcKeyExchangeRule()));
    assertEquals(tagged("// km"), lines(new PqcKeyMaterialRule()));
  }

  @Test
  void namesWhatHasNoPostQuantumReplacement() {
    Rule sig = new PqcSignatureRule();
    assertMessage(sig, "SM9Signer signatures are quantum-vulnerable: a future quantum computer can forge them.",
        "identity-based (pairing-based)", "ML-DSA");
    assertMessage(sig, "ECCSISigner signatures", "ECCSI is identity-based,", "ML-DSA");
    assertMessage(sig, "BLSSigner signatures", "No standardized post-quantum signature aggregates", "96 bytes");
    assertMessage(sig, "BIP340Signer signatures", "the protocol that verifies them");
    assertMessage(sig, "RSABlindSignatureClient signatures", "RFC 9474");
    assertMessage(sig, "RSABlindingEngine signatures", "blind signature");
    assertMessage(sig, "PSSSigner signatures", "RFC 9474");
    assertMessage(sig, "SM9 signatures", "identity-based (pairing-based)");
    Rule kex = new PqcKeyExchangeRule();
    assertMessage(kex, "SAKKEKEMSGenerator key encapsulation is quantum-vulnerable",
        "SAKKE is identity-based (pairing-based)", "ML-KEM");
    assertMessage(kex, "SM9KeyExchange key agreement is quantum-vulnerable", "SM9 is identity-based");
    assertMessage(kex, "SM9Engine encryption is quantum-vulnerable", "SM9 is identity-based");
    assertMessage(kex, "SM9-KEM key encapsulation is", "SM9 is identity-based");
    assertMessage(kex, "NaccacheSternEngine encryption", "homomorphic", "addCryptedBlocks");
    assertMessage(kex, "CramerShoupCoreEngine encryption", "ML-KEM");
    Rule km = new PqcKeyMaterialRule();
    assertMessage(km, "BLSKeyPairGenerator keys are quantum-vulnerable: a future quantum computer can forge "
        + "signatures made with them.", "aggregates");
    assertMessage(km, "SM9EncMasterKeyPairGenerator keys", "data encrypted to them", "ML-KEM");
    assertMessage(km, "SM9-SIGN keys", "SM9 is identity-based");
    assertMessage(km, "NaccacheSternKeyPairGenerator keys", "homomorphic");
  }

  /** Every class the advice names is a catalog row, so a renamed row cannot orphan its advice. */
  @Test
  void everyClassWithItsOwnAdviceIsListed() {
    for (String name : PqcGuidance.classesWithOwnAdvice()) {
      assertTrue(PqcCatalog.classifyClass(name).isPresent(), name);
    }
  }

  private static void assertMessage(Rule rule, String prefix, String... fragments) {
    List<String> matching = messages(rule).stream().filter(m -> m.startsWith(prefix)).toList();
    assertTrue(!matching.isEmpty(), () -> prefix + " in " + messages(rule));
    for (String message : matching) {
      for (String fragment : fragments) {
        assertTrue(message.contains(fragment), () -> fragment + " missing in " + message);
      }
    }
  }

  private static List<Long> lines(Rule rule) {
    var result = RuleTestHarness.run(rule, "org.bouncycastle.crypto.T1", FIXTURE);
    assertTrue(result.skippedFiles().isEmpty(), result.skippedFiles()::toString);
    return result.findings().stream().map(Finding::line).sorted().collect(Collectors.toList());
  }

  private static List<String> messages(Rule rule) {
    return RuleTestHarness.run(rule, "org.bouncycastle.crypto.T1", FIXTURE).findings().stream()
        .sorted(java.util.Comparator.comparingLong(Finding::line))
        .map(Finding::message)
        .toList();
  }

  private static List<Long> tagged(String tag) {
    List<Long> lines = new ArrayList<>();
    String[] source = FIXTURE.split("\n", -1);
    for (int i = 0; i < source.length; i++) {
      if (source[i].endsWith(tag)) {
        lines.add(i + 1L);
      }
    }
    return lines;
  }
}
