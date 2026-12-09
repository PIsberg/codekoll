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
 * PGPainless (#150): every key it can generate is classical. Read with javap from
 * pgpainless-core 2.0.5 and 1.7.8: {@code KeyType}'s factories RSA, ECDH, ECDSA, EDDSA_LEGACY and
 * XDH_LEGACY (both versions), X25519, X448, Ed25519 and Ed448 (2.0.5), and
 * {@code KeyRingTemplates}' rsaKeyRing and simpleRsaKeyRing (RSA keys) and simpleEcKeyRing and
 * modernKeyRing (an Ed25519 primary key with an X25519 encryption subkey). Neither version has a
 * post-quantum key type. The stand-ins carry PGPainless's package, which the matcher requires;
 * Kotlin compiles KeyType's factories to static interface methods plus a Companion.
 */
class PqcPgpainlessTest {

  private static final String SOURCE = """
      package org.pgpainless.key.generation;
      class T1 {
        interface RsaLength {}
        interface EllipticCurve {}
        interface KeyType {
          static KeyType RSA(RsaLength length) { return null; }
          static KeyType ECDH(EllipticCurve curve) { return null; }
          static KeyType ECDSA(EllipticCurve curve) { return null; }
          static KeyType EDDSA_LEGACY(Object curve) { return null; }
          static KeyType XDH_LEGACY(Object spec) { return null; }
          static KeyType X25519() { return null; }
          static KeyType X448() { return null; }
          static KeyType Ed25519() { return null; }
          static KeyType Ed448() { return null; }
          final class Companion {
            KeyType ECDSA(EllipticCurve curve) { return null; }
          }
        }
        static final class KeyRingTemplates {
          Object rsaKeyRing(CharSequence user, RsaLength length) { return null; }
          Object simpleRsaKeyRing(CharSequence user, RsaLength length) { return null; }
          Object simpleEcKeyRing(CharSequence user) { return null; }
          Object modernKeyRing(CharSequence user) { return null; }
          Object toString(CharSequence user) { return null; }
        }
        void keyTypes(RsaLength length, EllipticCurve curve, KeyType.Companion companion) {
          KeyType.RSA(length); // km
          KeyType.ECDH(curve); // kex
          KeyType.ECDSA(curve); // sig
          KeyType.EDDSA_LEGACY(null); // sig
          KeyType.XDH_LEGACY(null); // kex
          KeyType.X25519(); // kex
          KeyType.X448(); // kex
          KeyType.Ed25519(); // sig
          KeyType.Ed448(); // sig
          companion.ECDSA(curve); // sig
        }
        void templates(KeyRingTemplates templates, RsaLength length) {
          templates.rsaKeyRing("alice", length); // kex
          templates.simpleRsaKeyRing("alice", length); // kex
          templates.simpleEcKeyRing("alice"); // kex
          templates.modernKeyRing("alice"); // kex
          templates.toString("alice");
        }
      }
      """;

  @Test
  void reportsEveryKeyPgpainlessGenerates() {
    assertTagged("org.pgpainless.key.generation.T1", SOURCE);
  }

  @Test
  void theAdviceSaysPgpainlessHasNoPostQuantumKeyType() {
    var result = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.pgpainless.key.generation.T1",
        SOURCE);
    String message = result.findings().get(0).message();
    assertTrue(message.contains("PGPainless"), message);
    assertTrue(message.contains("_buildKey"), message);
  }

  /** The same names outside PGPainless are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsidePgpainless() {
    String source = SOURCE.replace("package org.pgpainless.key.generation;", "package com.example.pgp;")
        .replaceAll(" // (kex|sig|km)", "");
    assertTagged("com.example.pgp.T1", source);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(tagged(source, "// km"), lines(new PqcKeyMaterialRule(), className, source), "key material");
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
