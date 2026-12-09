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
 * Bouncy Castle OpenPGP 1.87 (bcpg-jdk18on) picks its algorithm by integer id from
 * PublicKeyAlgorithmTags, by PGPKeyPairGenerator method or by OpenPGPKeyGenerator method, never by a
 * JCA name (#150). Each site goes to the rule its use belongs to: key establishment, signature, or
 * key material for keys that do both. The stand-ins carry Bouncy Castle's package names, which the
 * matcher requires.
 */
class PqcOpenPgpTest {

  private static final String FIXTURE = """
      package org.bouncycastle.openpgp.operator;
      class T1 {
        interface PublicKeyAlgorithmTags {
          int RSA_GENERAL = 1; int RSA_ENCRYPT = 2; int RSA_SIGN = 3; int DSA = 17; int EC = 18;
          int ECDH = 18; int ECDSA = 19; int X25519 = 25; int Ed25519 = 27; int MLDSA65_Ed25519 = 30;
          int MLKEM768_X25519 = 35;
        }
        interface HashAlgorithmTags { int SHA256 = 8; }
        static class PGPPublicKey implements PublicKeyAlgorithmTags {
          int getAlgorithm() { return 1; }
        }
        static class JcaPGPContentSignerBuilder { JcaPGPContentSignerBuilder(int key, int hash) {} }
        static class BcPGPKeyPair {
          BcPGPKeyPair(int algorithm, Object pair, Object date) {}
          BcPGPKeyPair(int version, int algorithm, Object pair, Object date) {}
        }
        abstract static class PGPKeyPairGenerator {
          abstract Object generateEd25519KeyPair();
          abstract Object generateX25519KeyPair();
          abstract Object generateRsaKeyPair(int bits);
          abstract Object generateNistP256ECDHKeyPair();
          abstract Object generateMLKEM768X25519KeyPair();
          abstract Object generateMLDSA65Ed25519KeyPair();
          abstract Object generateECDHKeyPair(Object curve);
        }
        interface Callback { Object generateFrom(PGPKeyPairGenerator generator); }
        static class OpenPGPKeyGenerator {
          Object classicKey(String user) { return null; }
          Object signOnlyKey() { return null; }
          Object singletonRSAKey(int bits, String user) { return null; }
          Object compositeRSAKey(int bits, String user) { return null; }
          Object withPrimaryKey(Callback callback) { return null; }
          Object mlDsa65Ed25519MlKem768X25519Key(String user) { return null; }
        }
        void m(PGPKeyPairGenerator gen, OpenPGPKeyGenerator keys, PGPPublicKey key) {
          new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256); // sig
          new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.Ed25519, 8); // sig
          new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.MLDSA65_Ed25519, 8);
          new JcaPGPContentSignerBuilder(key.getAlgorithm(), 8);
          new BcPGPKeyPair(PublicKeyAlgorithmTags.ECDH, null, null); // kex
          new BcPGPKeyPair(4, PublicKeyAlgorithmTags.X25519, null, null); // kex
          new BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, null, null); // km
          new BcPGPKeyPair(PublicKeyAlgorithmTags.DSA, null, null); // sig
          new BcPGPKeyPair(PublicKeyAlgorithmTags.MLKEM768_X25519, null, null);
          gen.generateEd25519KeyPair(); // sig
          gen.generateX25519KeyPair(); // kex
          gen.generateNistP256ECDHKeyPair(); // kex
          gen.generateRsaKeyPair(3072); // km
          gen.generateMLKEM768X25519KeyPair();
          gen.generateMLDSA65Ed25519KeyPair();
          keys.classicKey("alice"); // kex
          keys.signOnlyKey(); // sig
          keys.singletonRSAKey(4096, "bob"); // kex
          keys.compositeRSAKey(4096, "dave"); // kex
          keys.withPrimaryKey(g -> g.generateRsaKeyPair(4096)); // km
          gen.generateECDHKeyPair(null); // kex
          new BcPGPKeyPair(PublicKeyAlgorithmTags.EC, null, null); // kex
          new BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_ENCRYPT, null, null); // kex
          new org.bouncycastle.openpgp.operator.T1.BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_SIGN, null, null); // sig
          new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.ECDH, 8);
          keys.mlDsa65Ed25519MlKem768X25519Key("carol");
          boolean rsa = key.getAlgorithm() == PublicKeyAlgorithmTags.RSA_GENERAL;
          switch (key.getAlgorithm()) {
            case PublicKeyAlgorithmTags.ECDSA -> { }
            default -> { }
          }
        }
      }
      """;

  @Test
  void routesEachOpenPgpSiteToTheRuleOfItsUse() {
    assertEquals(tagged("// kex"), lines(new PqcKeyExchangeRule()));
    assertEquals(tagged("// sig"), lines(new PqcSignatureRule()));
    assertEquals(tagged("// km"), lines(new PqcKeyMaterialRule()));
  }

  @Test
  void namesBouncyCastlesOwnPostQuantumOptions() {
    String kex = messages(new PqcKeyExchangeRule()).get(0);
    assertTrue(kex.startsWith("ECDH ") && kex.contains("MLKEM768_X25519")
        && kex.contains("mlDsa65Ed25519MlKem768X25519Key"), kex);
    String sig = messages(new PqcSignatureRule()).get(0);
    assertTrue(sig.startsWith("RSA_GENERAL ") && sig.contains("MLDSA65_Ed25519"), sig);
    String km = messages(new PqcKeyMaterialRule()).get(0);
    assertTrue(km.startsWith("RSA_GENERAL ") && km.contains("mlDsa65Ed25519MlKem768X25519Key"), km);
    assertTrue(kex.contains("version 6") && sig.contains("version 6"), kex);
  }

  /**
   * A JCA key pair generator already reports the key; wrapping that key for OpenPGP in the same
   * method is the same key, not a second finding. A statically imported id is followed (#150), and
   * an id from a class that is not Bouncy Castle's is no id.
   */
  @Test
  void reportsAWrappedJcaKeyOnceAndFollowsOnlyBouncyCastleIds() {
    String source = """
        package org.bouncycastle.openpgp.operator.jcajce;
        import static org.bouncycastle.openpgp.operator.jcajce.T2.PublicKeyAlgorithmTags.ECDH;
        import java.security.KeyPair;
        import java.security.KeyPairGenerator;
        class T2 {
          interface PublicKeyAlgorithmTags { int RSA_GENERAL = 1; int ECDH = 18; }
          static class JcaPGPKeyPair { JcaPGPKeyPair(int algorithm, KeyPair pair, Object date) {} }
          void wrapped() throws Exception {
            KeyPair pair = KeyPairGenerator.getInstance("RSA").generateKeyPair(); // km
            new JcaPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, pair, null);
          }
          void staticImport() throws Exception {
            new JcaPGPKeyPair(ECDH, null, null); // kx
          }
        }
        """;
    RuleTestHarness.assertFixture(new PqcKeyMaterialRule(), "org.bouncycastle.openpgp.operator.jcajce.T2",
        source.replace("// km", "// :: CK-PQC-KEY-MATERIAL").replace(" // kx", ""));
    RuleTestHarness.assertFixture(new PqcKeyExchangeRule(), "org.bouncycastle.openpgp.operator.jcajce.T2",
        source.replace(" // km", "").replace("// kx", "// :: CK-PQC-KEY-EXCHANGE"));
    // A name from an interface that is not PublicKeyAlgorithmTags is no algorithm id: its value is
    // what reaches Bouncy Castle (a constant 18 there would be ECDH), and 99 is none.
    RuleTestHarness.assertFixture(new PqcKeyExchangeRule(), "org.bouncycastle.openpgp.operator.jcajce.T3", """
        package org.bouncycastle.openpgp.operator.jcajce;
        class T3 {
          interface OtherTags { int ECDH = 99; }
          static class JcaPGPKeyPair { JcaPGPKeyPair(int algorithm, Object pair, Object date) {} }
          void m() {
            new JcaPGPKeyPair(OtherTags.ECDH, null, null);
          }
        }
        """);
  }

  /**
   * An algorithm id reached through a private field assigned only where it is declared, or through
   * a chain of effectively final locals (#150): the value is as fixed as the constant it was given.
   * A field assigned anywhere else, or one another class could assign, is not followed.
   */
  @Test
  void followsAnIdThroughAnUnchangedPrivateFieldOrSeveralLocals() {
    RuleTestHarness.assertFixture(new PqcKeyExchangeRule(), "org.bouncycastle.openpgp.operator.T4", """
        package org.bouncycastle.openpgp.operator;
        class T4 {
          interface PublicKeyAlgorithmTags { int ECDH = 18; int X25519 = 25; int MLKEM768_X25519 = 35; }
          static class BcPGPKeyPair { BcPGPKeyPair(int algorithm, Object pair, Object date) {} }
          private int algorithm = PublicKeyAlgorithmTags.ECDH;
          private int reassigned = PublicKeyAlgorithmTags.X25519;
          private int viaThis = PublicKeyAlgorithmTags.X25519;
          int visible = PublicKeyAlgorithmTags.ECDH;
          private int postQuantum = PublicKeyAlgorithmTags.MLKEM768_X25519;
          void fromField() {
            new BcPGPKeyPair(algorithm, null, null); // :: CK-PQC-KEY-EXCHANGE
          }
          void fromThisField() {
            new BcPGPKeyPair(this.algorithm, null, null); // :: CK-PQC-KEY-EXCHANGE
          }
          void twoLocals() {
            int first = PublicKeyAlgorithmTags.X25519;
            int second = first;
            new BcPGPKeyPair(second, null, null); // :: CK-PQC-KEY-EXCHANGE
          }
          void reassignedField() {
            new BcPGPKeyPair(reassigned, null, null);
            new BcPGPKeyPair(viaThis, null, null);
          }
          void change(int value) {
            reassigned = value;
            this.viaThis = value;
          }
          void visibleField() {
            new BcPGPKeyPair(visible, null, null);
          }
          void postQuantumField() {
            new BcPGPKeyPair(postQuantum, null, null);
          }
          private int literal = 18;
          void literalField() {
            new BcPGPKeyPair(literal, null, null); // :: CK-PQC-KEY-EXCHANGE
          }
          void literalTwoLocals() {
            int first = 25;
            int second = first;
            new BcPGPKeyPair(second, null, null); // :: CK-PQC-KEY-EXCHANGE
          }
          int visibleLiteral = 18;
          void visibleLiteralField() {
            new BcPGPKeyPair(visibleLiteral, null, null);
          }
        }
        """);
  }

  /** The same names outside Bouncy Castle's packages are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideBouncyCastle() {
    String source = FIXTURE.replace("package org.bouncycastle.openpgp.operator;", "package com.example.pgp;")
        .replace("org.bouncycastle.openpgp.operator.T1.", "com.example.pgp.T1.")
        .replaceAll(" // (kex|sig|km)", "");
    for (Rule rule : List.of(new PqcKeyExchangeRule(), new PqcSignatureRule(), new PqcKeyMaterialRule())) {
      RuleTestHarness.assertFixture(rule, "com.example.pgp.T1", source);
    }
  }

  private static Set<Long> lines(Rule rule) {
    return RuleTestHarness.run(rule, "org.bouncycastle.openpgp.operator.T1", FIXTURE).findings().stream()
        .map(Finding::line)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static List<String> messages(Rule rule) {
    return RuleTestHarness.run(rule, "org.bouncycastle.openpgp.operator.T1", FIXTURE).findings().stream()
        .map(Finding::message)
        .toList();
  }

  private static Set<Long> tagged(String tag) {
    Set<Long> lines = new TreeSet<>();
    String[] source = FIXTURE.split("\n", -1);
    for (int i = 0; i < source.length; i++) {
      if (source[i].endsWith(tag)) {
        lines.add(i + 1L);
      }
    }
    return lines;
  }
}
