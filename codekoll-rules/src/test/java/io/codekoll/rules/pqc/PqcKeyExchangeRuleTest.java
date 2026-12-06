package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.api.Finding;
import io.codekoll.engine.testing.RuleTestHarness;
import java.util.List;
import org.junit.jupiter.api.Test;

class PqcKeyExchangeRuleTest {

  private final PqcKeyExchangeRule rule = new PqcKeyExchangeRule();

  @Test
  void flagsKeyAgreementNamesAliasesAndOids() {
    RuleTestHarness.assertFixture(rule, "P1", """
        import javax.crypto.KeyAgreement;
        class P1 {
          void m() throws Exception {
            KeyAgreement.getInstance("DiffieHellman"); // :: CK-PQC-KEY-EXCHANGE
            KeyAgreement.getInstance("DH"); // :: CK-PQC-KEY-EXCHANGE
            KeyAgreement.getInstance("ECDH"); // :: CK-PQC-KEY-EXCHANGE
            KeyAgreement.getInstance("XDH"); // :: CK-PQC-KEY-EXCHANGE
            KeyAgreement.getInstance("X25519"); // :: CK-PQC-KEY-EXCHANGE
            KeyAgreement.getInstance("X448"); // :: CK-PQC-KEY-EXCHANGE
            KeyAgreement.getInstance("1.3.101.110"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  @Test
  void flagsClassicalKemRsaCiphersAndHpke() {
    RuleTestHarness.assertFixture(rule, "P2", """
        import javax.crypto.Cipher;
        import javax.crypto.KEM;
        class P2 {
          private static final String TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
          void m() throws Exception {
            KEM.getInstance("DHKEM"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("RSA"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("RSA/ECB/PKCS1Padding"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("rsa/ecb/oaepwithsha-256andmgf1padding"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("HPKE"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("RSA", "SunJCE"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance(TRANSFORMATION); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  @Test
  void flagsTlsGroupsSuitesAndPropertiesOncePerSite() {
    RuleTestHarness.assertFixture(rule, "P3", """
        import java.security.Security;
        import javax.net.ssl.SSLParameters;
        import javax.net.ssl.SSLSocket;
        class P3 {
          void m(SSLParameters params, SSLSocket socket) {
            params.setNamedGroups(new String[] {"x25519", "secp256r1"}); // :: CK-PQC-KEY-EXCHANGE
            socket.setEnabledCipherSuites(new String[] {"TLS_AES_256_GCM_SHA384", // :: CK-PQC-KEY-EXCHANGE
                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"});
            System.setProperty("jdk.tls.namedGroups", "x25519,ffdhe2048"); // :: CK-PQC-KEY-EXCHANGE
            Security.setProperty("jdk.tls.namedGroups", "secp384r1"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  /** Suites can also be pinned by system property; the JDK reads three (verified in JDK 26). */
  @Test
  void flagsCipherSuitesSetThroughSystemProperties() {
    RuleTestHarness.assertFixture(rule, "P4", """
        import java.security.Security;
        class P4 {
          void m() {
            System.setProperty("jdk.tls.client.cipherSuites", // :: CK-PQC-KEY-EXCHANGE
                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,TLS_AES_256_GCM_SHA384");
            Security.setProperty("jdk.tls.server.cipherSuites", // :: CK-PQC-KEY-EXCHANGE
                "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256");
            System.setProperty("https.cipherSuites", // :: CK-PQC-KEY-EXCHANGE
                "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA");
            System.setProperty("jdk.tls.client.cipherSuites", "TLS_AES_128_GCM_SHA256");
          }
        }
        """);
  }

  /** JOSE key-management algorithms: RSA key transport and ECDH-ES are quantum-vulnerable. */
  @Test
  void flagsJoseKeyManagementConstants() {
    RuleTestHarness.assertFixture(rule, "P5", """
        class P5 {
          static final class JWEAlgorithm {
            static final String RSA_OAEP_256 = "RSA-OAEP-256";
            static final String ECDH_ES_A128KW = "ECDH-ES+A128KW";
            static final String A128KW = "A128KW";
          }
          Object[] m() {
            return new Object[] {
              JWEAlgorithm.RSA_OAEP_256, // :: CK-PQC-KEY-EXCHANGE
              JWEAlgorithm.ECDH_ES_A128KW, // :: CK-PQC-KEY-EXCHANGE
              JWEAlgorithm.A128KW,
            };
          }
        }
        """);
  }

  @Test
  void ignoresPostQuantumSymmetricAndPasswordBasedNames() {
    RuleTestHarness.assertFixture(rule, "N1", """
        import javax.crypto.Cipher;
        import javax.crypto.KEM;
        class N1 {
          void m() throws Exception {
            KEM.getInstance("ML-KEM");
            KEM.getInstance("ML-KEM-768");
            Cipher.getInstance("AES/GCM/NoPadding");
            Cipher.getInstance("PBEWithHmacSHA256AndAES_256");
            Cipher.getInstance("ChaCha20-Poly1305");
          }
        }
        """);
  }

  @Test
  void ignoresNamesNotKnownAtCompileTime() {
    RuleTestHarness.assertFixture(rule, "N2", """
        import javax.crypto.KeyAgreement;
        class N2 {
          void m(String algorithm) throws Exception {
            KeyAgreement.getInstance(algorithm);
          }
        }
        """);
  }

  @Test
  void exemptsHybridKeyEstablishmentWithMlKemInTheSameMethod() {
    RuleTestHarness.assertFixture(rule, "N3", """
        import javax.crypto.KEM;
        import javax.crypto.KeyAgreement;
        class N3 {
          void hybrid() throws Exception {
            KeyAgreement.getInstance("X25519");
            KEM.getInstance("ML-KEM-768");
          }
          void classicalOnly() throws Exception {
            KeyAgreement.getInstance("X25519"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  @Test
  void ignoresTls13SuitesAndUnrelatedProperties() {
    RuleTestHarness.assertFixture(rule, "N4", """
        import javax.net.ssl.SSLSocket;
        class N4 {
          void m(SSLSocket socket) {
            socket.setEnabledCipherSuites(new String[] {"TLS_AES_256_GCM_SHA384"});
            System.setProperty("jdk.tls.other", "x25519");
          }
        }
        """);
  }

  @Test
  void exemptsTestSources() {
    RuleTestHarness.assertFixture(rule, "src.test.java.N5", """
        import javax.crypto.KeyAgreement;
        class N5 {
          void m() throws Exception {
            KeyAgreement.getInstance("ECDH");
          }
        }
        """);
  }

  @Test
  void guidanceFollowsTheTargetRelease() {
    String source = """
        import javax.crypto.KeyAgreement;
        class R1 {
          void m() throws Exception {
            KeyAgreement.getInstance("ECDH");
          }
        }
        """;
    String release21 = RuleTestHarness.run(rule, "R1", source, 21).findings().get(0).message();
    String release25 = RuleTestHarness.run(rule, "R1", source, 25).findings().get(0).message();
    assertTrue(release21.contains("ML-KEM is not in the Java API this project targets (Java 24 added "
        + "it), but JDK 17.0.21.1 and 21.0.13.1 provide it by name (KEM.getInstance(\"ML-KEM-768\"))"),
        release21);
    assertTrue(release25.contains("built into this project's Java platform"), release25);
  }

  @Test
  void messageNamesTheAlgorithmAndTheBuiltInReplacement() {
    List<Finding> findings = RuleTestHarness.run(rule, "M1", """
        import javax.crypto.KeyAgreement;
        class M1 {
          void m() throws Exception {
            KeyAgreement.getInstance("ECDH");
          }
        }
        """).findings();
    assertEquals(List.of(PqcGuidance.keyEstablishment(RequestType.KEY_AGREEMENT, Family.EC,
        List.of("ECDH"), true)),
        findings.stream().map(Finding::message).toList());
  }

  /**
   * Issue #67: JDK 25.0.5 and 27 offer the hybrid group X25519MLKEM768 and enable it by default. A
   * list that names it next to classical fallbacks is the recommended migration, not a finding.
   */
  @Test
  void exemptsTlsGroupListsThatIncludeTheHybridGroup() {
    RuleTestHarness.assertFixture(rule, "N6", """
        import java.security.Security;
        import javax.net.ssl.SSLParameters;
        class N6 {
          private static final String[] GROUPS = {"X25519MLKEM768", "x25519", "secp256r1"};
          void m(SSLParameters params) {
            params.setNamedGroups(new String[] {"X25519MLKEM768", "x25519"});
            params.setNamedGroups(GROUPS);
            System.setProperty("jdk.tls.namedGroups", "X25519MLKEM768,x25519,secp256r1");
            Security.setProperty("jdk.tls.namedGroups", "x25519"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  /**
   * Bouncy Castle's lightweight API and Nimbus JOSE name the algorithm in the class, not in a
   * string. Stand-in classes, because codekoll does not depend on either library: matching is by
   * simple name, as for JOSE constants. Names verified against bcprov/bcpkix 1.87 and
   * nimbus-jose-jwt 10.11.
   */
  @Test
  void flagsLibraryEncryptionAndAgreementClasses() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.P6", """
        package org.bouncycastle.crypto;
        class P6 {
          static class RSAEngine {}
          static class ElGamalEngine {}
          static class SM2Engine {}
          static class ECDHBasicAgreement {}
          static class X25519Agreement {}
          static class DHBasicAgreement {}
          static class ECIESKEMGenerator {}
          static class JceKeyTransRecipientInfoGenerator {}
          static class JceKeyAgreeRecipientInfoGenerator {}
          static class RSAEncrypter {}
          static class ECDHEncrypter {}
          static class X25519Decrypter {}
          void m() {
            new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            new ElGamalEngine(); // :: CK-PQC-KEY-EXCHANGE
            new SM2Engine(); // :: CK-PQC-KEY-EXCHANGE
            new ECDHBasicAgreement(); // :: CK-PQC-KEY-EXCHANGE
            new X25519Agreement(); // :: CK-PQC-KEY-EXCHANGE
            new DHBasicAgreement(); // :: CK-PQC-KEY-EXCHANGE
            new ECIESKEMGenerator(); // :: CK-PQC-KEY-EXCHANGE
            new JceKeyTransRecipientInfoGenerator(); // :: CK-PQC-KEY-EXCHANGE
            new JceKeyAgreeRecipientInfoGenerator(); // :: CK-PQC-KEY-EXCHANGE
            new RSAEncrypter(); // :: CK-PQC-KEY-EXCHANGE
            new ECDHEncrypter(); // :: CK-PQC-KEY-EXCHANGE
            new X25519Decrypter(); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  @Test
  void ignoresPostQuantumAndSymmetricLibraryClassesAndExemptsTheHybrid() {
    RuleTestHarness.assertFixture(rule, "N7", """
        class N7 {
          static class MLKEMGenerator {}
          static class X25519Agreement {}
          static class AESEncrypter {}
          static class DirectEncrypter {}
          void postQuantum() {
            new MLKEMGenerator();
            new AESEncrypter();
            new DirectEncrypter();
          }
          void hybrid() {
            new X25519Agreement();
            new MLKEMGenerator();
          }
        }
        """);
  }

  /** A local that is assigned once is as constant as a final one; a reassigned local is not. */
  @Test
  void followsEffectivelyFinalLocalNames() {
    RuleTestHarness.assertFixture(rule, "P7", """
        import javax.crypto.Cipher;
        import javax.crypto.KeyAgreement;
        class P7 {
          void m(boolean modern) throws Exception {
            String transformation = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding";
            Cipher.getInstance(transformation); // :: CK-PQC-KEY-EXCHANGE
            String changed = "X25519";
            if (modern) {
              changed = "ML-KEM";
            }
            KeyAgreement.getInstance(changed);
          }
        }
        """);
  }

  @Test
  void adviceFollowsTheSite() {
    List<String> messages = RuleTestHarness.run(rule, "M2", """
        import javax.crypto.Cipher;
        import javax.net.ssl.SSLParameters;
        import javax.net.ssl.SSLSocket;
        class M2 {
          static final class JWEAlgorithm {
            static final String RSA_OAEP_256 = "RSA-OAEP-256";
          }
          Object m(SSLParameters params, SSLSocket socket) throws Exception {
            params.setNamedGroups(new String[] {"x25519"});
            socket.setEnabledCipherSuites(new String[] {"TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"});
            Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            Cipher.getInstance("HPKE");
            return JWEAlgorithm.RSA_OAEP_256;
          }
        }
        """).findings().stream().map(Finding::message).toList();
    assertEquals(5, messages.size(), messages::toString);
    assertTrue(messages.get(0).contains("X25519MLKEM768"), messages.get(0));
    assertTrue(messages.get(1).contains("TLS 1.3"), messages.get(1));
    assertTrue(messages.get(2).contains("AES/GCM"), messages.get(2));
    assertTrue(messages.get(3).contains("DHKEM"), messages.get(3));
    assertTrue(messages.get(4).contains("JWE"), messages.get(4));
  }

  /**
   * List order decides. In handshakes on Temurin 25.0.5 and Oracle 27.0.1 a client list of
   * {"x25519", "X25519MLKEM768"} negotiated x25519 against a server that prefers the hybrid group:
   * the server takes the first group of the client's list that it supports.
   */
  @Test
  void reportsTlsGroupListsThatPutAClassicalGroupBeforeTheHybridGroup() {
    RuleTestHarness.assertFixture(rule, "P8", """
        import javax.net.ssl.SSLParameters;
        class P8 {
          void m(SSLParameters params) {
            params.setNamedGroups(new String[] {"x25519", "X25519MLKEM768"}); // :: CK-PQC-KEY-EXCHANGE
            System.setProperty("jdk.tls.namedGroups", "secp256r1,X25519MLKEM768,x25519"); // :: CK-PQC-KEY-EXCHANGE
            params.setNamedGroups(new String[] {"X25519MLKEM768", "x25519"});
          }
        }
        """);
    List<String> messages = RuleTestHarness.run(rule, "M3", """
        import javax.net.ssl.SSLParameters;
        class M3 {
          void m(SSLParameters params) {
            params.setNamedGroups(new String[] {"secp256r1", "X25519MLKEM768", "x25519"});
          }
        }
        """).findings().stream().map(Finding::message).toList();
    assertEquals(List.of(PqcGuidance.tlsGroupOrder(List.of("secp256r1"), "X25519MLKEM768")), messages);
  }

  /** Hybrid and pure ML-KEM groups of the IANA registry, which BCJSSE 1.87 accepts by these names. */
  @Test
  void exemptsTlsGroupListsLedByAnyRegisteredPostQuantumGroup() {
    RuleTestHarness.assertFixture(rule, "N8", """
        import javax.net.ssl.SSLParameters;
        class N8 {
          void m(SSLParameters params) {
            params.setNamedGroups(new String[] {"SecP256r1MLKEM768", "secp256r1"});
            params.setNamedGroups(new String[] {"SecP384r1MLKEM1024", "X25519MLKEM768", "secp384r1"});
            System.setProperty("jdk.tls.namedGroups", "MLKEM768,x25519");
          }
        }
        """);
  }

  /**
   * Bouncy Castle signers take the RSA primitive as a constructor argument, for example
   * {@code new PSSSigner(new RSAEngine(), digest, saltLength)} (bcprov 1.87). That engine signs, it
   * does not encrypt, so the decrypt-later warning does not apply; the signature rule reports the
   * signer.
   */
  @Test
  void doesNotReportTheRsaPrimitiveHandedToASigner() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.N9", """
        package org.bouncycastle.crypto;
        class N9 {
          static class RSAEngine {}
          static class RSABlindedEngine {}
          static class PKCS1Encoding {
            PKCS1Encoding(Object cipher) {}
          }
          static class OAEPEncoding {
            OAEPEncoding(Object cipher) {}
          }
          static class PSSSigner {
            PSSSigner(Object cipher, int saltLength) {}
          }
          static class GenericSigner {
            GenericSigner(Object cipher) {}
          }
          Object sign() {
            return new PSSSigner(new RSAEngine(), 32);
          }
          Object signEncoded() {
            return new GenericSigner(new PKCS1Encoding(new RSABlindedEngine()));
          }
          Object encrypt() {
            return new OAEPEncoding(new RSAEngine()); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  /**
   * An engine held in a local reaches the signer the same way (#153): every use of the local is a
   * signer's constructor argument, directly or through an encoding held in another local.
   */
  @Test
  void doesNotReportAnRsaPrimitiveHandedToASignerThroughALocal() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.N10", """
        package org.bouncycastle.crypto;
        class N10 {
          static class RSAEngine {
            void init(boolean forEncryption, Object key) {}
          }
          static class PKCS1Encoding {
            PKCS1Encoding(Object cipher) {}
          }
          static class PSSSigner {
            PSSSigner(Object cipher, int saltLength) {}
          }
          static class GenericSigner {
            GenericSigner(Object cipher) {}
          }
          Object sign() {
            RSAEngine engine = new RSAEngine();
            return new PSSSigner(engine, 32);
          }
          Object signTwice(boolean pss) {
            var engine = new RSAEngine();
            return pss ? new PSSSigner(engine, 32) : new GenericSigner(engine);
          }
          Object signEncoded() {
            RSAEngine engine = new RSAEngine();
            PKCS1Encoding encoding = new PKCS1Encoding(engine);
            return new GenericSigner(encoding);
          }
          Object signEncodedInline() {
            PKCS1Encoding encoding = new PKCS1Encoding(new RSAEngine());
            return new GenericSigner(encoding);
          }
          Object signInLambda() {
            java.util.function.Supplier<Object> signer = () -> {
              RSAEngine engine = new RSAEngine();
              return new PSSSigner(engine, 32);
            };
            return signer.get();
          }
          Object fourLocalsDeep() {
            RSAEngine engine = new RSAEngine();
            PKCS1Encoding first = new PKCS1Encoding(engine);
            PKCS1Encoding second = new PKCS1Encoding(first);
            PKCS1Encoding third = new PKCS1Encoding(second);
            return new GenericSigner(third);
          }
          Object shadowedInAnAnonymousClass() {
            RSAEngine engine = new RSAEngine();
            Object signer = new PSSSigner(engine, 32);
            Runnable other = new Runnable() {
              @Override
              public void run() {
                RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
                engine.init(true, null);
              }
            };
            other.run();
            return signer;
          }
          static final Object STATIC_SIGNER;
          static {
            RSAEngine engine = new RSAEngine();
            STATIC_SIGNER = new PSSSigner(engine, 32);
          }
        }
        """);
  }

  /**
   * Any other use keeps the finding: the engine may encrypt. Fields stay reported because the rules
   * are method-local, and so do a reassigned local, one that is never used, and one followed more
   * than four locals deep.
   */
  @Test
  void reportsAnRsaPrimitiveInALocalWithAnyUseBesidesASigner() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.P10", """
        package org.bouncycastle.crypto;
        class P10 {
          static class RSAEngine {
            void init(boolean forEncryption, Object key) {}
          }
          static class OAEPEncoding {
            OAEPEncoding(Object cipher) {}
          }
          static class PKCS1Encoding {
            PKCS1Encoding(Object cipher) {}
            void init(boolean forEncryption, Object key) {}
          }
          static class PSSSigner {
            PSSSigner(Object cipher, int saltLength) {}
          }
          static class GenericSigner {
            GenericSigner(Object cipher) {}
          }
          private final RSAEngine field = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
          Object sameNameInSiblingScopes(boolean sign) {
            if (sign) {
              RSAEngine engine = new RSAEngine();
              return new PSSSigner(engine, 32);
            } else {
              RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
              engine.init(true, null);
              return engine;
            }
          }
          Object initialisedForEncryption() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            engine.init(true, null);
            return new PSSSigner(engine, 32);
          }
          Object encodingUsedBesidesTheSigner() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            PKCS1Encoding encoding = new PKCS1Encoding(engine);
            encoding.init(true, null);
            return new GenericSigner(encoding);
          }
          Object capturedByALambda() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            Runnable encrypt = () -> engine.init(true, null);
            encrypt.run();
            return new PSSSigner(engine, 32);
          }
          Object passedToAMethod() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            keep(engine);
            return new PSSSigner(engine, 32);
          }
          Object aliased() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            RSAEngine alias = engine;
            alias.init(true, null);
            return new PSSSigner(engine, 32);
          }
          Object fiveLocalsDeep() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            PKCS1Encoding first = new PKCS1Encoding(engine);
            PKCS1Encoding second = new PKCS1Encoding(first);
            PKCS1Encoding third = new PKCS1Encoding(second);
            PKCS1Encoding fourth = new PKCS1Encoding(third);
            return new GenericSigner(fourth);
          }
          static void keep(Object o) {}
          Object[] signAndEncrypt() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            return new Object[] {new PSSSigner(engine, 32), new OAEPEncoding(engine)};
          }
          Object signAndReturn() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            new PSSSigner(engine, 32);
            return engine;
          }
          Object reassigned() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
            return new PSSSigner(engine, 32);
          }
          void unused() {
            RSAEngine engine = new RSAEngine(); // :: CK-PQC-KEY-EXCHANGE
          }
          Object signField() {
            return new PSSSigner(field, 32);
          }
        }
        """);
  }

  /**
   * X25519MLKEM768 is a TLS 1.3 group, so a protocol list without TLSv1.3 rules out hybrid key
   * exchange whatever the group list says (#148). The three properties are string constants in the
   * JDK implementation (SSLContextImpl, HttpsClient), verified on Oracle 17.0.21 to 27.0.1.
   */
  @Test
  void flagsTlsProtocolListsWithoutTls13() {
    RuleTestHarness.assertFixture(rule, "P11", """
        import javax.net.ssl.SSLEngine;
        import javax.net.ssl.SSLParameters;
        import javax.net.ssl.SSLServerSocket;
        import javax.net.ssl.SSLSocket;
        class P11 {
          private static final String[] LEGACY = {"TLSv1.2", "TLSv1.1"};
          private static final String[] SUITES = {"TLS_AES_128_GCM_SHA256"};
          void m(SSLParameters params, SSLSocket socket, SSLServerSocket server, SSLEngine engine) {
            params.setProtocols(new String[] {"TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
            params.setProtocols(LEGACY); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(SUITES, new String[] {"TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
            socket.setEnabledProtocols(new String[] {"TLSv1.2", "TLSv1.1", "TLSv1"}); // :: CK-PQC-KEY-EXCHANGE
            server.setEnabledProtocols(new String[] {"TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
            engine.setEnabledProtocols(new String[] {"SSLv3", "SSLv2Hello"}); // :: CK-PQC-KEY-EXCHANGE
            System.setProperty("jdk.tls.client.protocols", "TLSv1.2"); // :: CK-PQC-KEY-EXCHANGE
            System.setProperty("jdk.tls.server.protocols", "TLSv1.1, TLSv1.2"); // :: CK-PQC-KEY-EXCHANGE
            System.setProperty("https.protocols", "TLSv1.2"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
    List<String> messages = RuleTestHarness.run(rule, "M5", """
        import javax.net.ssl.SSLParameters;
        class M5 {
          void m(SSLParameters params) {
            params.setProtocols(new String[] {"TLSv1.2", "TLSv1.1"});
          }
        }
        """).findings().stream().map(Finding::message).toList();
    assertEquals(List.of(PqcGuidance.keyEstablishment(RequestType.TLS_PROTOCOL, Family.EC,
        List.of("TLSv1.2", "TLSv1.1"), true)), messages);
    assertTrue(messages.get(0).startsWith("The protocol list TLSv1.2, TLSv1.1 leaves out TLSv1.3"),
        messages.get(0));
    assertTrue(messages.get(0).contains("Add TLSv1.3 to the list: JDK 25.0.5+ and 27+ then negotiate "
        + "X25519MLKEM768 by default"), messages.get(0));
  }

  /**
   * Not reported: a list that includes TLSv1.3 anywhere, also through a constant of another class
   * (the highest common version wins, so order does not matter); a list with an element that is not
   * a constant, or a name the JDK does not know (a future TLSv1.4, a wrong case: the JDK matches
   * exactly and throws); a list with a DTLS version, where TLSv1.3 is not the fix; an empty list or
   * property value; the protocol properties set through Security (the JDK reads them from System);
   * and SSLContext.getInstance("TLSv1.2"), whose server side still enables TLS 1.3 on every JDK
   * probed.
   */
  @Test
  void exemptsProtocolListsWithTls13OrThatCannotBeRead() {
    RuleTestHarness.assertFixture(rule, "N11", """
        import java.security.Security;
        import javax.net.ssl.SSLContext;
        import javax.net.ssl.SSLEngine;
        import javax.net.ssl.SSLParameters;
        class N11 {
          static class Versions {
            static final String LATEST = "TLSv1.3";
          }
          void m(SSLParameters params, SSLEngine engine, String configured, String[] fromConfig)
              throws Exception {
            params.setProtocols(new String[] {"TLSv1.2", "TLSv1.3"});
            params.setProtocols(new String[] {"TLSv1.3"});
            params.setProtocols(fromConfig);
            params.setProtocols(new String[] {"TLSv1.2", configured});
            params.setProtocols(new String[] {"TLSv1.4", "TLSv1.2"});
            params.setProtocols(new String[0]);
            params.setProtocols(new String[] {});
            params.setProtocols(new String[] {"TLSv1.2", null});
            params.setProtocols(new String[] {"TLSv1.2", Versions.LATEST});
            params.setProtocols(new String[] {"tlsv1.2"});
            engine.setEnabledProtocols(new String[] {"DTLSv1.2", "DTLSv1.0"});
            engine.setEnabledProtocols(new String[] {"DTLSv1.2", "TLSv1.2"});
            new SSLParameters(new String[] {"TLS_AES_128_GCM_SHA256"}, new String[] {"TLSv1.3", "TLSv1.2"});
            new SSLParameters(new String[] {"TLS_AES_128_GCM_SHA256"});
            System.setProperty("jdk.tls.client.protocols", "TLSv1.3,TLSv1.2");
            System.setProperty("jdk.tls.client.protocols", "");
            System.setProperty("https.protocols", configured);
            Security.setProperty("jdk.tls.client.protocols", "TLSv1.2");
            SSLContext.getInstance("TLSv1.2");
          }
        }
        """);
  }

  /**
   * {@code new SSLParameters(cipherSuites)} and {@code new SSLParameters(cipherSuites, protocols)}
   * take a suite list as setCipherSuites does (#155). The two-argument form is one finding: its
   * protocol list when that leaves out TLSv1.3, naming the classical suites too, else its suites.
   */
  @Test
  void flagsCipherSuitesPassedToTheSslParametersConstructor() {
    String source = """
        import javax.net.ssl.SSLParameters;
        class P155 {
          private static final String[] LEGACY = {"TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"};
          private static final String[] MIXED = {"TLS_AES_128_GCM_SHA256", "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384"};
          private static final String ECDHE = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
          private static final String[] TWO = {ECDHE, "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384"};
          private static final String[] SCSV = {"TLS_EMPTY_RENEGOTIATION_INFO_SCSV"};
          private static final String[] TLS12 = {"TLSv1.2"};
          void m(String[] fromConfig, String configured) {
            new SSLParameters(new String[] {"TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"}); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(LEGACY, new String[] {"TLSv1.3", "TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(LEGACY, new String[] {"TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(MIXED, new String[] {"TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(new String[] {ECDHE, configured}, TLS12); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(SCSV, TLS12); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(TWO, TLS12); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(LEGACY, fromConfig); // :: CK-PQC-KEY-EXCHANGE
            new SSLParameters(LEGACY, new String[] {"DTLSv1.2"});
            new SSLParameters(LEGACY, new String[] {"DTLSv1.2", "DTLSv1.0"});
            new SSLParameters((String[]) null);
            new SSLParameters(new String[] {"TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384"});
            new SSLParameters(new String[] {"TLS_AES_128_GCM_SHA256"}, new String[] {"TLSv1.3"});
            new SSLParameters(fromConfig);
            new SSLParameters(fromConfig, new String[] {"TLSv1.3"});
            new SSLParameters();
          }
        }
        """;
    RuleTestHarness.assertFixture(rule, "P155", source);
    List<String> messages = RuleTestHarness.run(rule, "P155", source).findings().stream()
        .map(Finding::message)
        .toList();
    assertTrue(messages.get(0).startsWith("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 TLS 1.2 key exchange"),
        messages.get(0));
    assertTrue(messages.get(1).startsWith("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 TLS 1.2 key exchange"),
        messages.get(1));
    assertTrue(messages.get(2).startsWith("The protocol list TLSv1.2 leaves out TLSv1.3")
        && messages.get(2).contains("The suite TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 passed with it is TLS 1.2")
        && messages.get(2).contains("add a TLS 1.3 suite"), messages.get(2));
    assertTrue(messages.get(3).contains("TLS_DHE_RSA_WITH_AES_256_GCM_SHA384 passed with it is TLS 1.2")
        && !messages.get(3).contains("add a TLS 1.3 suite"), messages.get(3));
    // A suite list with a non-constant entry may hold the TLS 1.3 suite: no claim that it lacks one.
    assertTrue(messages.get(4).startsWith("The protocol list TLSv1.2 leaves out TLSv1.3")
        && !messages.get(4).contains("add a TLS 1.3 suite"), messages.get(4));
    // No classical suite to name, but still no TLS 1.3 suite to run.
    assertTrue(!messages.get(5).contains("passed with it") && messages.get(5).contains("add a TLS 1.3 suite"),
        messages.get(5));
    assertTrue(messages.get(6).contains("The suites TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256, "
        + "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384 passed with it are TLS 1.2"), messages.get(6));
    assertTrue(messages.get(7).startsWith("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 TLS 1.2 key exchange"),
        messages.get(7));
    assertEquals(8, messages.size(), messages::toString);
  }

  /**
   * A TLS list that names a post-quantum group or TLSv1.3 configures the connection, not this
   * method's own key agreement: it does not make a KeyAgreement or KEM next to it hybrid.
   */
  @Test
  void tlsConfigurationDoesNotMakeAKeyAgreementHybrid() {
    RuleTestHarness.assertFixture(rule, "P12", """
        import javax.crypto.KEM;
        import javax.crypto.KeyAgreement;
        import javax.net.ssl.SSLEngine;
        import javax.net.ssl.SSLParameters;
        class P12 {
          private static final String[] SUITES = {"TLS_AES_128_GCM_SHA256"};
          void protocols(SSLParameters params) throws Exception {
            params.setProtocols(new String[] {"TLSv1.3"});
            KeyAgreement.getInstance("X25519"); // :: CK-PQC-KEY-EXCHANGE
          }
          void protocolProperty() throws Exception {
            System.setProperty("jdk.tls.client.protocols", "TLSv1.3,TLSv1.2");
            KeyAgreement.getInstance("ECDH"); // :: CK-PQC-KEY-EXCHANGE
          }
          void protocolConstructor() throws Exception {
            new SSLParameters(SUITES, new String[] {"TLSv1.3"});
            KEM.getInstance("DHKEM"); // :: CK-PQC-KEY-EXCHANGE
          }
          void enabledProtocols(SSLEngine engine) throws Exception {
            engine.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            KeyAgreement.getInstance("DiffieHellman"); // :: CK-PQC-KEY-EXCHANGE
          }
          void hybridGroup(SSLParameters params) throws Exception {
            params.setNamedGroups(new String[] {"X25519MLKEM768"});
            KeyAgreement.getInstance("X25519"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
  }

  /**
   * Tink hybrid encryption (1.24.0): ECIES and the classical HPKE KEMs are reported; X-Wing, Tink's
   * ML-KEM-768 and X25519 hybrid KEM, is not. X-Wing configures Tink's own HPKE, so it does not make a
   * JCA key agreement in the same method hybrid, and a JCA ML-KEM request does not make Tink's ECIES
   * hybrid either (#150). X_WING is a field access, which the hybrid check does not look at; the
   * fixture guards that should it ever start to.
   */
  @Test
  void flagsTinkHybridEncryptionWithAClassicalKem() {
    RuleTestHarness.assertFixture(rule, "com.google.crypto.tink.hybrid.T4", """
        package com.google.crypto.tink.hybrid;
        import javax.crypto.KeyAgreement;
        class T4 {
          static class EciesParameters { static Object builder() { return null; } }
          static class HpkeParameters {
            static Object builder() { return null; }
            static class KemId {
              static final Object DHKEM_P256_HKDF_SHA256 = null;
              static final Object DHKEM_X25519_HKDF_SHA256 = null;
              static final Object DHKEM_P384_HKDF_SHA384 = null;
              static final Object DHKEM_P521_HKDF_SHA512 = null;
              static final Object X_WING = null;
            }
          }
          static class PredefinedHybridParameters {
            static final Object ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM = null;
            static final Object HPKE_X25519_HKDF_SHA256_AES_128_GCM = null;
            static final Object HPKE_P256_HKDF_SHA256_AES_128_GCM = null;
            static final Object HPKE_XWING_HKDF_SHA256_CHACHA20_POLY1305 = null;
          }
          static class HybridKeyTemplates {
            static final Object ECIES_P256_HKDF_HMAC_SHA256_AES128_CTR_HMAC_SHA256 = null;
            static Object createEciesAeadHkdfKeyTemplate(Object curve) { return null; }
          }
          void m() {
            EciesParameters.builder(); // :: CK-PQC-KEY-EXCHANGE
            Object a = HpkeParameters.KemId.DHKEM_P256_HKDF_SHA256; // :: CK-PQC-KEY-EXCHANGE
            Object b = HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256; // :: CK-PQC-KEY-EXCHANGE
            Object c = PredefinedHybridParameters.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM; // :: CK-PQC-KEY-EXCHANGE
            Object d = PredefinedHybridParameters.HPKE_X25519_HKDF_SHA256_AES_128_GCM; // :: CK-PQC-KEY-EXCHANGE
            Object e = HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_CTR_HMAC_SHA256; // :: CK-PQC-KEY-EXCHANGE
            HpkeParameters.builder();
            Object f = PredefinedHybridParameters.HPKE_XWING_HKDF_SHA256_CHACHA20_POLY1305;
          }
          static class EciesAeadHkdfPrivateKeyManager {
            static Object eciesP256HkdfHmacSha256Aes128GcmTemplate() { return null; }
          }
          void more() throws Exception {
            Object a = HpkeParameters.KemId.DHKEM_P384_HKDF_SHA384; // :: CK-PQC-KEY-EXCHANGE
            Object b = HpkeParameters.KemId.DHKEM_P521_HKDF_SHA512; // :: CK-PQC-KEY-EXCHANGE
            Object c = PredefinedHybridParameters.HPKE_P256_HKDF_SHA256_AES_128_GCM; // :: CK-PQC-KEY-EXCHANGE
            EciesAeadHkdfPrivateKeyManager.eciesP256HkdfHmacSha256Aes128GcmTemplate(); // :: CK-PQC-KEY-EXCHANGE
            HybridKeyTemplates.createEciesAeadHkdfKeyTemplate(null); // :: CK-PQC-KEY-EXCHANGE
          }
          void eciesBesideJcaMlKemIsNotAHybrid() throws Exception {
            javax.crypto.KEM.getInstance("ML-KEM");
            EciesParameters.builder(); // :: CK-PQC-KEY-EXCHANGE
          }
          void xWingIsNotAJcaHybrid() throws Exception {
            Object kem = HpkeParameters.KemId.X_WING;
            KeyAgreement.getInstance("X25519"); // :: CK-PQC-KEY-EXCHANGE
          }
        }
        """);
    String message = PqcGuidance.keyEstablishment(RequestType.TINK_HYBRID, Family.EC,
        List.of("EciesParameters"), true);
    assertTrue(message.contains("X_WING") && message.contains("HPKE_XWING_HKDF_SHA256_CHACHA20_POLY1305")
        && message.contains("Conscrypt"), message);
    RuleTestHarness.assertFixture(rule, "com.example.crypto.T5", """
        package com.example.crypto;
        class T5 {
          static class EciesParameters { static Object builder() { return null; } }
          void m() {
            EciesParameters.builder();
          }
        }
        """);
  }

  /**
   * Apache SSHD 2.20.1 picks key exchange by BuiltinDHFactories constant (#150). An SSH client offers
   * its list in order and the first one the server supports wins (RFC 4253, 7.1), so a classical
   * constant behind a post-quantum one in the same list is the fallback and stays silent, ahead of
   * it is reported, and a method that names a post-quantum constant anywhere is given the benefit
   * of the doubt.
   */
  @Test
  void flagsSshdClassicalKeyExchangeUnlessAPostQuantumOneLeads() {
    RuleTestHarness.assertFixture(rule, "org.apache.sshd.common.kex.T6", """
        package org.apache.sshd.common.kex;
        import java.util.Arrays;
        import java.util.List;
        class T6 {
          enum BuiltinDHFactories {
            dhg14, dhgex256, ecdhp256, curve25519, curve448, mlkem768x25519, sntrup761x25519
          }
          void classicalOnly() {
            Object a = BuiltinDHFactories.dhg14; // :: CK-PQC-KEY-EXCHANGE
            Object b = BuiltinDHFactories.ecdhp256; // :: CK-PQC-KEY-EXCHANGE
          }
          void postQuantumFirst() {
            List<BuiltinDHFactories> kex = Arrays.asList(BuiltinDHFactories.mlkem768x25519,
                BuiltinDHFactories.curve25519, BuiltinDHFactories.ecdhp256);
          }
          void postQuantumLast() {
            BuiltinDHFactories[] kex = {
                BuiltinDHFactories.curve448, // :: CK-PQC-KEY-EXCHANGE
                BuiltinDHFactories.sntrup761x25519,
                BuiltinDHFactories.dhgex256};
          }
          void postQuantumElsewhereInTheMethod() {
            Object pq = BuiltinDHFactories.mlkem768x25519;
            Object c = BuiltinDHFactories.curve25519;
          }
        }
        """);
    String message = PqcGuidance.keyEstablishment(RequestType.SSH_KEX, Family.XDH, List.of("curve25519"), true);
    assertTrue(message.contains("mlkem768x25519") && message.contains("DEFAULT_KEX_PREFERENCE"), message);
    var order = RuleTestHarness.run(rule, "org.apache.sshd.common.kex.T7", """
        package org.apache.sshd.common.kex;
        class T7 {
          enum BuiltinDHFactories { curve25519, mlkem768x25519 }
          Object[] kex() {
            return new Object[] {BuiltinDHFactories.curve25519, BuiltinDHFactories.mlkem768x25519};
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(order.size() == 1 && order.get(0).contains("before the post-quantum")
        && order.get(0).contains("mlkem768x25519"), order::toString);
    RuleTestHarness.assertFixture(rule, "com.example.ssh.T8", """
        package com.example.ssh;
        class T8 {
          enum BuiltinDHFactories { dhg14 }
          Object m() {
            return BuiltinDHFactories.dhg14;
          }
        }
        """);
  }

  /**
   * SSHD constants that check, remove or compare an algorithm choose nothing; a legacy entry added
   * to SSHD's own defaults, which lead with post-quantum key exchange, is a fallback; and a list is
   * one finding at its first classical entry, naming them all (#150).
   */
  @Test
  void judgesSshdKeyExchangeByWhatTheCodeDoesWithIt() {
    RuleTestHarness.assertFixture(rule, "org.apache.sshd.common.kex.T11", """
        package org.apache.sshd.common.kex;
        import java.util.ArrayList;
        import java.util.Arrays;
        import java.util.EnumSet;
        import java.util.List;
        class T11 {
          enum BuiltinDHFactories {
            dhg1, dhg14, ecdhp256, curve25519, mlkem768x25519;
            String getName() { return name(); }
            Object create() { return null; }
          }
          static final List<BuiltinDHFactories> FIELD = Arrays.asList(
              BuiltinDHFactories.curve25519, // :: CK-PQC-KEY-EXCHANGE
              BuiltinDHFactories.ecdhp256);
          static List<Object> getKeyExchangeFactories() { return new ArrayList<>(); }
          boolean checks(BuiltinDHFactories f, List<BuiltinDHFactories> kex) {
            kex.remove(BuiltinDHFactories.dhg1);
            kex.removeIf(k -> k == BuiltinDHFactories.dhg14);
            String name = BuiltinDHFactories.ecdhp256.getName();
            switch (f) {
              case BuiltinDHFactories.curve25519 -> { return true; }
              default -> { return f != BuiltinDHFactories.dhg1; }
            }
          }
          void legacyFallbackOnDefaults() {
            List<Object> kex = new ArrayList<>(getKeyExchangeFactories());
            kex.add(BuiltinDHFactories.dhg14);
          }
          void receiverAndQualified() {
            BuiltinDHFactories.dhg14.create(); // :: CK-PQC-KEY-EXCHANGE
            Object q = org.apache.sshd.common.kex.T11.BuiltinDHFactories.ecdhp256; // :: CK-PQC-KEY-EXCHANGE
          }
          void unorderedSetWithPostQuantum() {
            Object kex = EnumSet.of(BuiltinDHFactories.curve25519, BuiltinDHFactories.mlkem768x25519);
          }
        }
        """);
    var messages = RuleTestHarness.run(rule, "org.apache.sshd.common.kex.T12", """
        package org.apache.sshd.common.kex;
        import java.util.List;
        class T12 {
          enum BuiltinDHFactories { dhg14, ecdhp256, curve25519, mlkem768x25519 }
          Object classical() {
            return List.of(BuiltinDHFactories.curve25519, BuiltinDHFactories.ecdhp256, BuiltinDHFactories.dhg14);
          }
          Object ordered() {
            return List.of(BuiltinDHFactories.curve25519, BuiltinDHFactories.ecdhp256,
                BuiltinDHFactories.mlkem768x25519, BuiltinDHFactories.dhg14);
          }
        }
        """).findings().stream().map(io.codekoll.api.Finding::message).toList();
    assertTrue(messages.size() == 2 && messages.get(0).startsWith("curve25519, ecdhp256, dhg14 ")
        && messages.get(1).startsWith("curve25519, ecdhp256 are listed before"), messages::toString);
    assertTrue(messages.get(0).contains("Bouncy Castle"), messages.get(0));
  }

  /** RSA-KEM and ECIES-KEM are KEMs: paired with ML-KEM in one method they are the hybrid. */
  @Test
  void treatsLibraryKemClassesAsKems() {
    RuleTestHarness.assertFixture(rule, "org.bouncycastle.crypto.P9", """
        package org.bouncycastle.crypto;
        class P9 {
          static class RSAKEMGenerator {}
          static class ECIESKEMGenerator {}
          static class ECIESKEMExtractor {}
          static class MLKEMGenerator {}
          static class BcRSAAsymmetricKeyWrapper {}
          void classical() {
            new RSAKEMGenerator(); // :: CK-PQC-KEY-EXCHANGE
            new ECIESKEMExtractor(); // :: CK-PQC-KEY-EXCHANGE
            new BcRSAAsymmetricKeyWrapper(); // :: CK-PQC-KEY-EXCHANGE
          }
          void hybrid() {
            new ECIESKEMGenerator();
            new MLKEMGenerator();
          }
        }
        """);
    List<String> messages = RuleTestHarness.run(rule, "org.bouncycastle.crypto.M4", """
        package org.bouncycastle.crypto;
        class M4 {
          static class RSAKEMGenerator {}
          Object m() {
            return new RSAKEMGenerator();
          }
        }
        """).findings().stream().map(Finding::message).toList();
    assertEquals(List.of(PqcGuidance.keyEstablishment(RequestType.KEM_CLASS, Family.RSA,
        List.of("RSAKEMGenerator"), true)), messages);
  }

  /** Bouncy Castle 1.87's KDF key agreements and IES ciphers, read with javap (#150). */
  @Test
  void reportsBouncyCastleAgreementAndIesNames() {
    RuleTestHarness.assertFixture(rule, "BCKA1", """
        import javax.crypto.Cipher;
        import javax.crypto.KeyAgreement;
        class BCKA1 {
          void m() throws Exception {
            KeyAgreement.getInstance("ECDHWITHSHA256KDF", "BC"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("XIESwithAES-CBC", "BC"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("IES", "BC"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("BIKE", "BC");
            KeyAgreement.getInstance("1.3.132.1.11.1", "BC"); // :: CK-PQC-KEY-EXCHANGE
            Cipher.getInstance("1.2.840.113549.1.1.1", "BC"); // :: CK-PQC-KEY-EXCHANGE
          }
          void hybrid() throws Exception {
            KeyAgreement.getInstance("X25519WITHSHA256CKDF", "BC");
            javax.crypto.KEM.getInstance("ML-KEM-768");
          }
        }
        """);
  }

}
