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
 * Google Tink's named key templates (#150): {@code KeyTemplates.get("ECDSA_P256")} chooses the
 * algorithm by a string that the key managers register (names read from the tink 1.24.0 jar). Tink
 * matches the name exactly and throws on any other, so only registered spellings count. The
 * stand-ins carry Tink's package, which the matcher requires.
 */
class PqcTinkTemplateTest {

  private static final String TEMPLATES = """
      package com.google.crypto.tink;
      class T1 {
        static class KeyTemplates { static Object get(String name) { return null; } }
        static class KeysetHandle {
          static Object generateNew(Object template) { return null; }
          static Object generateEntryFromParametersName(String name) { return null; }
        }
        static final String ED = "ED25519";
        void m(String fromConfig) throws Exception {
          KeysetHandle.generateNew(KeyTemplates.get("ECDSA_P256")); // sig
          KeyTemplates.get("ED25519WithRawOutput"); // sig
          KeyTemplates.get(ED); // sig
          String name = "RSA_SSA_PSS_3072_SHA256_F4_RAW";
          KeyTemplates.get(name); // sig
          KeyTemplates.get("JWT_ES256"); // sig
          KeyTemplates.get("ECIES_P256_COMPRESSED_HKDF_HMAC_SHA256_AES128_GCM"); // kex
          KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_CHACHA20_POLY1305_RAW"); // kex
          KeyTemplates.get("ML_DSA_65");
          KeyTemplates.get("JWT_ML_DSA_65");
          KeyTemplates.get("SLH_DSA_SHA2_128S_RAW");
          KeyTemplates.get("AES128_GCM");
          KeyTemplates.get("JWT_HS256");
          KeyTemplates.get("ecdsa_p256");
          KeyTemplates.get("ECDSA_P256_NO_PREFIX");
          KeyTemplates.get(fromConfig);
          T1.KeyTemplates.get("ED25519_RAW"); // sig
          KeysetHandle.generateEntryFromParametersName("ECDSA_P384_SHA384"); // sig
          String reassigned = "ECDSA_P521";
          reassigned = fromConfig;
          KeyTemplates.get(reassigned);
        }
      }
      """;

  @Test
  void reportsClassicalTemplateNames() {
    assertTagged("com.google.crypto.tink.T1", TEMPLATES);
  }

  @Test
  void givesTheTinkAdviceForTheTemplatesUse() {
    List<String> signatures = messages(new PqcSignatureRule(), TEMPLATES);
    assertTrue(signatures.get(0).startsWith("ECDSA_P256 signatures") && signatures.get(0).contains("ML_DSA_65"),
        signatures.get(0));
    assertTrue(signatures.get(4).startsWith("JWT_ES256 JWT signatures")
        && signatures.get(4).contains("JwtMlDsaParameters")
        && signatures.get(4).contains("KeyTemplates.get(\"JWT_ML_DSA_65\")"), signatures.get(4));
    List<String> hybrid = messages(new PqcKeyExchangeRule(), TEMPLATES);
    assertTrue(hybrid.get(0).startsWith("ECIES_P256_COMPRESSED_HKDF_HMAC_SHA256_AES128_GCM hybrid encryption")
        && hybrid.get(0).contains("X-Wing"), hybrid.get(0));
  }

  /** The same class and names outside Tink are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideTink() {
    String source = TEMPLATES.replace("package com.google.crypto.tink;", "package com.example.tink;")
        .replaceAll(" // (sig|kex)", "");
    assertTagged("com.example.tink.T1", source);
  }

  private static List<String> messages(Rule rule, String source) {
    return RuleTestHarness.run(rule, "com.google.crypto.tink.T1", source).findings().stream()
        .map(Finding::message).toList();
  }

  /** One finding per call: a template passed on to generateNew is reported once, at the name. */
  @Test
  void reportsEachCallOnce() {
    assertEquals(tagged(source(), "// sig").size(), messages(new PqcSignatureRule(), TEMPLATES).size());
    assertEquals(tagged(source(), "// kex").size(), messages(new PqcKeyExchangeRule(), TEMPLATES).size());
  }

  private static String source() {
    return TEMPLATES;
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(Set.of(), lines(new PqcKeyMaterialRule(), className, source), "key material");
  }

  private static Set<Long> lines(Rule rule, String className, String source) {
    var result = RuleTestHarness.run(rule, className, source);
    assertTrue(result.skippedFiles().isEmpty(), result.skippedFiles()::toString);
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
