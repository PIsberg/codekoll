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
 * Apache SSHD 2.20.1 algorithms chosen by SSH wire name (#150), read with javap:
 * {@code BuiltinSignatures.parseSignatureList(String | String...)} and
 * {@code SshConfigFileReader.configureSignatures(manager, "...", lenient, ignoreUnsupported)}, which
 * parses with it, are signature lists; {@code fromFactoryName(name)} and {@code resolveFactory(name)}
 * on BuiltinDHFactories and BuiltinSignatures pick one factory, like the constant of that name. SSHD
 * resolves names ignoring case and splits lists on ',' without trimming. The stand-ins carry SSHD's
 * package, which the matcher requires.
 */
class PqcSshdWireNameTest {

  private static final String SOURCE = """
      package org.apache.sshd.common;
      import java.util.List;
      class T1 {
        enum BuiltinDHFactories {
          curve25519, mlkem768x25519;
          static BuiltinDHFactories fromFactoryName(String name) { return null; }
          static Object parseDHFactoriesList(String list) { return null; }
          static Object resolveFactory(String name) { return null; }
        }
        enum BuiltinSignatures {
          ed25519;
          static BuiltinSignatures fromFactoryName(String name) { return null; }
          static Object resolveFactory(String name) { return null; }
          static Object parseSignatureList(String list) { return null; }
          static Object parseSignatureList(String... names) { return null; }
          boolean isSupported() { return true; }
        }
        interface SignatureFactoriesManager {
          default void setSignatureFactoriesNameList(String names) {}
          default void setSignatureFactoriesNames(String... names) {}
        }
        static class SshClient implements SignatureFactoriesManager {
          List<Object> getKeyExchangeFactories() { return null; }
        }
        static final class SshConfigFileReader {
          static <M> M configureSignatures(M manager, String list, boolean lenient, boolean ignore) { return manager; }
        }
        void signatures(Object manager, String fromConfig) {
          BuiltinSignatures.parseSignatureList("ssh-ed25519,rsa-sha2-512"); // sig
          BuiltinSignatures.parseSignatureList("ecdsa-sha2-nistp256", "sk-ssh-ed25519@openssh.com"); // sig
          BuiltinSignatures.parseSignatureList("SSH-ED25519"); // sig
          BuiltinSignatures.parseSignatureList("ssh-ed25519,my-signature@example.com");
          BuiltinSignatures.parseSignatureList(" ssh-rsa");
          BuiltinSignatures.parseSignatureList(fromConfig);
          SshConfigFileReader.configureSignatures(manager, "rsa-sha2-256", true, true); // sig
          BuiltinSignatures.fromFactoryName("ssh-rsa"); // sig
          BuiltinSignatures.resolveFactory("ecdsa-sha2-nistp384-cert-v01@openssh.com"); // sig
          boolean supported = BuiltinSignatures.fromFactoryName("ssh-dss").isSupported();
          BuiltinSignatures.fromFactoryName(fromConfig);
          BuiltinSignatures.fromFactoryName("my-signature@example.com");
          BuiltinSignatures.fromFactoryName("ssh-ed448");
          BuiltinSignatures.parseSignatureList("ssh-rsa", "ssh-rsa,ssh-dss");
          boolean found = BuiltinSignatures.fromFactoryName("ssh-rsa") != null;
        }
        void managers(SshClient client, List<Object> factories) {
          client.setSignatureFactoriesNameList("ssh-ed25519,ecdsa-sha2-nistp256"); // sig
          client.setSignatureFactoriesNames("rsa-sha2-512", "ssh-ed25519"); // sig
          client.setSignatureFactoriesNames(" ssh-rsa");
          factories.remove(BuiltinSignatures.fromFactoryName("ssh-rsa"));
          List.of(BuiltinSignatures.fromFactoryName("ssh-rsa"), BuiltinSignatures.ed25519); // sig
        }
        void kex1() {
          BuiltinDHFactories.fromFactoryName("curve25519-sha256"); // kex
        }
        void kex2() {
          BuiltinDHFactories.resolveFactory("ecdh-sha2-nistp256"); // kex
        }
        void kex3() {
          BuiltinDHFactories.fromFactoryName("mlkem768x25519-sha256");
        }
        void kex4() {
          List.of(BuiltinDHFactories.fromFactoryName("mlkem768x25519-sha256"), BuiltinDHFactories.curve25519);
        }
        void kex5() {
          List.of(BuiltinDHFactories.fromFactoryName("curve25519-sha256"), BuiltinDHFactories.mlkem768x25519); // kex
        }
        void kex6() {
          Object postQuantum = BuiltinDHFactories.fromFactoryName("mlkem768x25519-sha256");
          BuiltinDHFactories.fromFactoryName("curve25519-sha256");
        }
        void kexJca() throws Exception {
          Object postQuantum = BuiltinDHFactories.fromFactoryName("mlkem768x25519-sha256");
          javax.crypto.KeyAgreement.getInstance("X25519"); // jca
        }
        void kexDefaults(SshClient client) {
          client.getKeyExchangeFactories();
          BuiltinDHFactories.fromFactoryName("curve25519-sha256");
        }
        void kexJschOnly() {
          BuiltinDHFactories.fromFactoryName("diffie-hellman-group14-sha256@ssh.com");
        }
        void kexJschOnlyList() {
          BuiltinDHFactories.parseDHFactoriesList("diffie-hellman-group14-sha256@ssh.com");
        }
        void kex7() {
          BuiltinDHFactories.fromFactoryName("my-kex@example.com");
          boolean supported = BuiltinDHFactories.fromFactoryName("ecdh-sha2-nistp384").equals(null);
        }
      }
      """;

  @Test
  void reportsFactoriesChosenByWireName() {
    assertTagged("org.apache.sshd.common.T1", SOURCE);
  }

  @Test
  void givesSshdAdvice() {
    List<String> signatures = messages(new PqcSignatureRule());
    assertTrue(signatures.get(0).startsWith("ssh-ed25519, rsa-sha2-512 SSH signatures")
        && signatures.get(0).contains("Apache SSHD 2.20.1 has no post-quantum signature"), signatures.get(0));
    List<String> kex = messages(new PqcKeyExchangeRule());
    assertTrue(kex.get(0).startsWith("curve25519-sha256 ") && kex.get(0).contains("SSHD"), kex.get(0));
    assertTrue(kex.get(2).startsWith("curve25519-sha256 is listed before the post-quantum"), kex.get(2));
  }

  /**
   * {@code BuiltinSignatures.fromString(s)} returns the constant whose {@code name()} equals {@code s}
   * ignoring case, and {@code valueOf(s)} (both enums) the one named exactly {@code s} (2.20.1, javap
   * -c). Both name a constant, not a wire name, so {@code fromString("ssh-rsa")} returns null.
   */
  @Test
  void reportsConstantsChosenByTheirJavaName() {
    assertTagged("org.apache.sshd.common.T2", """
        package org.apache.sshd.common;
        class T2 {
          enum BuiltinDHFactories {
            curve25519, mlkem768x25519;
          }
          enum BuiltinSignatures {
            rsa, ed25519;
            static BuiltinSignatures fromString(String s) { return null; }
          }
          void signatures(String fromConfig) {
            BuiltinSignatures.fromString("RSA"); // sig
            BuiltinSignatures.valueOf("ed25519"); // sig
            BuiltinSignatures.fromString("ssh-rsa");
            BuiltinSignatures.fromString(fromConfig);
            boolean known = BuiltinSignatures.fromString("rsa") != null;
          }
          void kex1() {
            BuiltinDHFactories.valueOf("curve25519"); // kex
          }
          void kex2() {
            BuiltinDHFactories.valueOf("mlkem768x25519");
          }
        }
        """);
  }

  /**
   * The {@code Collection<String>} overloads of {@code parseSignatureList}, {@code parseDHFactoriesList}
   * and {@code setSignatureFactoriesNames} resolve each element as one name, with no split on ','
   * (2.20.1, javap -c), given here as {@code List.of(...)} or {@code Arrays.asList(...)} of constants.
   */
  @Test
  void reportsConstantCollectionsOfNames() {
    assertTagged("org.apache.sshd.common.T3", """
        package org.apache.sshd.common;
        import java.util.Arrays;
        import java.util.Collection;
        import java.util.List;
        class T3 {
          enum BuiltinDHFactories {
            curve25519;
            static Object parseDHFactoriesList(String list) { return null; }
            static Object parseDHFactoriesList(Collection<String> names) { return null; }
          }
          enum BuiltinSignatures {
            ed25519;
            static Object parseSignatureList(String list) { return null; }
            static Object parseSignatureList(Collection<String> names) { return null; }
          }
          interface SignatureFactoriesManager {
            default void setSignatureFactoriesNames(String... names) {}
            default void setSignatureFactoriesNames(Collection<String> names) {}
          }
          void signatures(SignatureFactoriesManager manager, List<String> fromConfig, String name) {
            BuiltinSignatures.parseSignatureList(List.of("ssh-ed25519", "rsa-sha2-512")); // sig
            manager.setSignatureFactoriesNames(Arrays.asList("ecdsa-sha2-nistp256")); // sig
            BuiltinSignatures.parseSignatureList(List.of("ssh-ed25519,rsa-sha2-512"));
            BuiltinSignatures.parseSignatureList(List.of("ssh-ed25519", name));
            BuiltinSignatures.parseSignatureList(fromConfig);
          }
          void kex1() {
            BuiltinDHFactories.parseDHFactoriesList(List.of("curve25519-sha256", "mlkem768x25519-sha256")); // kex
          }
          void kex2() {
            BuiltinDHFactories.parseDHFactoriesList(List.of("mlkem768x25519-sha256", "curve25519-sha256"));
          }
        }
        """);
  }

  /**
   * An array of constants given to the {@code String...} overloads, which pass
   * {@code Arrays.asList(names)} to the Collection overload (2.20.1, javap -c): one name per element.
   */
  @Test
  void reportsConstantArraysOfNames() {
    assertTagged("org.apache.sshd.common.T4", """
        package org.apache.sshd.common;
        class T4 {
          enum BuiltinDHFactories {
            curve25519;
            static Object parseDHFactoriesList(String list) { return null; }
            static Object parseDHFactoriesList(String... names) { return null; }
          }
          enum BuiltinSignatures {
            ed25519;
            static Object parseSignatureList(String list) { return null; }
            static Object parseSignatureList(String... names) { return null; }
          }
          void signatures(String[] fromConfig, String name) {
            BuiltinSignatures.parseSignatureList(new String[] {"ssh-ed25519", "rsa-sha2-512"}); // sig
            BuiltinSignatures.parseSignatureList(new String[] {"ssh-ed25519,rsa-sha2-512"});
            BuiltinSignatures.parseSignatureList(new String[] {"ssh-ed25519", name});
            BuiltinSignatures.parseSignatureList(fromConfig);
          }
          void kex1() {
            BuiltinDHFactories.parseDHFactoriesList(new String[] {"curve25519-sha256"}); // kex
          }
        }
        """);
  }

  /**
   * The same methods called bare: statically imported, or inherited by a provider subclass
   * ({@code setAlgorithm("RSA")} in a constructor). javac resolves the bare name to the same method.
   */
  @Test
  void reportsBareCallsOfTheSameMethods() {
    assertTagged("org.apache.sshd.common.T5", """
        package org.apache.sshd.common;
        import static org.apache.sshd.common.T5.BuiltinDHFactories.parseDHFactoriesList;
        import static org.apache.sshd.common.T5.BuiltinSignatures.fromFactoryName;
        import static org.apache.sshd.common.T5.BuiltinSignatures.parseSignatureList;
        import static org.apache.sshd.common.T5.KeyUtils.generateKeyPair;
        class T5 {
          enum BuiltinDHFactories {
            curve25519;
            static Object parseDHFactoriesList(String list) { return null; }
          }
          enum BuiltinSignatures {
            ed25519;
            static Object parseSignatureList(String list) { return null; }
            static BuiltinSignatures fromFactoryName(String name) { return null; }
          }
          static final class KeyUtils {
            static Object generateKeyPair(String type, int size) { return null; }
          }
          abstract static class AbstractGeneratorHostKeyProvider {
            void setAlgorithm(String algorithm) {}
          }
          static class HostKeys extends AbstractGeneratorHostKeyProvider {
            HostKeys() {
              setAlgorithm("RSA"); // sig
            }
          }
          static class Unrelated {
            void setAlgorithm(String algorithm) {}
            void use() {
              setAlgorithm("RSA");
            }
          }
          void signatures() {
            parseSignatureList("ssh-ed25519,rsa-sha2-512"); // sig
            fromFactoryName("ssh-rsa"); // sig
            generateKeyPair("ssh-rsa", 3072); // sig
          }
          void kex() {
            parseDHFactoriesList("curve25519-sha256"); // kex
          }
        }
        """);
  }

  /**
   * A key decoder's {@code generateKeyPair(size)} (KeyEntryResolver's default, or the ECDSA override)
   * initializes the generator its {@code getKeyPairGenerator()} names: RSA, DSA, EC or EdDSA by
   * decoder class (2.20.1, javap -c). The security-key decoders throw instead.
   */
  @Test
  void reportsKeysGeneratedThroughADecoder() {
    assertTagged("org.apache.sshd.common.T6", """
        package org.apache.sshd.common;
        class T6 {
          interface KeyEntryResolver {
            default Object generateKeyPair(int size) { return null; }
          }
          static class RSAPublicKeyDecoder implements KeyEntryResolver {
            static final RSAPublicKeyDecoder INSTANCE = new RSAPublicKeyDecoder();
          }
          static class GenericEd25519PublicKeyDecoder implements KeyEntryResolver {}
          static final class Ed25519PublicKeyDecoder extends GenericEd25519PublicKeyDecoder {
            static final Ed25519PublicKeyDecoder INSTANCE = new Ed25519PublicKeyDecoder();
          }
          static class ECDSAPublicKeyEntryDecoder implements KeyEntryResolver {
            @Override
            public Object generateKeyPair(int size) { return null; }
          }
          static class SkED25519PublicKeyEntryDecoder implements KeyEntryResolver {
            @Override
            public Object generateKeyPair(int size) { throw new UnsupportedOperationException(); }
          }
          void keys(KeyEntryResolver any, int size) {
            RSAPublicKeyDecoder.INSTANCE.generateKeyPair(2048); // sig
            Ed25519PublicKeyDecoder.INSTANCE.generateKeyPair(256); // sig
            new ECDSAPublicKeyEntryDecoder().generateKeyPair(size); // sig
            new SkED25519PublicKeyEntryDecoder().generateKeyPair(256);
            any.generateKeyPair(size);
          }
        }
        """);
  }

  /** The same names outside SSHD's package are somebody else's; the JCA exchange stays reported. */
  @Test
  void ignoresTheSameNamesOutsideSshd() {
    String source = SOURCE.replace("package org.apache.sshd.common;", "package com.example.ssh;")
        .replaceAll(" // (sig|kex)", "");
    assertTagged("com.example.ssh.T1", source);
  }

  private static List<String> messages(Rule rule) {
    return RuleTestHarness.run(rule, "org.apache.sshd.common.T1", SOURCE).findings().stream()
        .map(Finding::message).toList();
  }

  private static void assertTagged(String className, String source) {
    assertEquals(tagged(source, "// sig"), lines(new PqcSignatureRule(), className, source), "signature");
    Set<Long> kex = tagged(source, "// kex");
    kex.addAll(tagged(source, "// jca"));
    assertEquals(kex, lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(Set.of(), lines(new PqcKeyMaterialRule(), className, source), "key material");
  }

  private static Set<Long> lines(Rule rule, String className, String source) {
    var result = RuleTestHarness.run(rule, className, source);
    assertTrue(result.skippedFiles().isEmpty(), result.skippedFiles()::toString);
    assertTrue(result.ruleFailures().isEmpty(), result.ruleFailures()::toString);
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
