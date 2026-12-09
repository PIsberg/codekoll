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
 * Bouncy Castle's static BLS12_381 scheme API (#162): the scheme classes have private constructors,
 * so their keys and signatures are made through static calls, which aggregation is reachable only
 * through. The stand-ins carry Bouncy Castle's package, which the matcher requires.
 */
class PqcBlsSchemeTest {

  private static final String SCHEMES = """
      package org.bouncycastle.crypto.bls;
      import static org.bouncycastle.crypto.bls.T1.BLS12_381BasicScheme.keyGen;
      import static org.bouncycastle.crypto.bls.T1.BLS12_381BasicScheme.verify;
      import static org.bouncycastle.crypto.bls.T1.BLS12_381ProofOfPossession.popProve;
      import java.math.BigInteger;
      class T1 {
        static final class BLS12_381BasicScheme {
          private BLS12_381BasicScheme() {}
          static final byte[] DST = null;
          static BigInteger keyGen(byte[] ikm, byte[] info) { return null; }
          static Object skToPk(BigInteger sk) { return null; }
          static boolean keyValidate(Object pk) { return true; }
          static Object sign(BigInteger sk, byte[] m) { return null; }
          static boolean verify(Object pk, byte[] m, Object s) { return true; }
          static boolean aggregateVerify(Object[] pks, byte[][] ms, Object s) { return true; }
        }
        static final class BLS12_381MessageAugmentation {
          static Object sign(BigInteger sk, byte[] m) { return null; }
          static boolean verify(Object pk, byte[] m, Object s) { return true; }
        }
        static final class BLS12_381ProofOfPossession {
          static Object sign(BigInteger sk, byte[] m) { return null; }
          static Object popProve(BigInteger sk) { return null; }
          static boolean popVerify(Object pk, Object proof) { return true; }
          static boolean fastAggregateVerify(Object[] pks, byte[] m, Object s) { return true; }
        }
        static final class BLS12_381Aggregation {
          static Object aggregate(Object[] signatures) { return null; }
        }
        static final class Helper {
          static Object sign(BigInteger sk, byte[] m) { return null; }
        }
        void m(byte[] ikm, byte[] msg) {
          BigInteger sk = BLS12_381BasicScheme.keyGen(ikm, null); // km
          Object pk = BLS12_381BasicScheme.skToPk(sk);
          boolean valid = BLS12_381BasicScheme.keyValidate(pk);
          Object s = BLS12_381BasicScheme.sign(sk, msg); // sig
          BLS12_381BasicScheme.verify(pk, msg, s); // sig
          BLS12_381BasicScheme.aggregateVerify(null, null, s); // sig
          BLS12_381MessageAugmentation.sign(sk, msg); // sig
          Object proof = popProve(sk); // sig
          BLS12_381ProofOfPossession.popVerify(pk, proof); // sig
          BLS12_381ProofOfPossession.fastAggregateVerify(null, msg, s); // sig
          T1.BLS12_381Aggregation.aggregate(new Object[] {s}); // sig
          byte[] dst = BLS12_381BasicScheme.DST;
          Helper.sign(sk, msg);
        }
        void bare(byte[] ikm, byte[] msg, Object pk, Object s) {
          BigInteger sk = keyGen(ikm, ikm); // km
          verify(pk, msg, s); // sig
          BLS12_381MessageAugmentation.verify(pk, msg, s); // sig
          BLS12_381ProofOfPossession.sign(sk, msg); // sig
        }
      }
      """;

  /**
   * BLS assembled from the pairing primitives (#167): a message hashed to G2 and, in the same method,
   * multiplied by a scalar (signing) or paired (verifying). A pairing or a G2 multiply without the
   * hash, as in a KZG commitment, and a hash alone, are not signatures and stay silent.
   */
  private static final String PRIMITIVES = """
      package org.bouncycastle.crypto.bls;
      import java.math.BigInteger;
      class T3 {
        static final class BLS12_381G2Point {
          BLS12_381G2Point multiply(BigInteger k) { return this; }
          BLS12_381G2Point constantTimeMultiply(BigInteger k) { return this; }
          BLS12_381G2Point add(BLS12_381G2Point p) { return this; }
        }
        static class BLS12_381G2HashToCurve {
          BLS12_381G2HashToCurve(byte[] dst) {}
          BLS12_381G2Point hashToCurve(byte[] m) { return null; }
        }
        static class BLS12_381Pairing {
          static Object pair(Object p, BLS12_381G2Point q) { return null; }
          static Object multiPair(Object[] p, BLS12_381G2Point[] q) { return null; }
        }
        static class Other {
          BLS12_381G2Point hashToCurve(byte[] m) { return null; }
        }
        BLS12_381G2Point sign(BigInteger sk, byte[] m, byte[] dst) {
          BLS12_381G2Point h = new BLS12_381G2HashToCurve(dst).hashToCurve(m); // sig
          return h.constantTimeMultiply(sk);
        }
        boolean verify(Object pk, byte[] m, BLS12_381G2Point s, Object g1) {
          BLS12_381G2HashToCurve hasher = new BLS12_381G2HashToCurve(m);
          return BLS12_381Pairing.pair(pk, hasher.hashToCurve(m)) == BLS12_381Pairing.pair(g1, s); // sig
        }
        BLS12_381G2Point hashOnly(byte[] m) {
          return new BLS12_381G2HashToCurve(m).hashToCurve(m).add(null);
        }
        Object commitment(Object g1, BLS12_381G2Point g2, BigInteger tau) {
          return BLS12_381Pairing.pair(g1, g2.multiply(tau));
        }
        BLS12_381G2Point otherHash(byte[] m, BigInteger k) {
          return new Other().hashToCurve(m).multiply(k);
        }
      }
      """;

  @Test
  void reportsBlsAssembledFromThePairingPrimitives() {
    assertTagged("org.bouncycastle.crypto.bls.T3", PRIMITIVES);
    for (Finding finding : RuleTestHarness.run(new PqcSignatureRule(), "org.bouncycastle.crypto.bls.T3", PRIMITIVES)
        .findings()) {
      assertTrue(finding.message().startsWith("BLS12_381") && finding.message().contains("aggregat"),
          finding.message());
    }
  }

  @Test
  void ignoresThePrimitivesOutsideBouncyCastle() {
    String source = PRIMITIVES.replace("package org.bouncycastle.crypto.bls;", "package com.example.bls;")
        .replace(" // sig", "");
    assertTagged("com.example.bls.T3", source);
  }

  @Test
  void reportsTheStaticSchemeCalls() {
    assertTagged("org.bouncycastle.crypto.bls.T1", SCHEMES);
  }

  @Test
  void givesTheBlsAdviceAtEachCall() {
    for (Finding finding : RuleTestHarness.run(new PqcSignatureRule(), "org.bouncycastle.crypto.bls.T1", SCHEMES)
        .findings()) {
      assertTrue(finding.message().startsWith("BLS12_381") && finding.message().contains("aggregat")
          && finding.message().contains("96 bytes"), finding.message());
    }
    List<Finding> keys = RuleTestHarness.run(new PqcKeyMaterialRule(), "org.bouncycastle.crypto.bls.T1", SCHEMES)
        .findings();
    assertEquals(2, keys.size(), keys::toString);
    assertTrue(keys.get(0).message().startsWith("BLS12_381BasicScheme keys")
        && keys.get(0).message().contains("aggregat"), keys.get(0).message());
  }

  /** The same class and method names outside Bouncy Castle are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideBouncyCastle() {
    String source = SCHEMES.replace("package org.bouncycastle.crypto.bls;", "package com.example.bls;")
        .replace("org.bouncycastle.crypto.bls.T1.", "com.example.bls.T1.")
        .replaceAll(" // (sig|km)", "");
    assertTagged("com.example.bls.T1", source);
  }

  /**
   * The constructor matcher compares simple names first, then requires a Bouncy Castle or Nimbus package, so a
   * project class named like a scheme class must not become a Bouncy Castle signer there: the scheme
   * classes are never constructed. The project's own RSAEngine is not the library's, so it is silent too (#73).
   */
  @Test
  void doesNotTreatAConstructedSchemeNameAsASigner() {
    String source = """
        package com.example.bls;
        class T2 {
          static class BLS12_381Aggregation { BLS12_381Aggregation(Object engine) {} }
          static class BLS12_381BasicScheme { }
          static class RSAEngine { }
          void m() {
            new BLS12_381Aggregation(new RSAEngine());
            new BLS12_381BasicScheme();
          }
        }
        """;
    assertEquals(Set.of(), lines(new PqcSignatureRule(), "com.example.bls.T2", source), "signature");
    assertEquals(Set.of(), lines(new PqcKeyExchangeRule(), "com.example.bls.T2", source), "key exchange");
    assertEquals(Set.of(), lines(new PqcKeyMaterialRule(), "com.example.bls.T2", source), "key material");
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(Set.of(), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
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
