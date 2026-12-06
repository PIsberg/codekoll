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
 * Google Tink 1.24.0's two {@code PemKeyType} enums (the deprecated {@code subtle} one and
 * {@code com.google.crypto.tink.PemKeyType}) and {@code SubtleUtil} (#150), read with javap. Each RSA or ECDSA
 * constant's {@code readKey(reader)} loads its key through {@code KeyFactory.getInstance(keyType)}, "RSA" or
 * "EC"; {@code SignaturePemKeysetReader.Builder.addPem(pem, constant)} turns the key into a Tink signature
 * verification key of the constant's algorithm (RSASSA-PSS, RSASSA-PKCS1, ECDSA, Ed25519 or ML-DSA); and
 * {@code SubtleUtil.toEcdsaAlgo(hash)} and {@code toRsaSsaPkcs1Algo(hash)} build the JCA signature name a later
 * {@code getInstance} is given. The stand-ins carry Tink's packages, which the matcher requires.
 */
class PqcTinkPemKeyTest {

  private static final String SOURCE = """
      package com.google.crypto.tink.subtle;
      import static com.google.crypto.tink.subtle.T2.PemKeyType.ECDSA_P384_SHA384;
      import java.io.BufferedReader;
      class T2 {
        enum HashType { SHA256 }
        enum PemKeyType {
          RSA_PSS_2048_SHA256, RSA_SIGN_PKCS1_3072_SHA256, ECDSA_P256_SHA256, ECDSA_P384_SHA384;
          Object readKey(BufferedReader reader) { return null; }
        }
        enum Other {
          ECDSA_P256_SHA256;
          Object readKey(BufferedReader reader) { return null; }
        }
        static final class SubtleUtil {
          static String toEcdsaAlgo(HashType hash) { return null; }
          static String toRsaSsaPkcs1Algo(HashType hash) { return null; }
          static String toDigestAlgo(HashType hash) { return null; }
        }
        static final class Elsewhere {
          static String toEcdsaAlgo(HashType hash) { return null; }
        }
        void m(BufferedReader reader) throws Exception {
          PemKeyType.ECDSA_P256_SHA256.readKey(reader); // key
          PemKeyType.RSA_PSS_2048_SHA256.readKey(reader); // key
          PemKeyType.RSA_SIGN_PKCS1_3072_SHA256.readKey(reader); // key
          ECDSA_P384_SHA384.readKey(reader); // key
          SubtleUtil.toEcdsaAlgo(HashType.SHA256); // sig
          SubtleUtil.toRsaSsaPkcs1Algo(HashType.SHA256); // sig
          SubtleUtil.toDigestAlgo(HashType.SHA256);
          Elsewhere.toEcdsaAlgo(HashType.SHA256);
          Other.ECDSA_P256_SHA256.readKey(reader);
          PemKeyType chosen = PemKeyType.ECDSA_P256_SHA256;
          for (PemKeyType type : PemKeyType.values()) {
            type.readKey(reader);
          }
        }
      }
      """;

  @Test
  void reportsKeysReadByAConstantAndBuiltSignatureNames() {
    assertTagged("com.google.crypto.tink.subtle.T2", SOURCE);
  }

  /** The top-level enum and its PEM keyset reader. */
  private static final String READER = """
      package com.google.crypto.tink;
      import java.io.BufferedReader;
      class T3 {
        enum PemKeyType {
          RSA_PSS_2048_SHA256, RSA_SIGN_PKCS1_2048_SHA256, ECDSA_P256_SHA256, ED25519, ML_DSA_65;
          Object readKey(BufferedReader reader) { return null; }
        }
        static final class SignaturePemKeysetReader {
          static Builder newBuilder() { return new Builder(); }
          static final class Builder {
            Builder addPem(String pem, PemKeyType type) { return this; }
          }
        }
        void m(String pem, BufferedReader reader, PemKeyType chosen) throws Exception {
          SignaturePemKeysetReader.Builder builder = SignaturePemKeysetReader.newBuilder();
          builder.addPem(pem, PemKeyType.ECDSA_P256_SHA256); // sig
          builder.addPem(pem, PemKeyType.RSA_PSS_2048_SHA256); // sig
          builder.addPem(pem, PemKeyType.RSA_SIGN_PKCS1_2048_SHA256); // sig
          builder.addPem(pem, PemKeyType.ED25519); // sig
          builder.addPem(pem, PemKeyType.ML_DSA_65);
          builder.addPem(pem, chosen);
          PemKeyType.RSA_PSS_2048_SHA256.readKey(reader); // key
          PemKeyType.ED25519.readKey(reader);
          PemKeyType.ML_DSA_65.readKey(reader);
        }
      }
      """;

  @Test
  void reportsTheTopLevelEnumAndItsKeysetReader() {
    assertTagged("com.google.crypto.tink.T3", READER);
    List<String> sig = RuleTestHarness.run(new PqcSignatureRule(), "com.google.crypto.tink.T3", READER)
        .findings().stream().map(Finding::message).toList();
    List<String> key = RuleTestHarness.run(new PqcKeyMaterialRule(), "com.google.crypto.tink.T3", READER)
        .findings().stream().map(Finding::message).toList();
    assertEquals(4, sig.size(), sig::toString);
    assertTrue(sig.get(0).startsWith("ECDSA "), sig.get(0));
    assertTrue(sig.get(1).startsWith("RSASSA-PSS "), sig.get(1));
    assertTrue(sig.get(2).startsWith("RSA "), sig.get(2));
    assertTrue(sig.get(3).startsWith("Ed25519 "), sig.get(3));
    assertEquals(1, key.size(), key::toString);
    assertTrue(key.get(0).startsWith("RSA "), key.get(0));
    String outside = READER.replace("package com.google.crypto.tink;", "package com.example.crypto;")
        .replaceAll(" // (sig|kex|key)", "");
    assertTagged("com.example.crypto.T3", outside);
  }

  @Test
  void namesTheJcaAlgorithm() {
    List<String> key = RuleTestHarness.run(new PqcKeyMaterialRule(), "com.google.crypto.tink.subtle.T2", SOURCE)
        .findings().stream().map(Finding::message).toList();
    List<String> sig = RuleTestHarness.run(new PqcSignatureRule(), "com.google.crypto.tink.subtle.T2", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertEquals(4, key.size(), key::toString);
    assertEquals(2, sig.size(), sig::toString);
    assertTrue(key.get(0).startsWith("EC "), key.get(0));
    // readKey loads every RSA constant's key through KeyFactory "RSA", PSS included.
    assertTrue(key.get(1).startsWith("RSA "), key.get(1));
    assertTrue(key.get(2).startsWith("RSA "), key.get(2));
    assertTrue(key.get(3).startsWith("EC "), key.get(3));
    assertTrue(sig.get(0).startsWith("ECDSA "), sig.get(0));
    assertTrue(sig.get(1).startsWith("RSA "), sig.get(1));
  }

  /** The same calls outside Tink's package are somebody else's. */
  @Test
  void ignoresTheSameCallsOutsideTink() {
    String source = SOURCE.replace("package com.google.crypto.tink.subtle;", "package com.example.crypto;")
        .replace("import static com.google.crypto.tink.subtle.", "import static com.example.crypto.")
        .replaceAll(" // (sig|kex|key)", "");
    assertTagged("com.example.crypto.T2", source);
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
