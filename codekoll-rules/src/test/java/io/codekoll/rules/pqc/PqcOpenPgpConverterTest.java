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
 * Bouncy Castle OpenPGP 1.87 methods that take a PublicKeyAlgorithmTags id (#150): the key
 * converters' {@code getPGPPublicKey(algorithm, ...)} and {@code getPGPPublicKey(version, algorithm,
 * ...)}, which wrap a key as the JcaPGPKeyPair constructor does, and
 * {@code OpenPGPImplementation.pgpContentSignerBuilder(keyAlgorithm, hashAlgorithm)}, a signer builder
 * (signatures read with javap). The stand-ins carry Bouncy Castle's package, which the matcher
 * requires.
 */
class PqcOpenPgpConverterTest {

  private static final String SOURCE = """
      package org.bouncycastle.openpgp.operator.jcajce;
      import java.security.KeyPair;
      import java.security.KeyPairGenerator;
      import java.security.PublicKey;
      import java.util.Date;
      class T1 {
        interface PublicKeyAlgorithmTags {
          int RSA_GENERAL = 1; int ECDH = 18; int ECDSA = 19; int Ed25519 = 27; int MLDSA65_Ed25519 = 30;
          int MLKEM768_X25519 = 35;
        }
        static class JcaPGPKeyConverter {
          Object getPGPPublicKey(int algorithm, PublicKey key, Date date) { return null; }
          Object getPGPPublicKey(int version, int algorithm, PublicKey key, Date date) { return null; }
        }
        static class BcPGPKeyConverter {
          Object getPGPPublicKey(int algorithm, Object parameters, Object key, Date date) { return null; }
          Object getPGPPublicKey(int version, int algorithm, Object parameters, Object key, Date date) {
            return null;
          }
        }
        abstract static class OpenPGPImplementation {
          abstract Object pgpContentSignerBuilder(int keyAlgorithm, int hashAlgorithm);
          abstract Object pgpContentSignerBuilderProvider(int hashAlgorithm);
        }
        void converters(JcaPGPKeyConverter converter, PublicKey key) throws Exception {
          converter.getPGPPublicKey(PublicKeyAlgorithmTags.ECDH, key, null); // kex
          converter.getPGPPublicKey(4, PublicKeyAlgorithmTags.Ed25519, key, null); // sig
          converter.getPGPPublicKey(PublicKeyAlgorithmTags.MLKEM768_X25519, key, null);
          converter.getPGPPublicKey(6, 35, key, null);
        }
        void bcConverter(BcPGPKeyConverter converter, Object key) throws Exception {
          converter.getPGPPublicKey(PublicKeyAlgorithmTags.ECDH, null, key, null); // kex
          converter.getPGPPublicKey(6, PublicKeyAlgorithmTags.ECDSA, null, key, null); // sig
        }
        void dualUse(JcaPGPKeyConverter converter, PublicKey key) throws Exception {
          converter.getPGPPublicKey(PublicKeyAlgorithmTags.RSA_GENERAL, key, null); // km
        }
        void wrapsAJcaKey(JcaPGPKeyConverter converter) throws Exception {
          KeyPair pair = KeyPairGenerator.getInstance("RSA").generateKeyPair(); // km
          converter.getPGPPublicKey(PublicKeyAlgorithmTags.RSA_GENERAL, pair.getPublic(), null);
        }
        void signers(OpenPGPImplementation implementation) {
          implementation.pgpContentSignerBuilder(PublicKeyAlgorithmTags.ECDSA, 8); // sig
          implementation.pgpContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, 8); // sig
          implementation.pgpContentSignerBuilder(PublicKeyAlgorithmTags.ECDH, 8);
          implementation.pgpContentSignerBuilder(PublicKeyAlgorithmTags.MLDSA65_Ed25519, 8);
          implementation.pgpContentSignerBuilderProvider(8);
        }
      }
      """;

  @Test
  void followsAlgorithmIdsIntoConvertersAndSignerBuilders() {
    assertTagged("org.bouncycastle.openpgp.operator.jcajce.T1", SOURCE);
  }

  @Test
  void givesTheOpenPgpAdvice() {
    for (Rule rule : List.of(new PqcKeyExchangeRule(), new PqcSignatureRule(), new PqcKeyMaterialRule())) {
      for (Finding finding : RuleTestHarness.run(rule, "org.bouncycastle.openpgp.operator.jcajce.T1", SOURCE)
          .findings()) {
        assertTrue(finding.message().contains("version 6") || finding.message().startsWith("RSA "),
            finding.message());
      }
    }
  }

  /**
   * The same ids written as integer literals (PublicKeyAlgorithmTags 1.87, javap -constants: 1 RSA_GENERAL,
   * 18 ECDH, 19 ECDSA, 22 EDDSA_LEGACY, 27 Ed25519, 35 MLKEM768_X25519). The algorithm is the last of the
   * leading int arguments, since a key version can come first ({@code (6, 27, pair, date)}); a signer
   * builder's is the first, before the hash. A version literal 3 is not RSA_SIGN.
   */
  @Test
  void readsIntegerLiteralIds() {
    assertTagged("org.bouncycastle.openpgp.operator.jcajce.T2", """
        package org.bouncycastle.openpgp.operator.jcajce;
        import java.security.KeyPair;
        import java.security.PublicKey;
        import java.util.Date;
        class T2 {
          static class JcaPGPKeyPair {
            JcaPGPKeyPair(int algorithm, KeyPair pair, Date date) {}
            JcaPGPKeyPair(int version, int algorithm, KeyPair pair, Date date) {}
          }
          static class JcaPGPKeyConverter {
            Object getPGPPublicKey(int algorithm, PublicKey key, Date date) { return null; }
            Object getPGPPublicKey(int version, int algorithm, PublicKey key, Date date) { return null; }
          }
          static class JcaPGPContentSignerBuilder {
            JcaPGPContentSignerBuilder(int keyAlgorithm, int hashAlgorithm) {}
          }
          void pairs(KeyPair pair, Date date) {
            new JcaPGPKeyPair(1, pair, date); // km
            new JcaPGPKeyPair(6, 27, pair, date); // sig
            new JcaPGPKeyPair(3, 35, pair, date);
          }
          void converters(JcaPGPKeyConverter converter, PublicKey key, int algorithm) throws Exception {
            converter.getPGPPublicKey(18, key, null); // kex
            converter.getPGPPublicKey(4, 19, key, null); // sig
            converter.getPGPPublicKey(99, key, null);
            converter.getPGPPublicKey(algorithm, key, null);
          }
          void signers() {
            new JcaPGPContentSignerBuilder(22, 8); // sig
            new JcaPGPContentSignerBuilder(30, 8);
          }
        }
        """);
  }

  /**
   * {@code provider.get(keyAlgorithm, hashAlgorithm)} picks the verifier of a signature algorithm, like a
   * signer builder (PGPContentVerifierBuilderProvider 1.87), and {@code new PublicKeyPacket(version?,
   * algorithm, date, key)} (and PublicSubkeyPacket, in org.bouncycastle.bcpg) builds a key of that
   * algorithm, like a key pair constructor.
   */
  @Test
  void followsIdsIntoVerifierProvidersAndKeyPackets() {
    assertTagged("org.bouncycastle.openpgp.operator.jcajce.T3", """
        package org.bouncycastle.openpgp.operator.jcajce;
        class T3 {
          interface PublicKeyAlgorithmTags { int RSA_GENERAL = 1; int ECDH = 18; int ECDSA = 19; }
          interface PGPContentVerifierBuilderProvider { Object get(int keyAlgorithm, int hashAlgorithm); }
          static class JcaPGPContentVerifierBuilderProvider implements PGPContentVerifierBuilderProvider {
            public Object get(int keyAlgorithm, int hashAlgorithm) { return null; }
          }
          static class Cache { Object get(int key, int other) { return null; } }
          void verifiers(JcaPGPContentVerifierBuilderProvider jca, PGPContentVerifierBuilderProvider any, Cache c) {
            jca.get(PublicKeyAlgorithmTags.RSA_GENERAL, 8); // sig
            any.get(19, 8); // sig
            jca.get(PublicKeyAlgorithmTags.ECDH, 8);
            c.get(PublicKeyAlgorithmTags.ECDSA, 8);
          }
        }
        """);
    assertTagged("org.bouncycastle.bcpg.T4", """
        package org.bouncycastle.bcpg;
        import java.util.Date;
        class T4 {
          interface PublicKeyAlgorithmTags { int RSA_GENERAL = 1; int ECDH = 18; int Ed25519 = 27; }
          static class PublicKeyPacket implements PublicKeyAlgorithmTags {
            static final int VERSION_4 = 4;
            PublicKeyPacket(int algorithm, Date time, Object key) {}
            PublicKeyPacket(int version, int algorithm, Date time, Object key) {}
          }
          static class PublicSubkeyPacket extends PublicKeyPacket {
            PublicSubkeyPacket(int version, int algorithm, Date time, Object key) {
              super(version, algorithm, time, key);
            }
          }
          void packets(Date time, Object key) {
            new PublicKeyPacket(PublicKeyAlgorithmTags.RSA_GENERAL, time, key); // km
            new PublicKeyPacket(PublicKeyPacket.VERSION_4, PublicKeyAlgorithmTags.Ed25519, time, key); // sig
            new PublicSubkeyPacket(4, 18, time, key); // kex
          }
        }
        """);
  }

  /**
   * A literal id held one step away: an effectively final local initialised with a literal, or a
   * constant of the project's own ({@code static final int}), in the algorithm position.
   */
  @Test
  void readsLiteralIdsThroughALocalOrAProjectConstant() {
    assertTagged("org.bouncycastle.openpgp.operator.jcajce.T5", """
        package org.bouncycastle.openpgp.operator.jcajce;
        import java.security.KeyPair;
        import java.util.Date;
        class T5 {
          static final int SIGNING = 19;
          static final int VERSION = 4;
          static int mutable = 18;
          static class JcaPGPKeyPair {
            JcaPGPKeyPair(int algorithm, KeyPair pair, Date date) {}
            JcaPGPKeyPair(int version, int algorithm, KeyPair pair, Date date) {}
          }
          void pairs(KeyPair pair, Date date) {
            int exchange = 18;
            new JcaPGPKeyPair(exchange, pair, date); // kex
            new JcaPGPKeyPair(VERSION, SIGNING, pair, date); // sig
            int changed = 18;
            changed = 35;
            new JcaPGPKeyPair(changed, pair, date);
            new JcaPGPKeyPair(mutable, pair, date);
          }
        }
        """);
  }

  /**
   * The same methods called bare: {@code getPGPPublicKey(...)} inside a JcaPGPKeyConverter subclass,
   * and a statically imported or inherited {@code get} of a verifier provider. javac resolves the bare
   * name to Bouncy Castle's method, so the owner check still applies.
   */
  @Test
  void readsBareCallsOfTheIdMethods() {
    assertTagged("org.bouncycastle.openpgp.operator.jcajce.T6", """
        package org.bouncycastle.openpgp.operator.jcajce;
        import java.security.PublicKey;
        import java.util.Date;
        class T6 {
          interface PublicKeyAlgorithmTags { int ECDH = 18; int ECDSA = 19; }
          static class JcaPGPKeyConverter {
            Object getPGPPublicKey(int algorithm, PublicKey key, Date date) { return null; }
          }
          static class MyConverter extends JcaPGPKeyConverter {
            Object wrap(PublicKey key) {
              return getPGPPublicKey(PublicKeyAlgorithmTags.ECDH, key, null); // kex
            }
          }
          static class JcaPGPContentVerifierBuilderProvider {
            Object get(int keyAlgorithm, int hashAlgorithm) { return null; }
          }
          static class MyProvider extends JcaPGPContentVerifierBuilderProvider {
            Object verifier() {
              return get(PublicKeyAlgorithmTags.ECDSA, 8); // sig
            }
          }
          static class Unrelated {
            Object getPGPPublicKey(int algorithm, PublicKey key, Date date) { return null; }
            Object use(PublicKey key) {
              return getPGPPublicKey(PublicKeyAlgorithmTags.ECDH, key, null);
            }
          }
        }
        """);
  }

  /**
   * The default callbacks (1.87, javap -c): {@code withPrimaryKey()} and {@code addSigningSubkey()}
   * generate Ed25519, {@code addEncryptionSubkey()} X25519, through KeyPairGeneratorCallback.Util and
   * PGPKeyPairGenerator's generatePrimaryKey / generateSigningSubkey / generateEncryptionSubkey. A
   * callback passed in chooses for itself and is not the default.
   */
  @Test
  void reportsTheDefaultKeyCallbacks() {
    assertTagged("org.bouncycastle.openpgp.api.T7", """
        package org.bouncycastle.openpgp.api;
        class T7 {
          interface KeyPairGeneratorCallback {
            final class Util {
              static KeyPairGeneratorCallback primaryKey() { return null; }
              static KeyPairGeneratorCallback encryptionKey() { return null; }
              static KeyPairGeneratorCallback signingKey() { return null; }
            }
          }
          abstract static class PGPKeyPairGenerator {
            Object generatePrimaryKey() { return null; }
            Object generateEncryptionSubkey() { return null; }
            Object generateSigningSubkey() { return null; }
          }
          static class OpenPGPKeyGenerator {
            WithPrimaryKey withPrimaryKey() { return null; }
            WithPrimaryKey withPrimaryKey(KeyPairGeneratorCallback callback) { return null; }
            class WithPrimaryKey {
              WithPrimaryKey addEncryptionSubkey() { return null; }
              WithPrimaryKey addEncryptionSubkey(KeyPairGeneratorCallback callback) { return null; }
              WithPrimaryKey addSigningSubkey() { return null; }
            }
          }
          void builder(OpenPGPKeyGenerator generator, KeyPairGeneratorCallback callback) {
            OpenPGPKeyGenerator.WithPrimaryKey key = generator.withPrimaryKey(); // sig
            key.addEncryptionSubkey(); // kex
            key.addSigningSubkey(); // sig
            generator.withPrimaryKey(callback);
            key.addEncryptionSubkey(callback);
          }
          void callbacks() {
            KeyPairGeneratorCallback.Util.primaryKey(); // sig
            KeyPairGeneratorCallback.Util.encryptionKey(); // kex
          }
          void generators(PGPKeyPairGenerator pairs) {
            pairs.generateEncryptionSubkey(); // kex
            pairs.generateSigningSubkey(); // sig
          }
        }
        """);
  }

  /** The same names outside Bouncy Castle are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideBouncyCastle() {
    String source = SOURCE.replace("package org.bouncycastle.openpgp.operator.jcajce;", "package com.example.pgp;")
        .replaceAll(" // (kex|sig|km)", "")
        .replace("generateKeyPair();", "generateKeyPair(); // km");
    assertTagged("com.example.pgp.T1", source);
  }

  /**
   * The ids stay Bouncy Castle's (org.bouncycastle.bcpg, where PublicKeyAlgorithmTags lives), but the
   * converter and the implementation are not in its openpgp packages: no OpenPGP site.
   */
  @Test
  void requiresTheMethodOwnerInBouncyCastleOpenPgp() {
    String source = SOURCE
        .replace("package org.bouncycastle.openpgp.operator.jcajce;", "package org.bouncycastle.bcpg;")
        .replaceAll(" // (kex|sig|km)", "")
        .replace("generateKeyPair();", "generateKeyPair(); // km");
    assertTagged("org.bouncycastle.bcpg.T1", source);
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
