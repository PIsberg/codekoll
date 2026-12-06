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
 * Tink calls written without their owner (#150): statically imported template methods
 * ({@code ecdsaP256Template()}), parameter builders ({@code builder()}), template factories and
 * {@code KeyTemplates.get("...")}. The call is resolved to the method it names, so only a static
 * method declared by Tink's own classes counts, as for the qualified form; a parameter builder's own
 * instance method of the same name does not. A builder is reported under its class's name. The stand-ins carry Tink's
 * package, which the matcher requires.
 */
class PqcTinkStaticCallTest {

  private static final String SOURCE = """
      package com.google.crypto.tink.signature;
      import static com.google.crypto.tink.signature.T1.EcdsaSignKeyManager.ecdsaP256Template;
      import static com.google.crypto.tink.signature.T1.Ed25519PrivateKeyManager.ed25519Template;
      import static com.google.crypto.tink.signature.T1.EcdsaParameters.builder;
      import static com.google.crypto.tink.signature.T1.SignatureKeyTemplates.createEcdsaKeyTemplate;
      import static com.google.crypto.tink.signature.T1.KeyTemplates.get;
      import static com.google.crypto.tink.signature.T1.KeysetHandle.generateEntryFromParametersName;
      import static com.google.crypto.tink.signature.T1.RsaSsaPssParameters.create;
      import static com.google.crypto.tink.signature.T1.EciesAeadHkdfPrivateKeyManager
          .eciesP256HkdfHmacSha256Aes128GcmTemplate;
      class T1 {
        static class EcdsaSignKeyManager { static Object ecdsaP256Template() { return null; } }
        static class Ed25519PrivateKeyManager { static Object ed25519Template() { return null; } }
        static class EcdsaParameters { static Object builder() { return null; } }
        static class SignatureKeyTemplates { static Object createEcdsaKeyTemplate(int a) { return null; } }
        static class KeyTemplates { static Object get(String name) { return null; } }
        static class RsaSsaPssParameters { static Object create() { return null; } }
        static class EciesAeadHkdfPrivateKeyManager {
          static Object eciesP256HkdfHmacSha256Aes128GcmTemplate() { return null; }
        }
        static class Ed25519Parameters {
          Object create() { return null; }
          void self() {
            create();
          }
        }
        static class KeysetHandle { static Object generateEntryFromParametersName(String name) { return null; } }
        void m(String fromConfig) {
          ecdsaP256Template(); // sig
          ed25519Template(); // sig
          builder(); // sig
          createEcdsaKeyTemplate(1); // sig
          get("ECDSA_P256"); // sig
          get("ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM"); // kex
          get("ML_DSA_65");
          generateEntryFromParametersName("RSA_SSA_PSS_3072_SHA256_F4"); // sig
          create(); // sig
          eciesP256HkdfHmacSha256Aes128GcmTemplate(); // kex
          get(fromConfig);
        }
        static class Own {
          static Object builder() { return null; }
          static Object get(String name) { return null; }
          static Object ecdsaP256Template() { return null; }
          void m() {
            builder();
            get("ECDSA_P256");
            ecdsaP256Template();
          }
        }
      }
      """;

  @Test
  void reportsStaticallyImportedTinkCalls() {
    assertTagged("com.google.crypto.tink.signature.T1", SOURCE);
  }

  @Test
  void namesTheTemplateOrParameters() {
    List<String> messages = RuleTestHarness.run(new PqcSignatureRule(), "com.google.crypto.tink.signature.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(messages.get(0).startsWith("ecdsaP256Template "), messages.get(0));
    assertTrue(messages.get(2).startsWith("EcdsaParameters "), messages.get(2));
    assertTrue(messages.get(4).startsWith("ECDSA_P256 "), messages.get(4));
  }

  /** The same calls outside Tink's package are somebody else's. */
  @Test
  void ignoresTheSameCallsOutsideTink() {
    String source = SOURCE.replace("com.google.crypto.tink.signature", "com.example.crypto")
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
