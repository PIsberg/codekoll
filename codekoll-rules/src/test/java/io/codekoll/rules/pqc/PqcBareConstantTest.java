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
 * Library constants written without their owner (#150): statically imported, inherited from an
 * interface, or held in an effectively final local. They are resolved to the field they name, so
 * only a field of Tink's, SSHD's or Bouncy Castle OpenPGP's own constant types counts, of the JDK's
 * {@code NamedParameterSpec}, or of a type with a JOSE type's simple name used outside that type and
 * not as a case label. The stand-ins carry each library's package, which the matchers require.
 */
class PqcBareConstantTest {

  private static final String TINK = """
      package com.google.crypto.tink.signature;
      import static com.google.crypto.tink.signature.T1.PredefinedSignatureParameters.ECDSA_P256;
      import static com.google.crypto.tink.signature.T1.PredefinedSignatureParameters.ML_DSA_65;
      import static com.google.crypto.tink.signature.T1.PredefinedHybridParameters.*;
      import static com.google.crypto.tink.signature.T1.HpkeParameters.KemId.X_WING;
      class T1 {
        static class PredefinedSignatureParameters {
          static final Object ECDSA_P256 = null;
          static final Object ML_DSA_65 = null;
        }
        static class PredefinedHybridParameters {
          static final Object ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM = null;
        }
        static class HpkeParameters { static class KemId { static final Object X_WING = null; } }
        static final Object ED25519 = null;
        void xWingDoesNotMakeAJcaAgreementHybrid() throws Exception {
          Object kem = X_WING;
          javax.crypto.KeyAgreement.getInstance("X25519"); // kex
        }
        void m() {
          Object a = ECDSA_P256; // sig
          Object b = ML_DSA_65;
          Object c = ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM; // kex
          Object d = ED25519;
          String ECDSA_P384 = "a local, not Tink's";
          Object e = ECDSA_P384;
        }
      }
      """;

  private static final String SSHD = """
      package org.apache.sshd.common.kex;
      import static org.apache.sshd.common.kex.T2.BuiltinDHFactories.*;
      import static org.apache.sshd.common.kex.T2.BaseBuilder.DEFAULT_KEX_PREFERENCE;
      import java.util.Arrays;
      import java.util.List;
      class T2 {
        enum BuiltinDHFactories { dhg14, ecdhp256, curve25519, mlkem768x25519 }
        static class BaseBuilder { static final List<BuiltinDHFactories> DEFAULT_KEX_PREFERENCE = null; }
        void fromDefaults(List<BuiltinDHFactories> kex) {
          kex.addAll(DEFAULT_KEX_PREFERENCE);
          kex.add(dhg14);
        }
        String read() {
          return curve25519.name();
        }
        void dropped(List<BuiltinDHFactories> kex) {
          kex.remove(dhg14);
        }
        void classical() {
          Object a = dhg14; // kex
        }
        void postQuantumFirst() {
          Arrays.asList(mlkem768x25519, curve25519);
        }
        void postQuantumBehind() {
          Arrays.asList(curve25519, mlkem768x25519); // kex
        }
        boolean compared(BuiltinDHFactories f) {
          return f == ecdhp256;
        }
        String switched(BuiltinDHFactories f) {
          return switch (f) {
            case dhg14 -> "legacy";
            default -> "other";
          };
        }
      }
      """;

  private static final String OPENPGP = """
      package org.bouncycastle.openpgp.operator;
      import static org.bouncycastle.openpgp.operator.T3.PublicKeyAlgorithmTags.ECDH;
      import static org.bouncycastle.openpgp.operator.T3.PublicKeyAlgorithmTags.RSA_SIGN;
      class T3 {
        interface PublicKeyAlgorithmTags {
          int RSA_GENERAL = 1; int RSA_SIGN = 3; int ECDH = 18; int ECDSA = 19; int Ed25519 = 27;
          int MLKEM768_X25519 = 35;
        }
        static class JcaPGPContentSignerBuilder { JcaPGPContentSignerBuilder(int key, int hash) {} }
        static class BcPGPKeyPair { BcPGPKeyPair(int algorithm, Object pair, Object date) {} }
        static class Signer implements PublicKeyAlgorithmTags {
          Object inherited() {
            return new JcaPGPContentSignerBuilder(Ed25519, 8); // sig
          }
        }
        void m(int fromKey) {
          new JcaPGPContentSignerBuilder(RSA_SIGN, 8); // sig
          new BcPGPKeyPair(ECDH, null, null); // kex
          int algorithm = PublicKeyAlgorithmTags.ECDH;
          new BcPGPKeyPair(algorithm, null, null); // kex
          int imported = RSA_SIGN;
          new JcaPGPContentSignerBuilder(imported, 8); // sig
          int postQuantum = PublicKeyAlgorithmTags.MLKEM768_X25519;
          new BcPGPKeyPair(postQuantum, null, null);
          new BcPGPKeyPair(fromKey, null, null);
          int reassigned = PublicKeyAlgorithmTags.ECDH;
          reassigned = fromKey;
          new BcPGPKeyPair(reassigned, null, null);
          int bumped = PublicKeyAlgorithmTags.ECDH;
          bumped++;
          new BcPGPKeyPair(bumped, null, null);
          int lowered = PublicKeyAlgorithmTags.ECDSA;
          --lowered;
          new BcPGPKeyPair(lowered, null, null);
          for (int id = PublicKeyAlgorithmTags.RSA_GENERAL; id < 4; id++) {
            new BcPGPKeyPair(id, null, null);
          }
          int general = PublicKeyAlgorithmTags.RSA_GENERAL;
          new BcPGPKeyPair(general, null, null); // km
          int copy = algorithm;
          new BcPGPKeyPair(copy, null, null); // kex
        }
      }
      """;

  /**
   * The JDK's {@code NamedParameterSpec} fields and JOSE algorithm constants, statically imported. The
   * JDK field is resolved to {@code java.security.spec.NamedParameterSpec}; a JOSE constant to a field
   * whose owner has a JOSE type's simple name, as the qualified form is matched.
   */
  private static final String JDK_AND_JOSE = """
      package com.example.crypto;
      import static java.security.spec.NamedParameterSpec.ED448;
      import static java.security.spec.NamedParameterSpec.X25519;
      import static java.security.spec.NamedParameterSpec.X448;
      import static com.example.crypto.T4.JWEAlgorithm.RSA_OAEP_256;
      import static com.example.crypto.T4.JWSAlgorithm.ES256;
      import static com.example.crypto.T4.JWSAlgorithm.HS256;
      import static com.example.crypto.T4.JWSAlgorithm.ML_DSA_65;
      import static com.example.crypto.T4.Jwts.SIG.*;
      import static com.example.crypto.T4.SignatureAlgorithm.RS256;
      class T4 {
        static final class Jwts { static final class SIG { static final Object RS512 = null; } }
        enum SignatureAlgorithm {
          RS256, HS512;
          static final SignatureAlgorithm DEFAULT = RS256;
          boolean legacy() {
            return this == RS256;
          }
        }
        String label(SignatureAlgorithm algorithm) {
          return switch (algorithm) {
            case RS256 -> "rsa";
            default -> "other";
          };
        }
        static final class JWSAlgorithm {
          static final Object ES256 = null;
          static final Object HS256 = null;
          static final Object ML_DSA_65 = null;
        }
        static final class JWEAlgorithm { static final Object RSA_OAEP_256 = null; }
        static final class Holder {
          static final Object ES256 = null;
          static final Object X25519 = null;
          Object own() {
            return ES256 == null ? X25519 : null;
          }
        }
        void m() {
          Object a = X25519; // km
          Object b = ED448; // km
          Object c = ES256; // sig
          Object d = RSA_OAEP_256; // kex
          Object e = HS256;
          Object f = ML_DSA_65;
          Object h = RS512; // sig
          Object i = RS256; // sig
        }
        void shadowed() {
          String X448 = "a local, not the JDK's";
          Object g = X448;
        }
      }
      """;

  @Test
  void reportsStaticallyImportedTinkConstants() {
    assertTagged("com.google.crypto.tink.signature.T1", TINK);
  }

  @Test
  void reportsStaticallyImportedSshdConstantsAndJudgesTheirOrder() {
    assertTagged("org.apache.sshd.common.kex.T2", SSHD);
    List<String> messages = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.kex.T2", SSHD)
        .findings().stream().map(Finding::message).toList();
    assertTrue(messages.get(1).startsWith("curve25519 is listed before the post-quantum"), messages::toString);
  }

  private static final String SSHD_SIGNATURES = """
      package org.apache.sshd.common.signature;
      import static org.apache.sshd.common.signature.T4.BuiltinSignatures.*;
      import java.util.Arrays;
      class T4 {
        enum BuiltinSignatures { rsa, ed25519, nistp256 }
        Object list() {
          return Arrays.asList(rsa, BuiltinSignatures.ed25519, nistp256); // sig
        }
      }
      """;

  /** A static import of a same-named constant type outside the library's package is not the library. */
  private static final String OUTSIDE = """
      package com.example.ssh;
      import static com.example.ssh.T5.BuiltinDHFactories.dhg14;
      import static com.example.ssh.T5.PredefinedSignatureParameters.ECDSA_P256;
      class T5 {
        enum BuiltinDHFactories { dhg14 }
        static class PredefinedSignatureParameters { static final Object ECDSA_P256 = null; }
        Object[] m() {
          return new Object[] {dhg14, ECDSA_P256};
        }
      }
      """;

  @Test
  void reportsABareSshdSignatureListOnceAtItsFirstEntry() {
    assertTagged("org.apache.sshd.common.signature.T4", SSHD_SIGNATURES);
  }

  @Test
  void ignoresSameNamedConstantsOutsideTheLibraries() {
    assertTagged("com.example.ssh.T5", OUTSIDE);
  }

  /** A local changed by ++ or -- holds another id by the time it is used, as one assigned again does. */
  @Test
  void followsOpenPgpIdsThroughStaticImportsInheritanceAndLocals() {
    assertTagged("org.bouncycastle.openpgp.operator.T3", OPENPGP);
  }

  @Test
  void followsStaticallyImportedJdkAndJoseConstants() {
    assertTagged("com.example.crypto.T4", JDK_AND_JOSE);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(tagged(source, "// kex"), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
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
