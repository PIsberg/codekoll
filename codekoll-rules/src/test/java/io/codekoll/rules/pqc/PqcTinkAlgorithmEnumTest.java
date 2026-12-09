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
 * Tink 1.24's algorithm enums (#150), read with javap: the proto enums {@code HpkeKem} and
 * {@code JwtEcdsaAlgorithm}/{@code JwtRsaSsaPkcs1Algorithm}/{@code JwtRsaSsaPssAlgorithm} that key
 * formats are built from, and the JWT parameter classes' own {@code Algorithm} constants
 * ({@code JwtEcdsaParameters.Algorithm.ES256}). The stand-ins carry Tink's packages, which the matcher
 * requires.
 */
class PqcTinkAlgorithmEnumTest {

  @Test
  void reportsTheProtoEnums() {
    assertTagged("com.google.crypto.tink.proto.T1", """
        package com.google.crypto.tink.proto;
        class T1 {
          enum HpkeKem { DHKEM_X25519_HKDF_SHA256, DHKEM_P256_HKDF_SHA256, X_WING, ML_KEM768 }
          enum JwtEcdsaAlgorithm { ES256 }
          enum JwtRsaSsaPkcs1Algorithm { RS256 }
          enum JwtRsaSsaPssAlgorithm { PS384 }
          enum OtherEnum { ES256 }
          void m() {
            Object a = HpkeKem.DHKEM_X25519_HKDF_SHA256; // kex
            Object b = HpkeKem.DHKEM_P256_HKDF_SHA256; // kex
            Object c = HpkeKem.X_WING;
            Object d = HpkeKem.ML_KEM768;
            Object e = JwtEcdsaAlgorithm.ES256; // sig
            Object f = JwtRsaSsaPkcs1Algorithm.RS256; // sig
            Object g = JwtRsaSsaPssAlgorithm.PS384; // sig
            Object h = OtherEnum.ES256;
          }
        }
        """);
  }

  @Test
  void reportsTheJwtParameterAlgorithms() {
    assertTagged("com.google.crypto.tink.jwt.T2", """
        package com.google.crypto.tink.jwt;
        class T2 {
          static final class JwtEcdsaParameters {
            static final class Algorithm { static final Algorithm ES512 = new Algorithm(); }
          }
          static final class JwtRsaSsaPssParameters {
            static final class Algorithm { static final Algorithm PS256 = new Algorithm(); }
          }
          void m() {
            Object a = JwtEcdsaParameters.Algorithm.ES512; // sig
            Object b = JwtRsaSsaPssParameters.Algorithm.PS256; // sig
          }
        }
        """);
  }

  /** The same names outside Tink are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideTink() {
    assertTagged("com.example.T3", """
        package com.example;
        class T3 {
          enum HpkeKem { DHKEM_X25519_HKDF_SHA256 }
          enum JwtEcdsaAlgorithm { ES256 }
          void m() {
            Object a = HpkeKem.DHKEM_X25519_HKDF_SHA256;
            Object b = JwtEcdsaAlgorithm.ES256;
          }
        }
        """);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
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
