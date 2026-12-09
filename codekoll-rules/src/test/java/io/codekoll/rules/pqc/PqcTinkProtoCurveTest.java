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
 * Tink's proto {@code EllipticCurveType} (#150). In Tink 1.24.0 (javap over every proto builder)
 * exactly two setters take it: {@code EcdsaParams.Builder.setCurve}, an ECDSA signature key, and
 * {@code EciesHkdfKemParams.Builder.setCurveType}, the KEM of ECIES hybrid encryption. The setter
 * gives the role. CURVE25519 is not an ECDSA curve (Tink rejects the key), so only the NIST curves
 * count there; UNKNOWN_CURVE and UNRECOGNIZED choose nothing. The stand-ins carry Tink's proto
 * package, which the matcher requires.
 */
class PqcTinkProtoCurveTest {

  private static final String SOURCE = """
      package com.google.crypto.tink.proto;
      import static com.google.crypto.tink.proto.T1.EllipticCurveType.NIST_P384;
      class T1 {
        enum EllipticCurveType { UNKNOWN_CURVE, NIST_P256, NIST_P384, NIST_P521, CURVE25519, UNRECOGNIZED }
        static final class EcdsaParams {
          static Builder newBuilder() { return null; }
          static final class Builder {
            Builder setCurve(EllipticCurveType curve) { return this; }
            Builder setCurveValue(int value) { return this; }
          }
        }
        static final class EciesHkdfKemParams {
          static Builder newBuilder() { return null; }
          static final class Builder {
            Builder setCurveType(EllipticCurveType curve) { return this; }
          }
        }
        static final class Other {
          Other setCurve(EllipticCurveType curve) { return this; }
        }
        void ecdsa() {
          EcdsaParams.newBuilder().setCurve(EllipticCurveType.NIST_P256); // sig
          EcdsaParams.newBuilder().setCurve(NIST_P384); // sig
          EcdsaParams.newBuilder().setCurve(EllipticCurveType.CURVE25519);
          EcdsaParams.newBuilder().setCurve(EllipticCurveType.UNKNOWN_CURVE);
          EcdsaParams.newBuilder().setCurveValue(2);
        }
        void ecies() {
          EciesHkdfKemParams.newBuilder().setCurveType(EllipticCurveType.NIST_P521); // kex
          EciesHkdfKemParams.newBuilder().setCurveType(EllipticCurveType.CURVE25519); // kex
          EciesHkdfKemParams.newBuilder().setCurveType(EllipticCurveType.UNRECOGNIZED);
        }
        void elsewhere(EllipticCurveType curve) {
          boolean p256 = curve == EllipticCurveType.NIST_P256;
          new Other().setCurve(EllipticCurveType.NIST_P256);
          EcdsaParams.newBuilder().setCurve(curve);
        }
      }
      """;

  @Test
  void reportsTheCurveByTheSetterThatTakesIt() {
    assertTagged("com.google.crypto.tink.proto.T1", SOURCE);
  }

  @Test
  void namesTheCurveAsWritten() {
    String message = RuleTestHarness.run(new PqcSignatureRule(), "com.google.crypto.tink.proto.T1", SOURCE)
        .findings().get(0).message();
    assertTrue(message.startsWith("EllipticCurveType.NIST_P256"), message);
  }

  @Test
  void ignoresTheSameNamesOutsideTink() {
    String source = SOURCE.replace("package com.google.crypto.tink.proto;", "package com.example.proto;")
        .replace("import static com.google.crypto.tink.proto.", "import static com.example.proto.")
        .replaceAll(" // (kex|sig)", "");
    assertTagged("com.example.proto.T1", source);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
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
