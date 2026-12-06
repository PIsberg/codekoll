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
 * JSch 2.28.9 signature algorithm lists (#150): the "server_host_key" and "PubkeyAcceptedAlgorithms"
 * settings (with the older "PubkeyAcceptedKeyTypes", and the jsch.server_host_key and
 * jsch.client_pubkey system properties) take SSH wire names, every one classical (read with javap).
 * One finding per setting, naming its entries. The stand-ins carry JSch's package, which the
 * setConfig matcher requires.
 */
class PqcJschSignatureListTest {

  private static final String SOURCE = """
      package com.jcraft.jsch;
      import java.security.Security;
      import java.util.Hashtable;
      import java.util.Properties;
      class T1 {
        static class JSch { static void setConfig(String key, String value) {} }
        static class Session { void setConfig(String key, String value) {} }
        static final String HOST_KEY = "server_host_key";
        void m(Session session, Properties config, String fromConfig) {
          JSch.setConfig("server_host_key", "ssh-ed25519,ecdsa-sha2-nistp256"); // sig
          session.setConfig("PubkeyAcceptedAlgorithms", "rsa-sha2-512,rsa-sha2-256"); // sig
          session.setConfig("PubkeyAcceptedKeyTypes", "ssh-ed25519-cert-v01@openssh.com"); // sig
          session.setConfig(HOST_KEY, "ssh-dss"); // sig
          config.put("server_host_key", "ecdsa-sha2-nistp521"); // any
          System.setProperty("jsch.server_host_key", "ssh-rsa"); // any
          System.setProperty("jsch.client_pubkey", "ssh-ed448"); // any
          session.setConfig("server_host_key", "ssh-ed25519,my-signature@example.com");
          session.setConfig("server_host_key", "SSH-ED25519");
          session.setConfig("server_host_key", fromConfig);
          session.setConfig("PubkeyAcceptedAlgorithms", "sk-ssh-ed25519@openssh.com");
          session.setConfig("prefer_known_host_key_types", "yes");
          Security.setProperty("jsch.server_host_key", "ssh-rsa");
          session.setConfig("ca_signature_algorithms", "rsa-sha2-512"); // sig
          System.setProperty("jsch.ca_signature_algorithms", "ssh-ed25519"); // any
          new Hashtable<String, String>().put("PubkeyAcceptedAlgorithms", "ssh-ed25519"); // any
          config.setProperty("server_host_key", "ssh-rsa"); // any
          config.put(fromConfig, "ssh-rsa");
          session.setConfig(fromConfig, "ssh-rsa");
        }
        void untrimmed(Session session) {
          session.setConfig("server_host_key", "ssh-ed25519, ssh-rsa"); // sig
          session.setConfig("server_host_key", " ssh-rsa");
        }
      }
      """;

  @Test
  void reportsClassicalSignatureLists() {
    assertTagged("com.jcraft.jsch.T1", SOURCE, "// sig", "// any");
  }

  @Test
  void namesEveryEntryAndSaysThereIsNoReplacementYet() {
    List<String> messages = RuleTestHarness.run(new PqcSignatureRule(), "com.jcraft.jsch.T1", SOURCE).findings()
        .stream().map(Finding::message).toList();
    assertTrue(messages.get(0).startsWith("ssh-ed25519, ecdsa-sha2-nistp256 SSH signatures")
        && messages.get(0).contains("JSch 2.28.9 has no post-quantum signature"), messages.get(0));
  }

  /** JSch splits on ',' without trimming, so " ssh-rsa" names no algorithm it negotiates. */
  @Test
  void skipsEntriesJschCannotMatch() {
    List<String> messages = RuleTestHarness.run(new PqcSignatureRule(), "com.jcraft.jsch.T1", SOURCE).findings()
        .stream().map(Finding::message).filter(message -> message.contains("ssh-ed25519 SSH signatures"))
        .toList();
    assertTrue(messages.stream().noneMatch(message -> message.contains("ssh-rsa")), messages::toString);
  }

  /** setConfig outside JSch is somebody else's; a Properties entry or a system property has no owner. */
  @Test
  void ignoresSetConfigOutsideJsch() {
    String source = SOURCE.replace("package com.jcraft.jsch;", "package com.example.ssh;").replace(" // sig", "");
    assertTagged("com.example.ssh.T1", source, "// any");
  }

  private static void assertTagged(String className, String source, String... tags) {
    Set<Long> expected = new TreeSet<>();
    for (String tag : tags) {
      expected.addAll(tagged(source, tag));
    }
    assertEquals(expected, lines(new PqcSignatureRule(), className, source), "signature");
    assertEquals(Set.of(), lines(new PqcKeyExchangeRule(), className, source), "key exchange");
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
