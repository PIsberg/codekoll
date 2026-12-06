package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.engine.testing.RuleTestHarness;
import org.junit.jupiter.api.Test;

class PqcSignatureRuleTest {

  private final PqcSignatureRule rule = new PqcSignatureRule();

  @Test
  void flagsSignatureNamesAliasesAndOids() {
    RuleTestHarness.assertFixture(rule, "P1", """
        import java.security.Signature;
        class P1 {
          private static final String ALG = "SHA256withRSA";
          void m() throws Exception {
            Signature.getInstance(ALG); // :: CK-PQC-SIGNATURE
            Signature.getInstance("SHA256withECDSA"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("SHA3-512withECDSAinP1363Format"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("NONEwithDSA"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("DSS"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("RawDSA"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("RSASSA-PSS"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("PSS"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("Ed25519"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("EdDSA"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("MD5andSHA1withRSA"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("1.2.840.113549.1.1.11"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("OID.1.2.840.10045.4.3.2"); // :: CK-PQC-SIGNATURE
          }
        }
        """);
  }

  @Test
  void flagsXmlSignatureMethodsAndTlsSignatureSchemes() {
    RuleTestHarness.assertFixture(rule, "P2", """
        import javax.net.ssl.SSLParameters;
        import javax.xml.crypto.dsig.SignatureMethod;
        import javax.xml.crypto.dsig.XMLSignatureFactory;
        class P2 {
          void m(XMLSignatureFactory xml, SSLParameters params) throws Exception {
            xml.newSignatureMethod(SignatureMethod.RSA_SHA256, null); // :: CK-PQC-SIGNATURE
            xml.newSignatureMethod("http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha256", null); // :: CK-PQC-SIGNATURE
            params.setSignatureSchemes(new String[] {"ecdsa_secp256r1_sha256", "ed25519"}); // :: CK-PQC-SIGNATURE
            System.setProperty("jdk.tls.client.SignatureSchemes", "rsa_pss_rsae_sha256"); // :: CK-PQC-SIGNATURE
          }
        }
        """);
  }

  /**
   * JOSE libraries name the algorithm with a constant, not a JCA string. The fixture declares its
   * own stand-ins because codekoll does not depend on JJWT or Nimbus: matching is by simple name,
   * as the frameworks pack matches annotations.
   */
  @Test
  void flagsJoseSignatureConstants() {
    RuleTestHarness.assertFixture(rule, "P3", """
        class P3 {
          static final class SignatureAlgorithm {
            static final String RS256 = "RS256";
            static final String HS256 = "HS256";
          }
          static final class JWSAlgorithm {
            static final String ES256 = "ES256";
            static final String EdDSA = "EdDSA";
          }
          Object[] m() {
            return new Object[] {
              SignatureAlgorithm.RS256, // :: CK-PQC-SIGNATURE
              JWSAlgorithm.ES256, // :: CK-PQC-SIGNATURE
              JWSAlgorithm.EdDSA, // :: CK-PQC-SIGNATURE
              SignatureAlgorithm.HS256,
            };
          }
        }
        """);
  }

  @Test
  void ignoresPostQuantumAndMacNames() {
    RuleTestHarness.assertFixture(rule, "N1", """
        import java.security.Signature;
        import javax.xml.crypto.dsig.SignatureMethod;
        import javax.xml.crypto.dsig.XMLSignatureFactory;
        class N1 {
          void m(XMLSignatureFactory xml, String dynamic) throws Exception {
            Signature.getInstance("ML-DSA");
            Signature.getInstance("ML-DSA-65");
            Signature.getInstance("HSS/LMS");
            Signature.getInstance("SLH-DSA-SHA2-128s");
            Signature.getInstance(dynamic);
            xml.newSignatureMethod(SignatureMethod.HMAC_SHA256, null);
          }
        }
        """);
  }

  @Test
  void guidanceFollowsTheTargetRelease() {
    String source = """
        import java.security.Signature;
        class R1 {
          void m() throws Exception {
            Signature.getInstance("Ed25519");
          }
        }
        """;
    String release21 = RuleTestHarness.run(rule, "R1", source, 21).findings().get(0).message();
    String release25 = RuleTestHarness.run(rule, "R1", source, 25).findings().get(0).message();
    assertTrue(release21.contains("ML-DSA is not in the Java API this project targets (Java 24 added "
        + "it), but JDK 17.0.21.1 and 21.0.13.1 provide it by name (Signature.getInstance(\"ML-DSA-65\"))"),
        release21);
    assertTrue(release25.contains("built into this project's Java platform"), release25);
  }

  @Test
  void exemptsTestSources() {
    RuleTestHarness.assertFixture(rule, "src.test.java.N2", """
        import java.security.Signature;
        class N2 {
          void m() throws Exception {
            Signature.getInstance("SHA256withRSA");
          }
        }
        """);
  }

  /** Bouncy Castle and Nimbus signers name the algorithm in the class (bcprov 1.87, Nimbus 10.11). */
  @Test
  void flagsLibrarySignerClassesAndBuilderNames() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.P5", """
        package org.bouncycastle.crypto;
        class P5 {
          static class RSADigestSigner {}
          static class PSSSigner {}
          static class ECDSASigner {}
          static class Ed25519Signer {}
          static class SM2Signer {}
          static class RSASSAVerifier {}
          static class BcRSAContentSignerBuilder {}
          static class MLDSASigner {}
          static class MACSigner {}
          static class JcaContentSignerBuilder {
            JcaContentSignerBuilder(String algorithm) {}
          }
          void m() {
            new RSADigestSigner(); // :: CK-PQC-SIGNATURE
            new PSSSigner(); // :: CK-PQC-SIGNATURE
            new ECDSASigner(); // :: CK-PQC-SIGNATURE
            new Ed25519Signer(); // :: CK-PQC-SIGNATURE
            new SM2Signer(); // :: CK-PQC-SIGNATURE
            new RSASSAVerifier(); // :: CK-PQC-SIGNATURE
            new BcRSAContentSignerBuilder(); // :: CK-PQC-SIGNATURE
            new JcaContentSignerBuilder("SHA256withRSA"); // :: CK-PQC-SIGNATURE
            new JcaContentSignerBuilder("ML-DSA-65");
            new MLDSASigner();
            new MACSigner();
          }
        }
        """);
  }

  /** Provider spellings the JDK does not define, as Conscrypt 2.5.2 and Bouncy Castle 1.87 register them (#150). */
  @Test
  void reportsProviderSignatureSpellings() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.operator.jcajce.PS1", """
        package org.bouncycastle.operator.jcajce;
        import java.security.Signature;
        class PS1 {
          static class JcaContentSignerBuilder {
            JcaContentSignerBuilder(String algorithm) {}
          }
          void m() throws Exception {
            Signature.getInstance("SHA256withRSA/PSS", "Conscrypt"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("SHA256WITHDETECDSA", "BC"); // :: CK-PQC-SIGNATURE
            new JcaContentSignerBuilder("SHA256WITHRSAANDMGF1"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("SHA512WITHMLDSA65", "BC");
            Signature.getInstance("SHA256WITHRSAANDMLDSA", "BC");
            Signature.getInstance("SHA256WITHFOO", "BC");
            Signature.getInstance("ECDSA", "BC"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("DSTU4145", "BC"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("GOST-3410-2012-256", "BC"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("AIMer-128f", "BC");
            Signature.getInstance("1.2.156.10197.1.501", "BC"); // :: CK-PQC-SIGNATURE
            Signature.getInstance("1.3.6.1.5.5.7.6.37", "BC");
          }
        }
        """);
  }

  @Test
  void followsEffectivelyFinalLocalNames() {
    RuleTestHarness.assertFixture(rule, "P6", """
        import java.security.Signature;
        class P6 {
          void m() throws Exception {
            String algorithm = "SHA256withECDSA";
            Signature.getInstance(algorithm); // :: CK-PQC-SIGNATURE
          }
        }
        """);
  }

  @Test
  void adviceFollowsTheSite() {
    var messages = RuleTestHarness.run(rule, "M2", """
        import java.security.Signature;
        import javax.net.ssl.SSLParameters;
        import javax.xml.crypto.dsig.SignatureMethod;
        import javax.xml.crypto.dsig.XMLSignatureFactory;
        class M2 {
          static final class JWSAlgorithm {
            static final String ES256 = "ES256";
          }
          Object m(XMLSignatureFactory xml, SSLParameters params) throws Exception {
            Signature.getInstance("SHA256withRSA");
            params.setSignatureSchemes(new String[] {"ed25519"});
            xml.newSignatureMethod(SignatureMethod.RSA_SHA256, null);
            return JWSAlgorithm.ES256;
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(messages.size() == 4, messages::toString);
    assertTrue(messages.get(0).contains("Signature.getInstance(\"ML-DSA-65\")"), messages.get(0));
    assertTrue(messages.get(1).contains("certificates"), messages.get(1));
    assertTrue(messages.get(2).contains("SignatureMethod"), messages.get(2));
    assertTrue(messages.get(3).contains("RFC 9964"), messages.get(3));
  }

  /**
   * Four of the five JcaContentSignerBuilder constructors in bcpkix 1.87 take a second argument;
   * {@code (String, AlgorithmParameterSpec)} is how RSASSA-PSS is requested.
   */
  @Test
  void flagsSignerBuilderNamesWhateverTheConstructorArity() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.operator.jcajce.P7", """
        package org.bouncycastle.operator.jcajce;
        class P7 {
          static class JcaContentSignerBuilder {
            JcaContentSignerBuilder(String algorithm) {}
            JcaContentSignerBuilder(String algorithm, Object parameters) {}
          }
          void m(Object pss) {
            new JcaContentSignerBuilder("RSASSA-PSS", pss); // :: CK-PQC-SIGNATURE
            new JcaContentSignerBuilder("SHA256withECDSA", null); // :: CK-PQC-SIGNATURE
            new JcaContentSignerBuilder("ML-DSA-65", pss);
          }
        }
        """);
  }

  /** The verify side of the Bouncy Castle PKIX builders, and the signers that wrap an RSA engine. */
  @Test
  void flagsVerifierBuildersAndEngineWrappingSigners() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.P8", """
        package org.bouncycastle.crypto;
        class P8 {
          static class BcRSAContentVerifierProviderBuilder {}
          static class BcECContentVerifierProviderBuilder {}
          static class BcDSAContentVerifierProviderBuilder {}
          static class BcEdDSAContentVerifierProviderBuilder {}
          static class X931Signer {}
          static class GenericSigner {}
          static class BcHssLmsContentVerifierProviderBuilder {}
          void m() {
            new BcRSAContentVerifierProviderBuilder(); // :: CK-PQC-SIGNATURE
            new BcECContentVerifierProviderBuilder(); // :: CK-PQC-SIGNATURE
            new BcDSAContentVerifierProviderBuilder(); // :: CK-PQC-SIGNATURE
            new BcEdDSAContentVerifierProviderBuilder(); // :: CK-PQC-SIGNATURE
            new X931Signer(); // :: CK-PQC-SIGNATURE
            new GenericSigner(); // :: CK-PQC-SIGNATURE
            new BcHssLmsContentVerifierProviderBuilder();
          }
        }
        """);
  }

  /**
   * A project class that happens to carry a library class's simple name is not the library class
   * (#73): once the type resolves, it must be in a Bouncy Castle or Nimbus package. An unresolved
   * type (the library is not on codekoll's classpath) is still matched by name.
   */
  @Test
  void aProjectClassNamedLikeALibrarySignerIsNotReported() {
    RuleTestHarness.assertFixture(rule, "com.acme.crypto.Q1", """
        package com.acme.crypto;
        class Q1 {
          static class GenericSigner {}
          static class ECDSASigner {}
          Object m() {
            new ECDSASigner();
            return new GenericSigner();
          }
        }
        """);
  }

  /** A project builder named like Bouncy Castle's is not reported either (#73). */
  @Test
  void aProjectContentSignerBuilderIsNotReported() {
    RuleTestHarness.assertFixture(rule, "com.acme.crypto.Q2", """
        package com.acme.crypto;
        class Q2 {
          static class JcaContentSignerBuilder { JcaContentSignerBuilder(String algorithm) {} }
          Object m() {
            return new JcaContentSignerBuilder("SHA256withRSA");
          }
        }
        """);
  }

  /** An anonymous subclass of a library signer is still the library signer (#73). */
  @Test
  void anAnonymousSubclassOfALibrarySignerIsReported() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.signers.Q3", """
        package org.bouncycastle.crypto.signers;
        class Q3 {
          static class ECDSASigner {}
          Object m() {
            return new ECDSASigner() {}; // :: CK-PQC-SIGNATURE
          }
        }
        """);
  }

  /** ECDSASigner and Ed25519Signer exist in Bouncy Castle and in Nimbus: the package picks the advice. */
  @Test
  void signersBothLibrariesDefineGetTheAdviceOfTheirPackage() {
    var nimbus = RuleTestHarness.run(rule, "M3", """
        package com.nimbusds.jose.crypto;
        class M3 {
          static class ECDSASigner {}
          Object m() {
            return new ECDSASigner();
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(nimbus.equals(java.util.List.of(PqcGuidance.signature(RequestType.JOSE_SIGNER_CLASS,
        java.util.List.of("ECDSASigner"), true))), nimbus::toString);
    var bouncyCastle = RuleTestHarness.run(rule, "M4", """
        package org.bouncycastle.crypto.signers;
        class M4 {
          static class ECDSASigner {}
          Object m() {
            return new ECDSASigner();
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(bouncyCastle.equals(java.util.List.of(PqcGuidance.signature(RequestType.SIGNER_CLASS,
        java.util.List.of("ECDSASigner"), true))), bouncyCastle::toString);
  }
  /**
   * Google Tink (1.24.0) chooses its algorithm by parameters class or predefined constant, never by
   * a JCA name (#150). Matched only when the owner type is in com.google.crypto.tink, so these
   * stand-ins carry that package; the classical names of CompositeMlDsaParameters, the ML-DSA and
   * SLH-DSA hybrid, stay silent.
   */
  @Test
  void flagsTinkSignatureParametersAndConstants() {
    RuleTestHarness.assertFixture(rule, "com.google.crypto.tink.signature.T1", """
        package com.google.crypto.tink.signature;
        class T1 {
          static class EcdsaParameters { static Object builder() { return null; } }
          static class Ed25519Parameters { static Object create() { return null; } }
          static class RsaSsaPkcs1Parameters { static Object builder() { return null; } }
          static class RsaSsaPssParameters { static Object builder() { return null; } }
          static class MlDsaParameters { static Object create() { return null; } }
          static class CompositeMlDsaParameters {
            static Object builder() { return null; }
            static class ClassicalAlgorithm { static final Object ECDSA_P256 = null; }
          }
          static class PredefinedSignatureParameters {
            static final Object ECDSA_P256 = null;
            static final Object RSA_SSA_PSS_3072_SHA256_SHA256_32_F4 = null;
            static final Object ML_DSA_65 = null;
            static final Object SLH_DSA_SHA2_128S = null;
          }
          static class SignatureKeyTemplates { static final Object ED25519WithRawOutput = null; }
          void m() {
            EcdsaParameters.builder(); // :: CK-PQC-SIGNATURE
            Ed25519Parameters.create(); // :: CK-PQC-SIGNATURE
            RsaSsaPkcs1Parameters.builder(); // :: CK-PQC-SIGNATURE
            RsaSsaPssParameters.builder(); // :: CK-PQC-SIGNATURE
            Object a = PredefinedSignatureParameters.ECDSA_P256; // :: CK-PQC-SIGNATURE
            Object b = PredefinedSignatureParameters.RSA_SSA_PSS_3072_SHA256_SHA256_32_F4; // :: CK-PQC-SIGNATURE
            Object c = SignatureKeyTemplates.ED25519WithRawOutput; // :: CK-PQC-SIGNATURE
            MlDsaParameters.create();
            CompositeMlDsaParameters.builder();
            Object d = CompositeMlDsaParameters.ClassicalAlgorithm.ECDSA_P256;
            Object e = PredefinedSignatureParameters.ML_DSA_65;
            Object f = PredefinedSignatureParameters.SLH_DSA_SHA2_128S;
          }
        }
        """);
    var messages = RuleTestHarness.run(rule, "com.google.crypto.tink.jwt.T2", """
        package com.google.crypto.tink.jwt;
        class T2 {
          static class JwtEcdsaParameters { static Object builder() { return null; } }
          static class JwtMlDsaParameters { static Object create() { return null; } }
          void m() {
            JwtEcdsaParameters.builder();
            JwtMlDsaParameters.create();
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(messages.equals(java.util.List.of(PqcGuidance.signature(RequestType.TINK_JWT_SIGNATURE,
        java.util.List.of("JwtEcdsaParameters"), true))), messages::toString);
    assertTrue(messages.get(0).contains("JwtMlDsaParameters"), messages.get(0));
    String signature = PqcGuidance.signature(RequestType.TINK_SIGNATURE,
        java.util.List.of("EcdsaParameters"), true);
    assertTrue(signature.contains("PredefinedSignatureParameters.ML_DSA_65")
        && signature.contains("CompositeMlDsaParameters"), signature);
  }

  /** The same names outside Tink's package are somebody else's classes. */
  @Test
  void ignoresTinkNamesOutsideTinksPackage() {
    RuleTestHarness.assertFixture(rule, "com.example.crypto.T3", """
        package com.example.crypto;
        class T3 {
          static class EcdsaParameters { static Object builder() { return null; } }
          static class PredefinedSignatureParameters { static final Object ECDSA_P256 = null; }
          void m() {
            EcdsaParameters.builder();
            Object a = PredefinedSignatureParameters.ECDSA_P256;
          }
        }
        """);
  }
  /**
   * The other Tink spellings of a classical choice: a key manager's template method, a
   * SignatureKeyTemplates factory, a qualified owner, a factory with arguments, and a builder chain
   * (one finding, at the factory), and a statically imported constant used bare (#150).
   */
  @Test
  void flagsTinkTemplatesAndFactoriesOnce() {
    RuleTestHarness.assertFixture(rule, "com.google.crypto.tink.signature.T6", """
        package com.google.crypto.tink.signature;
        import static com.google.crypto.tink.signature.T6.PredefinedSignatureParameters.ECDSA_P384;
        class T6 {
          static class Builder {
            Builder setCurveType(Object curve) { return this; }
            Object build() { return null; }
          }
          static class EcdsaParameters { static Builder builder() { return new Builder(); } }
          static class Ed25519Parameters { static Object create(Object variant) { return null; } }
          static class EcdsaSignKeyManager { static Object ecdsaP256Template() { return null; } }
          static class Ed25519PrivateKeyManager { static Object rawEd25519Template() { return null; } }
          static class RsaSsaPssSignKeyManager { static Object rsa3072PssSha256F4Template() { return null; } }
          static class SignatureKeyTemplates {
            static Object createEcdsaKeyTemplate(Object hash, Object curve) { return null; }
          }
          static class PredefinedSignatureParameters { static final Object ECDSA_P384 = null; }
          void m() {
            EcdsaParameters.builder().setCurveType(null).build(); // :: CK-PQC-SIGNATURE
            T6.EcdsaParameters.builder(); // :: CK-PQC-SIGNATURE
            Ed25519Parameters.create(null); // :: CK-PQC-SIGNATURE
            EcdsaSignKeyManager.ecdsaP256Template(); // :: CK-PQC-SIGNATURE
            Ed25519PrivateKeyManager.rawEd25519Template(); // :: CK-PQC-SIGNATURE
            RsaSsaPssSignKeyManager.rsa3072PssSha256F4Template(); // :: CK-PQC-SIGNATURE
            SignatureKeyTemplates.createEcdsaKeyTemplate(null, null); // :: CK-PQC-SIGNATURE
            Object bare = ECDSA_P384; // :: CK-PQC-SIGNATURE
          }
        }
        """);
    RuleTestHarness.assertFixture(rule, "com.google.crypto.tink.jwt.T7", """
        package com.google.crypto.tink.jwt;
        class T7 {
          static class JwtRsaSsaPkcs1Parameters { static Object builder() { return null; } }
          static class JwtRsaSsaPssParameters { static Object builder() { return null; } }
          void m() {
            JwtRsaSsaPkcs1Parameters.builder(); // :: CK-PQC-SIGNATURE
            JwtRsaSsaPssParameters.builder(); // :: CK-PQC-SIGNATURE
          }
        }
        """);
    String advice = PqcGuidance.signature(RequestType.TINK_SIGNATURE, java.util.List.of("ecdsaP256Template"),
        true);
    assertTrue(advice.contains("Conscrypt") && advice.contains("SignatureConfig2026"), advice);
  }
  /** Apache SSHD 2.20.1 signature constants; it offers no post-quantum one, so all are reported (#150). */
  @Test
  void flagsSshdSignatureConstants() {
    RuleTestHarness.assertFixture(rule, "org.apache.sshd.common.signature.T9", """
        package org.apache.sshd.common.signature;
        import java.util.List;
        class T9 {
          enum BuiltinSignatures { dsa, rsaSHA256, nistp256_cert, ed25519, sk_ssh_ed25519 }
          List<BuiltinSignatures> m() {
            Object a = BuiltinSignatures.dsa; // :: CK-PQC-SIGNATURE
            Object b = BuiltinSignatures.nistp256_cert; // :: CK-PQC-SIGNATURE
            Object c = BuiltinSignatures.sk_ssh_ed25519; // :: CK-PQC-SIGNATURE
            return List.of(BuiltinSignatures.rsaSHA256, // :: CK-PQC-SIGNATURE
                BuiltinSignatures.ed25519);
          }
          boolean check(BuiltinSignatures s) {
            return s == BuiltinSignatures.dsa;
          }
        }
        """);
    RuleTestHarness.assertFixture(rule, "com.example.ssh.T10", """
        package com.example.ssh;
        class T10 {
          enum BuiltinSignatures { rsa }
          Object m() {
            return BuiltinSignatures.rsa;
          }
        }
        """);
    var listed = RuleTestHarness.run(rule, "org.apache.sshd.common.signature.T13", """
        package org.apache.sshd.common.signature;
        class T13 {
          enum BuiltinSignatures { rsaSHA256, ed25519 }
          Object[] m() {
            return new Object[] {BuiltinSignatures.rsaSHA256, BuiltinSignatures.ed25519};
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(listed.size() == 1 && listed.get(0).startsWith("rsaSHA256, ed25519 "), listed::toString);
    String advice = PqcGuidance.signature(RequestType.SSH_SIGNATURE, java.util.List.of("ed25519"), true);
    assertTrue(advice.contains("SSHD") && advice.contains("no post-quantum"), advice);
  }
}
