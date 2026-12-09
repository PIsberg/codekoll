package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.api.Finding;
import io.codekoll.engine.testing.RuleTestHarness;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Apache SSHD's KexAlgorithms property (#150). SSHD 2.20.1 (javap -c):
 * {@code SshConfigFileReader.getKexFactories(resolver)}, which
 * {@code configureKeyExchanges(manager, resolver, ...)} uses, reads
 * {@code resolver.getString("KexAlgorithms")} ({@code ConfigFileReaderSupport.KEX_ALGORITHMS_CONFIG_PROP})
 * and parses it with {@code parseDHFactoriesList}. A constant list set with
 * {@code PropertyResolverUtils.updateProperty(target, "KexAlgorithms", "...")} is that list. The
 * stand-ins carry SSHD's package, which the matcher requires.
 */
class PqcSshdKexPropertyTest {

  private static final String SOURCE = """
      package org.apache.sshd.common;
      import java.util.Map;
      class T1 {
        interface PropertyResolver {}
        static final class PropertyResolverUtils {
          static Object updateProperty(PropertyResolver r, String name, Object value) { return null; }
          static Object updateProperty(Map<String, Object> m, String name, Object value) { return null; }
          static Object updateProperty(PropertyResolver r, String name, int value) { return null; }
        }
        static final class Other {
          static Object updateProperty(PropertyResolver r, String name, Object value) { return null; }
        }
        static final String KEX_ALGORITHMS_CONFIG_PROP = "KexAlgorithms";
        void classical(PropertyResolver r) {
          PropertyResolverUtils.updateProperty(r, "KexAlgorithms", "ecdh-sha2-nistp256,curve25519-sha256"); // kex
        }
        void ordered(Map<String, Object> m) {
          PropertyResolverUtils.updateProperty(m, KEX_ALGORITHMS_CONFIG_PROP, // kex
              "curve25519-sha256,mlkem768x25519-sha256");
        }
        void postQuantumFirst(PropertyResolver r) {
          PropertyResolverUtils.updateProperty(r, "KexAlgorithms", "mlkem768x25519-sha256,curve25519-sha256");
        }
        void otherKey(PropertyResolver r) {
          PropertyResolverUtils.updateProperty(r, "Ciphers", "curve25519-sha256");
        }
        void fromConfig(PropertyResolver r, String kex) {
          PropertyResolverUtils.updateProperty(r, "KexAlgorithms", kex);
        }
        void otherOwner(PropertyResolver r) {
          Other.updateProperty(r, "KexAlgorithms", "curve25519-sha256");
        }
      }
      """;

  @Test
  void reportsAConstantKexAlgorithmsProperty() {
    assertEquals(tagged(SOURCE), lines("org.apache.sshd.common.T1", SOURCE));
  }

  @Test
  void givesSshdAdviceNamingTheProperty() {
    List<String> messages = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    String classical = messages.get(0);
    assertTrue(classical.startsWith("ecdh-sha2-nistp256, curve25519-sha256 SSH key exchange")
        && classical.contains("KexAlgorithms") && !classical.contains("JSch"), classical);
    assertTrue(messages.get(1).startsWith("curve25519-sha256 is listed before"), messages.get(1));
  }

  @Test
  void ignoresTheSameCallOutsideSshd() {
    String source = SOURCE.replace("package org.apache.sshd.common;", "package com.example.ssh;")
        .replace(" // kex", "");
    assertEquals(Set.of(), lines("com.example.ssh.T1", source));
  }

  private static Set<Long> lines(String className, String source) {
    var result = RuleTestHarness.run(new PqcKeyExchangeRule(), className, source);
    assertTrue(result.skippedFiles().isEmpty(), result.skippedFiles()::toString);
    return result.findings().stream().map(Finding::line).collect(Collectors.toCollection(TreeSet::new));
  }

  private static Set<Long> tagged(String source) {
    Set<Long> lines = new TreeSet<>();
    String[] text = source.split("\n", -1);
    for (int i = 0; i < text.length; i++) {
      if (text[i].endsWith("// kex")) {
        lines.add(i + 1L);
      }
    }
    return lines;
  }
}
