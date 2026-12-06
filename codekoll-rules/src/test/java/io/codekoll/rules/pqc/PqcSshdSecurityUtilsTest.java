package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.engine.testing.RuleTestHarness;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Apache SSHD 2.20.1's {@code SecurityUtils} wraps the JCA factories (#150), read with javap:
 * {@code getKeyPairGenerator("RSA")} is {@code KeyPairGenerator.getInstance("RSA")} through SSHD's
 * provider registrar, so each wrapper is reported as its JCA factory is. The stand-in carries SSHD's
 * package, which the matcher requires.
 */
class PqcSshdSecurityUtilsTest {

  private static final String SOURCE = """
      package org.apache.sshd.common;
      import static org.apache.sshd.common.T1.SecurityUtils.getSignature;
      class T1 {
        static final class SecurityUtils {
          static Object getKeyPairGenerator(String algorithm) { return null; }
          static Object getSignature(String algorithm) { return null; }
          static Object getKeyAgreement(String algorithm) { return null; }
          static Object getCipher(String transformation) { return null; }
          static Object getKeyFactory(String algorithm) { return null; }
          static Object getAlgorithmParameters(String algorithm) { return null; }
          static Object getMac(String algorithm) { return null; }
          static Object getMessageDigest(String algorithm) { return null; }
        }
        static final class KeyUtils {
          static final String RSA_ALGORITHM = "RSA";
        }
        static final class Other {
          static Object getKeyPairGenerator(String algorithm) { return null; }
        }
        void m(String fromConfig) throws Exception {
          SecurityUtils.getKeyPairGenerator("RSA"); // key
          SecurityUtils.getSignature("SHA256withECDSA"); // sig
          SecurityUtils.getKeyAgreement("ECDH"); // kex
          SecurityUtils.getCipher("RSA/ECB/OAEPWithSHA-256AndMGF1Padding"); // kex
          SecurityUtils.getKeyFactory("EC"); // key
          getSignature("Ed25519"); // sig
          SecurityUtils.getKeyPairGenerator("ML-DSA-65");
          SecurityUtils.getKeyPairGenerator(fromConfig);
          SecurityUtils.getCipher("AES/GCM/NoPadding");
          SecurityUtils.getMac("HmacSHA256");
          SecurityUtils.getMessageDigest("SHA-256");
          Other.getKeyPairGenerator("RSA");
        }
        void more() throws Exception {
          SecurityUtils.getAlgorithmParameters("EC"); // key
          SecurityUtils.getKeyFactory(KeyUtils.RSA_ALGORITHM); // key
          SecurityUtils.getSignature("NONEwithEdDSA"); // sig
        }
        void hybridWithJcaMlKem() throws Exception {
          SecurityUtils.getKeyAgreement("X25519");
          javax.crypto.KEM.getInstance("ML-KEM-768");
        }
        void hybridWithSshdMlKem() throws Exception {
          SecurityUtils.getKeyAgreement("X25519");
          SecurityUtils.getKeyPairGenerator("ML-KEM-768");
        }
      }
      """;

  @Test
  void reportsEachWrapperAsItsJcaFactory() {
    assertTagged("org.apache.sshd.common.T1", SOURCE);
  }

  /** The same calls outside SSHD's package are somebody else's. */
  @Test
  void ignoresTheSameCallsOutsideSshd() {
    String source = SOURCE.replace("package org.apache.sshd.common;", "package com.example.ssh;")
        .replace("import static org.apache.sshd.common.", "import static com.example.ssh.")
        .replaceAll(" // (sig|kex|key)", "");
    assertTagged("com.example.ssh.T1", source);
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
