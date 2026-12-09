package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.codekoll.api.Finding;
import io.codekoll.engine.testing.RuleTestHarness;
import java.util.List;
import org.junit.jupiter.api.Test;

class PqcKeyMaterialRuleTest {

  private final PqcKeyMaterialRule rule = new PqcKeyMaterialRule();

  @Test
  void flagsKeyGeneratorsFactoriesAndParameters() {
    RuleTestHarness.assertFixture(rule, "P1", """
        import java.security.*;
        class P1 {
          void m() throws Exception {
            KeyPairGenerator.getInstance("RSA"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("EC"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("EllipticCurve"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("DSA"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("DiffieHellman"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("X25519"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("Ed448"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("RSASSA-PSS"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("1.2.840.10045.2.1"); // :: CK-PQC-KEY-MATERIAL
            KeyFactory.getInstance("RSA"); // :: CK-PQC-KEY-MATERIAL
            AlgorithmParameters.getInstance("EC"); // :: CK-PQC-KEY-MATERIAL
            AlgorithmParameterGenerator.getInstance("DH"); // :: CK-PQC-KEY-MATERIAL
          }
        }
        """);
  }

  @Test
  void flagsParameterSpecificationsInMethodsWithoutAFactoryCall() {
    RuleTestHarness.assertFixture(rule, "P2", """
        import java.math.BigInteger;
        import java.security.spec.*;
        import javax.crypto.spec.DHParameterSpec;
        class P2 {
          Object curve() {
            return new ECGenParameterSpec("secp256r1"); // :: CK-PQC-KEY-MATERIAL
          }
          Object rsa() {
            return new RSAKeyGenParameterSpec(3072, RSAKeyGenParameterSpec.F4); // :: CK-PQC-KEY-MATERIAL
          }
          Object dh(BigInteger p, BigInteger g) {
            return new DHParameterSpec(p, g); // :: CK-PQC-KEY-MATERIAL
          }
          Object named() {
            return new NamedParameterSpec("X25519"); // :: CK-PQC-KEY-MATERIAL
          }
          Object constant() {
            return NamedParameterSpec.ED25519; // :: CK-PQC-KEY-MATERIAL
          }
        }
        """);
  }

  @Test
  void ignoresPostQuantumAndNonAsymmetricNames() {
    RuleTestHarness.assertFixture(rule, "N1", """
        import java.security.*;
        import java.security.spec.NamedParameterSpec;
        class N1 {
          void m() throws Exception {
            KeyPairGenerator.getInstance("ML-KEM");
            KeyPairGenerator.getInstance("ML-DSA-87");
            KeyFactory.getInstance("HSS/LMS");
            AlgorithmParameters.getInstance("OAEP");
            AlgorithmParameters.getInstance("GCM");
            Object spec = NamedParameterSpec.ML_KEM_768;
          }
        }
        """);
  }

  @Test
  void doesNotReportTheParameterSpecOfAKeyAlreadyReported() {
    RuleTestHarness.assertFixture(rule, "N2", """
        import java.security.KeyPairGenerator;
        import java.security.spec.ECGenParameterSpec;
        class N2 {
          void m() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC"); // :: CK-PQC-KEY-MATERIAL
            generator.initialize(new ECGenParameterSpec("secp256r1"));
          }
        }
        """);
  }

  @Test
  void exemptsTestSources() {
    RuleTestHarness.assertFixture(rule, "src.test.java.N3", """
        import java.security.KeyPairGenerator;
        class N3 {
          void m() throws Exception {
            KeyPairGenerator.getInstance("RSA");
          }
        }
        """);
  }

  @Test
  void messageNamesTheRoleTheFamilyImplies() {
    List<String> messages = RuleTestHarness.run(rule, "M1", """
        import java.security.KeyPairGenerator;
        class M1 {
          void m() throws Exception {
            KeyPairGenerator.getInstance("X25519");
            KeyPairGenerator.getInstance("EC");
          }
        }
        """).findings().stream().map(Finding::message).toList();
    assertEquals(List.of(
        PqcGuidance.keyMaterial(List.of("X25519"), Role.KEY_ESTABLISHMENT, true),
        PqcGuidance.keyMaterial(List.of("EC"), Role.KEY_MATERIAL, true)), messages);
  }

  /** A key specification can only hold a key of its own family. */
  @Test
  void flagsAlgorithmSpecificKeySpecifications() {
    RuleTestHarness.assertFixture(rule, "P3", """
        import java.math.BigInteger;
        import java.security.spec.*;
        import javax.crypto.spec.DHPublicKeySpec;
        class P3 {
          Object[] m(BigInteger a, BigInteger b, BigInteger c, BigInteger d, ECParameterSpec curve,
              NamedParameterSpec named, EdECPoint point) {
            return new Object[] {
              new RSAPublicKeySpec(a, b), // :: CK-PQC-KEY-MATERIAL
              new RSAPrivateCrtKeySpec(a, b, c, d, a, b, c, d), // :: CK-PQC-KEY-MATERIAL
              new ECPrivateKeySpec(a, curve), // :: CK-PQC-KEY-MATERIAL
              new XECPublicKeySpec(named, a), // :: CK-PQC-KEY-MATERIAL
              new EdECPublicKeySpec(named, point), // :: CK-PQC-KEY-MATERIAL
              new DSAPublicKeySpec(a, b, c, d), // :: CK-PQC-KEY-MATERIAL
              new DHPublicKeySpec(a, b, c), // :: CK-PQC-KEY-MATERIAL
              new X509EncodedKeySpec(new byte[0]),
            };
          }
        }
        """);
  }

  /** A cast or type test to an algorithm-specific key interface ties the code to that family. */
  @Test
  void flagsCastsAndTypeTestsToAlgorithmSpecificKeys() {
    RuleTestHarness.assertFixture(rule, "P4", """
        import java.security.Key;
        import java.security.PublicKey;
        import java.security.interfaces.ECPublicKey;
        import java.security.interfaces.RSAPublicKey;
        import javax.crypto.interfaces.DHPublicKey;
        class P4 {
          Object m(PublicKey key, Key other) {
            if (other instanceof ECPublicKey ec) { // :: CK-PQC-KEY-MATERIAL
              return ec;
            }
            boolean dh = other instanceof DHPublicKey; // :: CK-PQC-KEY-MATERIAL
            return ((RSAPublicKey) key).getModulus(); // :: CK-PQC-KEY-MATERIAL
          }
          Object generic(Key key) {
            return (PublicKey) key;
          }
        }
        """);
  }

  /**
   * A cast through a type annotation or to an intersection type still names the key type (#151); a
   * generic key type spelled the same ways is not reported.
   */
  @Test
  void flagsAnnotatedAndIntersectionCasts() {
    RuleTestHarness.assertFixture(rule, "P4C", """
        import java.io.Serializable;
        import java.lang.annotation.ElementType;
        import java.lang.annotation.Target;
        import java.security.Key;
        import java.security.PublicKey;
        import java.security.interfaces.ECPublicKey;
        import java.security.interfaces.RSAPublicKey;
        class P4C {
          @Target(ElementType.TYPE_USE) @interface NonNull {}
          Object annotated(Key key) {
            return (@NonNull RSAPublicKey) key; // :: CK-PQC-KEY-MATERIAL
          }
          Object intersection(Key key) {
            return (Serializable & ECPublicKey) key; // :: CK-PQC-KEY-MATERIAL
          }
          Object generic(Key key) {
            Object a = (@NonNull PublicKey) key;
            return (PublicKey & Serializable) key;
          }
        }
        """);
  }

  /**
   * The Java 21 spelling of the instanceof chain: a type pattern in a switch, and a pattern nested in
   * a record pattern. The pattern of an instanceof is reported once, not once as the test and once as
   * the binding (#151).
   */
  @Test
  void flagsKeyTypePatternsInSwitchesAndRecordPatterns() {
    RuleTestHarness.assertFixture(rule, "P4B", """
        import java.security.Key;
        import java.security.PublicKey;
        import java.security.interfaces.ECPublicKey;
        import java.security.interfaces.RSAPublicKey;
        class P4B {
          record Holder(PublicKey key) {}
          String m(Object key) {
            return switch (key) {
              case RSAPublicKey rsa -> "rsa"; // :: CK-PQC-KEY-MATERIAL
              case ECPublicKey ec when ec.getParams() != null -> "ec"; // :: CK-PQC-KEY-MATERIAL
              case PublicKey other -> "other";
              default -> "none";
            };
          }
          boolean nested(Object o) {
            return o instanceof Holder(RSAPublicKey rsa); // :: CK-PQC-KEY-MATERIAL
          }
          boolean once(Key key) {
            return key instanceof ECPublicKey ec; // :: CK-PQC-KEY-MATERIAL
          }
        }
        """);
    // assertFixture compares sets of lines, so two findings on one line would pass: count them.
    var findings = RuleTestHarness.run(rule, "P4C", """
        import java.security.Key;
        import java.security.interfaces.ECPublicKey;
        class P4C {
          boolean once(Key key) {
            return key instanceof ECPublicKey ec;
          }
        }
        """).findings();
    assertEquals(1, findings.size(), findings::toString);
  }

  /**
   * A key type written only in declarations (#151): reported once per family per top-level class,
   * at the first such declaration, so a class whose only RSA dependence is a field or a signature
   * is inventoried without one finding per parameter. Measured on the #73 corpora: every
   * declaration would add 145 findings to jjwt's 36; this adds about 20.
   */
  @Test
  void flagsTheFirstKeyTypeDeclarationOfEachFamilyInAClass() {
    RuleTestHarness.assertFixture(rule, "P4E", """
        import java.security.interfaces.ECPrivateKey;
        import java.security.interfaces.RSAPublicKey;
        import java.util.Map;
        class P4E {
          private RSAPublicKey key; // :: CK-PQC-KEY-MATERIAL
          RSAPublicKey get() {
            return key;
          }
          void set(RSAPublicKey replacement) {
            key = replacement;
          }
          Map<String, ECPrivateKey> byId; // :: CK-PQC-KEY-MATERIAL
          record Holder(RSAPublicKey inner, ECPrivateKey other) {}
        }
        """);
    RuleTestHarness.assertFixture(rule, "P4F", """
        import java.security.interfaces.DSAKey;
        import java.security.interfaces.RSAKey;
        interface P4F<K extends RSAKey> { // :: CK-PQC-KEY-MATERIAL
          K key();
          java.security.interfaces.ECPublicKey ec(); // :: CK-PQC-KEY-MATERIAL
          abstract class Impl implements DSAKey {} // :: CK-PQC-KEY-MATERIAL
        }
        """);
  }

  /**
   * Silent when the class already reports the family another way (a factory, a cast, a signature),
   * and for what is not a declaration of a key: an import, a class literal, a generic key type.
   */
  @Test
  void keyTypeDeclarationsAreSilentWhenTheClassAlreadyReportsTheFamily() {
    RuleTestHarness.assertFixture(rule, "N4E", """
        import java.security.Key;
        import java.security.KeyFactory;
        import java.security.PublicKey;
        import java.security.Signature;
        import java.security.interfaces.DSAPublicKey;
        import java.security.interfaces.ECPublicKey;
        import java.security.interfaces.RSAPublicKey;
        class N4E {
          private RSAPublicKey rsa;
          private ECPublicKey ec;
          private DSAPublicKey dsa;
          private PublicKey generic;
          Class<?> literal = java.security.interfaces.XECPublicKey.class;
          KeyFactory rsaFactory() throws Exception {
            return KeyFactory.getInstance("RSA"); // :: CK-PQC-KEY-MATERIAL
          }
          Object cast(Key key) {
            return (ECPublicKey) key; // :: CK-PQC-KEY-MATERIAL
          }
          Signature dsaSignature() throws Exception {
            return Signature.getInstance("SHA256withDSA");
          }
        }
        """);
  }

  /** Deeper patterns, guards, the dedupe against a factory of the same family, and look-alikes. */
  @Test
  void keyTypePatternsFollowTheSameRulesAsCasts() {
    RuleTestHarness.assertFixture(rule, "P4D", """
        import java.security.KeyFactory;
        import java.security.PublicKey;
        import java.security.interfaces.ECPublicKey;
        import java.security.interfaces.EdECPublicKey;
        import java.security.interfaces.RSAPublicKey;
        class P4D {
          record Holder(RSAPublicKey key) {}
          record Pair(Holder first, Object second) {}
          String switched(Object o) {
            return switch (o) {
              case Holder(RSAPublicKey rsa) -> "holder"; // :: CK-PQC-KEY-MATERIAL
              case Pair(Holder(var k), Object x) -> "pair";
              case PublicKey k when k instanceof EdECPublicKey ed -> "ed"; // :: CK-PQC-KEY-MATERIAL
              default -> "none";
            };
          }
          boolean inferred(Object o) {
            return o instanceof Holder(var k);
          }
          // An RSA factory in the method already reports the family: the pattern adds nothing.
          Object sameFamily(Object o) throws Exception {
            KeyFactory.getInstance("RSA"); // :: CK-PQC-KEY-MATERIAL
            return switch (o) {
              case RSAPublicKey rsa -> rsa;
              case ECPublicKey ec -> ec; // :: CK-PQC-KEY-MATERIAL
              default -> o;
            };
          }
        }
        """);
  }

  @Test
  void aProjectKeyInterfaceInAPatternIsNotReported() {
    RuleTestHarness.assertFixture(rule, "com.acme.P4E", """
        package com.acme;
        class P4E {
          interface RSAPublicKey {}
          String m(Object o) {
            return switch (o) {
              case RSAPublicKey rsa -> "mine";
              default -> "none";
            };
          }
        }
        """);
  }

  @Test
  void flagsLibraryKeyPairGenerators() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.P5", """
        package org.bouncycastle.crypto;
        class P5 {
          static class RSAKeyPairGenerator {}
          static class ECKeyPairGenerator {}
          static class Ed25519KeyPairGenerator {}
          static class RSAKeyGenerator {}
          static class OctetKeyPairGenerator {}
          static class MLKEMKeyPairGenerator {}
          void m() {
            new RSAKeyPairGenerator(); // :: CK-PQC-KEY-MATERIAL
            new ECKeyPairGenerator(); // :: CK-PQC-KEY-MATERIAL
            new Ed25519KeyPairGenerator(); // :: CK-PQC-KEY-MATERIAL
            new RSAKeyGenerator(); // :: CK-PQC-KEY-MATERIAL
            new OctetKeyPairGenerator(); // :: CK-PQC-KEY-MATERIAL
            new MLKEMKeyPairGenerator();
          }
        }
        """);
  }

  /**
   * #199: a type test and the cast it guards are one use of a family. Only the first key type
   * site of a family in a method reports; another family in the same method still does.
   */
  @Test
  void reportsOnlyTheFirstKeyTypeSiteOfAFamilyInAMethod() {
    RuleTestHarness.assertFixture(rule, "N199", """
        import java.security.Key;
        import java.security.interfaces.ECKey;
        import java.security.interfaces.RSAKey;
        import java.security.interfaces.RSAPrivateCrtKey;
        class N199 {
          int size(Key key) {
            if (key instanceof RSAKey) { // :: CK-PQC-KEY-MATERIAL
              RSAKey rsa = (RSAKey) key;
              return rsa.getModulus().bitLength() + ((RSAPrivateCrtKey) key).hashCode();
            } else if (key instanceof ECKey) { // :: CK-PQC-KEY-MATERIAL
              return ((ECKey) key).getParams().getOrder().bitLength();
            }
            return 0;
          }
          int other(Key key) {
            return ((RSAKey) key).getModulus().bitLength(); // :: CK-PQC-KEY-MATERIAL
          }
        }
        """);
  }

  @Test
  void doesNotReportKeySpecsOrCastsOfAKeyAlreadyReported() {
    RuleTestHarness.assertFixture(rule, "N4", """
        import java.math.BigInteger;
        import java.security.KeyFactory;
        import java.security.interfaces.RSAPublicKey;
        import java.security.spec.RSAPublicKeySpec;
        class N4 {
          Object m(BigInteger n, BigInteger e) throws Exception {
            KeyFactory factory = KeyFactory.getInstance("RSA"); // :: CK-PQC-KEY-MATERIAL
            return (RSAPublicKey) factory.generatePublic(new RSAPublicKeySpec(n, e));
          }
        }
        """);
  }

  /**
   * The deduplication is per family: an RSA key factory explains an RSA cast, not an EC one. A
   * RSASSA-PSS key is an RSA key.
   */
  @Test
  void reportsKeyTypesAndSpecsOfAnotherFamilyThanTheFactoryInTheirMethod() {
    RuleTestHarness.assertFixture(rule, "P6", """
        import java.security.Key;
        import java.security.KeyFactory;
        import java.security.KeyPairGenerator;
        import java.security.interfaces.ECPublicKey;
        import java.security.interfaces.RSAPublicKey;
        import java.security.spec.ECGenParameterSpec;
        import java.security.spec.RSAKeyGenParameterSpec;
        class P6 {
          Object mixed(Key key) throws Exception {
            KeyFactory factory = KeyFactory.getInstance("RSA"); // :: CK-PQC-KEY-MATERIAL
            if (key instanceof RSAPublicKey rsa) {
              return rsa;
            }
            return (ECPublicKey) key; // :: CK-PQC-KEY-MATERIAL
          }
          Object pss() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSASSA-PSS"); // :: CK-PQC-KEY-MATERIAL
            generator.initialize(new RSAKeyGenParameterSpec(3072, RSAKeyGenParameterSpec.F4));
            return new ECGenParameterSpec("secp256r1"); // :: CK-PQC-KEY-MATERIAL
          }
        }
        """);
  }

  /** Bouncy Castle 1.87's PSS parameters, spelled like PSS signatures (#150). */
  @Test
  void reportsBouncyCastlePssParameterNames() {
    RuleTestHarness.assertFixture(rule, "BCAP1", """
        import java.security.AlgorithmParameters;
        class BCAP1 {
          void m() throws Exception {
            AlgorithmParameters.getInstance("SHA256WITHRSAANDMGF1", "BC"); // :: CK-PQC-KEY-MATERIAL
            AlgorithmParameters.getInstance("RSAPSS", "BC"); // :: CK-PQC-KEY-MATERIAL
            AlgorithmParameters.getInstance("IES", "BC");
          }
        }
        """);
  }


  /** Bouncy Castle 1.87's EdDSA parameters and its ECDHWITHSHA1KDF generator name (#150). */
  @Test
  void reportsBouncyCastleEdDsaParametersAndKdfGenerator() {
    RuleTestHarness.assertFixture(rule, "BCAP2", """
        import java.security.AlgorithmParameters;
        import java.security.KeyPairGenerator;
        class BCAP2 {
          void m() throws Exception {
            AlgorithmParameters.getInstance("ED25519", "BC"); // :: CK-PQC-KEY-MATERIAL
            AlgorithmParameters.getInstance("1.3.101.113", "BC"); // :: CK-PQC-KEY-MATERIAL
            KeyPairGenerator.getInstance("ECDHWITHSHA1KDF", "BC"); // :: CK-PQC-KEY-MATERIAL
            AlgorithmParameters.getInstance("CONTEXT", "BC");
            KeyPairGenerator.getInstance("1.3.133.16.840.63.0.2", "BC"); // :: CK-PQC-KEY-MATERIAL
          }
        }
        """);
  }

}
