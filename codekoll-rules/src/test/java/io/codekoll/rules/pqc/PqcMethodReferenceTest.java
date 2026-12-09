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
 * A method reference to a library method that chooses an algorithm is the call written without its
 * arguments (#166): {@code BLS12_381BasicScheme::sign} signs as the call does. Only the matchers that
 * read no argument apply: the BLS12_381 scheme methods, and Tink's parameter factories, key-manager
 * templates and template classes. The reference is resolved to a static method declared by the
 * library's own class, so a project class of the same name, an instance method and the same source
 * outside the library's package are silent. The stand-ins carry the libraries' packages.
 */
class PqcMethodReferenceTest {

  private static final String BLS = """
      package org.bouncycastle.crypto.bls;
      import java.math.BigInteger;
      import java.util.function.BiFunction;
      import java.util.function.Function;
      class R1 {
        static final class BLS12_381BasicScheme {
          private BLS12_381BasicScheme() {}
          static BigInteger keyGen(byte[] ikm, byte[] info) { return null; }
          static Object skToPk(BigInteger sk) { return null; }
          static Object sign(BigInteger sk, byte[] m) { return null; }
        }
        static final class BLS12_381Aggregation {
          static Object aggregate(Object[] signatures) { return null; }
        }
        static final class Helper {
          static Object sign(BigInteger sk, byte[] m) { return null; }
        }
        void m() {
          BiFunction<byte[], byte[], BigInteger> gen = BLS12_381BasicScheme::keyGen; // km
          BiFunction<BigInteger, byte[], Object> signer = BLS12_381BasicScheme::sign; // sig
          Function<Object[], Object> agg = R1.BLS12_381Aggregation::aggregate; // sig
          Function<BigInteger, Object> pk = BLS12_381BasicScheme::skToPk;
          BiFunction<BigInteger, byte[], Object> other = Helper::sign;
        }
      }
      """;

  private static final String TINK = """
      package com.google.crypto.tink.signature;
      import java.util.function.Function;
      import java.util.function.Supplier;
      class R2 {
        static class EcdsaSignKeyManager { static Object ecdsaP256Template() { return null; } }
        static class EcdsaParameters { static Object builder() { return null; } }
        static class EciesAeadHkdfPrivateKeyManager {
          static Object eciesP256HkdfHmacSha256Aes128GcmTemplate() { return null; }
        }
        static class KeyTemplates { static Object get(String name) { return null; } }
        static class Ed25519Parameters { Object create() { return null; } }
        static class Own { static Object ecdsaP256Template() { return null; } }
        void m() {
          Supplier<Object> template = EcdsaSignKeyManager::ecdsaP256Template; // sig
          Supplier<Object> builder = EcdsaParameters::builder; // sig
          Supplier<Object> hybrid = EciesAeadHkdfPrivateKeyManager::eciesP256HkdfHmacSha256Aes128GcmTemplate; // kex
          Function<String, Object> byName = KeyTemplates::get;
          Function<Ed25519Parameters, Object> instance = Ed25519Parameters::create;
          Supplier<Object> own = Own::ecdsaP256Template;
        }
      }
      """;

  @Test
  void reportsReferencesToTheBlsSchemeMethods() {
    assertTagged("org.bouncycastle.crypto.bls.R1", BLS);
  }

  @Test
  void reportsReferencesToTinkFactoriesAndTemplates() {
    assertTagged("com.google.crypto.tink.signature.R2", TINK);
  }

  @Test
  void namesTheReferencedMethod() {
    var messages = RuleTestHarness.run(new PqcSignatureRule(), "com.google.crypto.tink.signature.R2", TINK)
        .findings().stream().map(Finding::message).toList();
    assertTrue(messages.get(0).startsWith("ecdsaP256Template "), messages.get(0));
  }

  /** The same references outside the libraries' packages are somebody else's. */
  @Test
  void ignoresTheSameReferencesOutsideTheLibraries() {
    String bls = BLS.replace("org.bouncycastle.crypto.bls", "com.example.bls").replaceAll(" // (sig|km|kex)", "");
    assertTagged("com.example.bls.R1", bls);
    String tink = TINK.replace("com.google.crypto.tink.signature", "com.example.tink")
        .replaceAll(" // (sig|km|kex)", "");
    assertTagged("com.example.tink.R2", tink);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(tagged(source, "// km"), lines(new PqcKeyMaterialRule(), className, source), "key material");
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
