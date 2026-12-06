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
 * Apache SSHD key exchange lists parsed from SSH wire names (#150):
 * {@code BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256,...")} keeps the written order,
 * and the client's first entry the server also supports wins, so the list is judged like a JSch
 * "kex" setting, with SSHD's advice. The stand-ins carry SSHD's package, which the matcher requires.
 */
class PqcSshdKexListTest {

  private static final String LISTS = """
      package org.apache.sshd.common.kex;
      class T1 {
        enum BuiltinDHFactories {
          curve25519, mlkem768x25519;
          static Object parseDHFactoriesList(String list) { return null; }
          static Object parseDHFactoriesList(String... names) { return null; }
        }
        static final class Other { static Object parseDHFactoriesList(String list) { return null; } }
        static class Client { java.util.List<Object> getKeyExchangeFactories() { return null; } }
        static final String KEX = "ecdh-sha2-nistp256,curve25519-sha256";
        void list1(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256, ecdh-sha2-nistp256"); // kex
        }
        void list2(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("mlkem768x25519-sha256,curve25519-sha256");
        }
        void list3(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256,sntrup761x25519-sha512@openssh.com"); // kex
        }
        void list4(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList(KEX); // kex
        }
        void list5(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("diffie-hellman-group14-sha256", "mlkem768x25519-sha256"); // kex
        }
        void list6(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("mlkem768x25519-sha256", "ecdh-sha2-nistp521");
        }
        void list7(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("my-kex@example.com,curve25519-sha256");
        }
        void list8(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("ecdh-sha2-nistp256", fromConfig);
        }
        void list9(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList(fromConfig);
        }
        void list10(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("CURVE25519-SHA256"); // kex
        }
        void list11(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256,,"); // kex
        }
        void list12(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList(" mlkem768x25519-sha256,curve25519-sha256"); // kex
        }
        void list13(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256,ecdh-sha2-nistp256", "mlkem768x25519-sha256");
        }
        void list14(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("ext-info-c,mlkem768x25519-sha256,curve25519-sha256");
        }
        void list15(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("mlkem768nistp256-sha256,ecdh-sha2-nistp256");
        }
        void list16(String fromConfig) {
          BuiltinDHFactories.parseDHFactoriesList("mlkem1024nistp384-sha384,ecdh-sha2-nistp384");
        }
        void list17(String fromConfig) {
          String local = "ecdh-sha2-nistp521";
          BuiltinDHFactories.parseDHFactoriesList(local); // kex
          Other.parseDHFactoriesList("curve25519-sha256");
        }
        void fromDefaults(java.util.List<Object> kex, Client client) {
          kex.addAll(client.getKeyExchangeFactories());
          BuiltinDHFactories.parseDHFactoriesList("diffie-hellman-group14-sha1");
        }
        void besidePostQuantumConstant() {
          Object postQuantum = BuiltinDHFactories.mlkem768x25519;
          BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256");
        }
        void constantBesidePostQuantumList() {
          BuiltinDHFactories.parseDHFactoriesList("mlkem768x25519-sha256");
          Object classical = BuiltinDHFactories.curve25519;
        }
        void notAJcaHybridPartner() throws Exception {
          BuiltinDHFactories.parseDHFactoriesList("mlkem768x25519-sha256");
          javax.crypto.KeyAgreement.getInstance("X25519"); // jca
        }
      }
      """;

  /**
   * {@code SshConfigFileReader.configureKeyExchanges(manager, "...", lenient, transformer, ignore)}
   * parses its second argument with parseDHFactoriesList and sets the result on the manager: the same
   * list. The overload taking a PropertyResolver, and an empty string, configure nothing here.
   */
  private static final String CONFIG = """
      package org.apache.sshd.common.config;
      import java.util.function.Function;
      class T2 {
        static final class SshConfigFileReader {
          static <M> M configureKeyExchanges(M manager, String kex, boolean lenient, Function<Object, Object> xform,
              boolean ignoreUnsupported) { return manager; }
          static <M> M configureKeyExchanges(M manager, Object resolver, boolean lenient,
              Function<Object, Object> xform, boolean ignoreUnsupported) { return manager; }
        }
        static final class Other {
          static <M> M configureKeyExchanges(M manager, String kex, boolean lenient, Function<Object, Object> xform,
              boolean ignoreUnsupported) { return manager; }
        }
        void classical(Object client) {
          SshConfigFileReader.configureKeyExchanges(client, "ecdh-sha2-nistp256,curve25519-sha256", true, // kex
              x -> x, true);
        }
        void ordered(Object client) {
          SshConfigFileReader.configureKeyExchanges(client, "curve25519-sha256,mlkem768x25519-sha256", true, // kex
              x -> x, true);
        }
        void postQuantumFirst(Object client) {
          SshConfigFileReader.configureKeyExchanges(client, "mlkem768x25519-sha256,curve25519-sha256", true,
              x -> x, true);
        }
        void empty(Object client) {
          SshConfigFileReader.configureKeyExchanges(client, "", true, x -> x, true);
        }
        void fromResolver(Object client, Object resolver) {
          SshConfigFileReader.configureKeyExchanges(client, resolver, true, x -> x, true);
        }
        void other(Object client) {
          Other.configureKeyExchanges(client, "curve25519-sha256", true, x -> x, true);
        }
        static final String KEX = "diffie-hellman-group14-sha256";
        void constantField(Object client) {
          SshConfigFileReader.configureKeyExchanges(client, KEX, true, x -> x, true); // kex
        }
        void parameter(Object client, String kex) {
          SshConfigFileReader.configureKeyExchanges(client, kex, true, x -> x, true);
        }
        void replacesTheDefaults(Client client) {
          SshConfigFileReader.configureKeyExchanges(client, "ecdh-sha2-nistp384", true, x -> x, true); // kex
          System.out.println(client.getKeyExchangeFactories());
        }
        void besidePostQuantumConstant(Object client) {
          Object postQuantum = BuiltinDHFactories.mlkem768x25519;
          SshConfigFileReader.configureKeyExchanges(client, "ecdh-sha2-nistp384", true, x -> x, true);
        }
        enum BuiltinDHFactories { mlkem768x25519 }
        static class Client { java.util.List<Object> getKeyExchangeFactories() { return null; } }
      }
      """;

  @Test
  void reportsAListGivenToConfigureKeyExchanges() {
    assertTagged("org.apache.sshd.common.config.T2", CONFIG);
    List<String> messages = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.config.T2", CONFIG)
        .findings().stream().map(Finding::message).toList();
    // The call replaces the manager's list: its advice speaks to its own arguments.
    String classical = messages.get(0);
    assertTrue(classical.startsWith("ecdh-sha2-nistp256, curve25519-sha256 SSH key exchange")
        && classical.contains("Apache SSHD") && classical.contains("remove the configureKeyExchanges call")
        && classical.contains("ignoreUnsupported"), classical);
    String order = messages.get(1);
    assertTrue(order.startsWith("curve25519-sha256 is listed before") && order.contains("through Bouncy Castle")
        && order.contains("ignoreUnsupported") && !order.contains("JSch"), order);
    String outside = CONFIG.replace("package org.apache.sshd.common.config;", "package com.example.ssh;")
        .replace(" // kex", "");
    assertTagged("com.example.ssh.T2", outside);
  }

  @Test
  void reportsClassicalAndMisorderedLists() {
    assertTagged("org.apache.sshd.common.kex.T1", LISTS);
  }

  @Test
  void givesSshdAdviceNotJschAdvice() {
    List<String> messages = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.kex.T1", LISTS)
        .findings().stream().map(Finding::message).toList();
    assertEquals(kexLines(LISTS).size(), messages.size(), messages::toString);
    String classical = messages.get(0);
    // SSHD splits on ',' without trimming: " ecdh-sha2-nistp256" names no factory and is dropped.
    assertTrue(classical.startsWith("curve25519-sha256 SSH key exchange")
        && classical.contains("mlkem768x25519-sha256") && classical.contains("1.84 or later for ML-KEM")
        && !classical.contains("JSch"), classical);
    String order = messages.get(1);
    assertTrue(order.startsWith("curve25519-sha256 is listed before the post-quantum key exchange "
        + "sntrup761x25519-sha512@openssh.com")
        && order.contains("runs mlkem768x25519-sha256 and sntrup761x25519-sha512 through Bouncy Castle")
        && !order.contains("JSch"), order);
  }

  /** The same names outside SSHD are somebody else's. */
  @Test
  void ignoresTheSameNamesOutsideSshd() {
    String source = LISTS.replace("package org.apache.sshd.common.kex;", "package com.example.ssh;")
        .replace(" // kex", "");
    assertTagged("com.example.ssh.T1", source);
  }

  private static void assertTagged(String className, String source) {
    assertEquals(kexLines(source), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
    assertEquals(Set.of(), lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(Set.of(), lines(new PqcKeyMaterialRule(), className, source), "key material");
  }

  /** SSHD findings, and the JCA agreement a post-quantum SSHD list does not make hybrid. */
  private static Set<Long> kexLines(String source) {
    Set<Long> lines = tagged(source, "// kex");
    lines.addAll(tagged(source, "// jca"));
    return lines;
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
