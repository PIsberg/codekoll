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
 * JSch 2.28.9 (com.github.mwiede:jsch) picks key exchange by a comma-separated "kex" setting and
 * user keys by KeyPair type id, never by a JCA name (#150). An SSH client takes the first entry of
 * its list that the server supports, so a classical entry behind a post-quantum one is the fallback.
 * The stand-ins carry JSch's package, which the matcher requires.
 */
class PqcJschTest {

  private static final String FIXTURE = """
      package com.jcraft.jsch;
      import java.util.HashMap;
      import java.util.Hashtable;
      import java.util.Map;
      import java.util.Properties;
      class T1 {
        static final String LEGACY = "diffie-hellman-group1-sha1";
        static final String KEX = "kex";
        static class JSch { static void setConfig(String key, String value) {} }
        static class Session {
          void setConfig(String key, String value) {}
          String getConfig(String key) { return ""; }
        }
        static class KeyPair {
          static final int DSA = 1; static final int RSA = 2; static final int ECDSA = 3; static final int UNKNOWN = 4;
          static final int ED25519 = 5; static final int ED448 = 6;
          static KeyPair genKeyPair(JSch jsch, int type) { return null; }
          static KeyPair genKeyPair(JSch jsch, int type, int size) { return null; }
          int getKeyType() { return RSA; }
        }
        void m(JSch jsch, Session session, KeyPair existing) {
          JSch.setConfig("kex", "curve25519-sha256,ecdh-sha2-nistp256"); // kex
          session.setConfig("kex", "mlkem768x25519-sha256,curve25519-sha256");
          session.setConfig("kex", "curve25519-sha256,mlkem768x25519-sha256"); // kex
          session.setConfig("kex", "sntrup761x25519-sha512@openssh.com,ecdh-sha2-nistp256");
          session.setConfig("kex", session.getConfig("kex") + ",diffie-hellman-group14-sha1");
          session.setConfig("kex", LEGACY); // kex
          session.setConfig("server_host_key", "ssh-rsa"); // sig
          session.setConfig("StrictHostKeyChecking", "no");
          Properties config = new Properties();
          config.put("kex", "diffie-hellman-group14-sha256"); // kex
          config.setProperty("kex", "ecdh-sha2-nistp384,ext-info-c"); // kex
          Map<String, String> other = new HashMap<>();
          other.put("kex", "diffie-hellman-group1-sha1");
          KeyPair.genKeyPair(jsch, KeyPair.RSA, 3072); // sig
          KeyPair.genKeyPair(jsch, KeyPair.ED25519); // sig
          boolean rsa = existing.getKeyType() == KeyPair.RSA;
        }
        void more(JSch jsch, Session session) throws Exception {
          Hashtable<String, String> table = new Hashtable<>();
          table.put("kex", "curve448-sha512"); // kex
          Properties config = new Properties();
          config.put(KEX, "ecdh-sha2-nistp521"); // kex
          session.setConfig("kex", "mlkem768x25519-sha256,sntrup761x25519-sha512");
          session.setConfig("kex", "my-pq-kex,curve25519-sha256");
          session.setConfig("kex", "curve25519-sha256,kex-strict-c-v00@openssh.com"); // kex
          System.setProperty("jsch.kex", "curve25519-sha256"); // kex
          System.setProperty("kex", "curve25519-sha256");
          int type = KeyPair.RSA;
          KeyPair.genKeyPair(jsch, type);
          KeyPair.genKeyPair(jsch, KeyPair.UNKNOWN);
        }
        void postQuantumListBesideAJcaAgreement(Session session) throws Exception {
          session.setConfig("kex", "mlkem768x25519-sha256,curve25519-sha256");
          javax.crypto.KeyAgreement.getInstance("X25519"); // kex
        }
      }
      class DH25519MLKEM768 {
      }
      """;

  @Test
  void reportsClassicalKeyExchangeListsAndUserKeyTypes() {
    assertEquals(tagged("// kex"), lines(new PqcKeyExchangeRule()));
    assertEquals(tagged("// sig"), lines(new PqcSignatureRule()));
    assertEquals(Set.of(), lines(new PqcKeyMaterialRule()));
  }

  @Test
  void namesTheListOrderOrJschsDefault() {
    List<String> kex = messages(new PqcKeyExchangeRule());
    assertTrue(kex.get(0).startsWith("curve25519-sha256, ecdh-sha2-nistp256 ")
        && kex.get(0).contains("mlkem768x25519-sha256") && kex.get(0).contains("default"), kex.get(0));
    assertTrue(kex.get(1).startsWith("curve25519-sha256 is listed before the post-quantum"), kex.get(1));
    assertTrue(kex.get(0).contains("Bouncy Castle 1.84") && kex.get(1).contains("Bouncy Castle 1.84"), kex.get(1));
    List<String> sig = messages(new PqcSignatureRule());
    assertTrue(sig.get(0).startsWith("ssh-rsa SSH signatures") && sig.get(0).contains("JSch"), sig.get(0));
    assertTrue(sig.get(1).startsWith("RSA ") && sig.get(1).contains("JSch"), sig.get(1));
  }

  /**
   * Without DH25519MLKEM768 on the classpath the project's JSch predates ML-KEM key exchange, and
   * dropping the setting would leave a classical default: the advice says to upgrade first.
   */
  @Test
  void advisesAnUpgradeWhenTheJschOnTheClasspathHasNoMlKem() {
    String message = RuleTestHarness.run(new PqcKeyExchangeRule(), "com.jcraft.jsch.T4", """
        package com.jcraft.jsch;
        class T4 {
          static class Session { void setConfig(String key, String value) {} }
          void m(Session session) {
            session.setConfig("kex", "curve25519-sha256");
          }
        }
        """).findings().get(0).message();
    assertTrue(message.contains("upgrade") && !message.contains("drop the kex setting"), message);
  }

  /** The same names outside JSch's package are somebody else's; Properties keys stay matched. */
  @Test
  void ignoresJschNamesOutsideItsPackage() {
    String source = FIXTURE.replace("package com.jcraft.jsch;", "package com.example.ssh;")
        .replace("JSch.setConfig(\"kex\", \"curve25519-sha256,ecdh-sha2-nistp256\"); // kex",
            "JSch.setConfig(\"kex\", \"curve25519-sha256,ecdh-sha2-nistp256\");")
        .replace("curve25519-sha256,mlkem768x25519-sha256\"); // kex", "curve25519-sha256,mlkem768x25519-sha256\");")
        .replace("session.setConfig(\"kex\", LEGACY); // kex", "session.setConfig(\"kex\", LEGACY);")
        .replace("kex-strict-c-v00@openssh.com\"); // kex", "kex-strict-c-v00@openssh.com\");")
        .replaceAll(" // sig", "");
    Set<Long> expected = new TreeSet<>();
    String[] lines = source.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      if (lines[i].endsWith("// kex")) {
        expected.add(i + 1L);
      }
    }
    assertEquals(expected, lines(new PqcKeyExchangeRule(), "com.example.ssh.T1", source));
    assertEquals(Set.of(), lines(new PqcSignatureRule(), "com.example.ssh.T1", source));
  }

  private static Set<Long> lines(Rule rule) {
    return lines(rule, "com.jcraft.jsch.T1", FIXTURE);
  }

  private static Set<Long> lines(Rule rule, String className, String source) {
    var result = RuleTestHarness.run(rule, className, source);
    assertTrue(result.skippedFiles().isEmpty(), result.skippedFiles()::toString);
    return result.findings().stream()
        .map(Finding::line)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static List<String> messages(Rule rule) {
    return RuleTestHarness.run(rule, "com.jcraft.jsch.T1", FIXTURE).findings().stream()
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
