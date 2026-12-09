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
 * Apache SSHD key exchange lists built with {@code add()} (#150): the client's first entry the
 * server also supports wins, so a classical entry added before the post-quantum one is chosen
 * first, as in {@code List.of(...)}. The method names a post-quantum constant, which used to make
 * the classical one silent as its hybrid partner. Judged only when every entry of the list is in
 * view: a local started empty, filled by single-argument {@code add} calls of constants, and only
 * handed to a setter. The stand-ins carry SSHD's package, which the matcher requires.
 */
class PqcSshdAddOrderTest {

  private static final String SOURCE = """
      package org.apache.sshd.common.kex;
      import java.util.ArrayList;
      import java.util.LinkedList;
      import java.util.List;
      import java.util.function.Function;
      class T1 {
        enum BuiltinDHFactories { dhg14, ecdhp256, curve25519, mlkem768x25519 }
        static final Function<Object, Object> DH2KEX = f -> f;
        static class Client {
          void setKeyExchangeFactories(List<Object> factories) {}
          List<Object> getKeyExchangeFactories() { return null; }
        }
        void classicalFirst(Client client) {
          List<Object> kex = new ArrayList<>();
          kex.add(BuiltinDHFactories.curve25519); // kex
          kex.add(BuiltinDHFactories.mlkem768x25519);
          client.setKeyExchangeFactories(kex);
        }
        void transformed(Client client) {
          List<Object> kex = new LinkedList<>();
          kex.add(DH2KEX.apply(BuiltinDHFactories.ecdhp256)); // kex
          kex.add(DH2KEX.apply(BuiltinDHFactories.dhg14));
          kex.add(DH2KEX.apply(BuiltinDHFactories.mlkem768x25519));
          client.setKeyExchangeFactories(kex);
        }
        void postQuantumFirst(Client client) {
          List<Object> kex = new ArrayList<>(4);
          kex.add(BuiltinDHFactories.mlkem768x25519);
          kex.add(BuiltinDHFactories.curve25519);
          client.setKeyExchangeFactories(kex);
        }
        void classicalOnly(Client client) {
          List<Object> kex = new ArrayList<>();
          kex.add(BuiltinDHFactories.curve25519); // kex
          kex.add(BuiltinDHFactories.ecdhp256);
          client.setKeyExchangeFactories(kex);
        }
        void parameter(List<Object> kex) {
          kex.add(BuiltinDHFactories.curve25519);
          kex.add(BuiltinDHFactories.mlkem768x25519);
        }
        void startsFromTheDefaults(Client client) {
          List<Object> kex = new ArrayList<>();
          kex.addAll(client.getKeyExchangeFactories());
          kex.add(BuiltinDHFactories.curve25519);
          kex.add(BuiltinDHFactories.mlkem768x25519);
        }
        void inserted(Client client) {
          List<Object> kex = new ArrayList<>();
          kex.add(BuiltinDHFactories.curve25519);
          kex.add(0, BuiltinDHFactories.mlkem768x25519);
          client.setKeyExchangeFactories(kex);
        }
        void unknownEntry(Client client, Object custom) {
          List<Object> kex = new ArrayList<>();
          kex.add(custom);
          kex.add(BuiltinDHFactories.curve25519);
          kex.add(BuiltinDHFactories.mlkem768x25519);
          client.setKeyExchangeFactories(kex);
        }
      }
      """;

  @Test
  void reportsAClassicalEntryAddedBeforeThePostQuantumOne() {
    assertEquals(tagged(SOURCE), lines(SOURCE));
  }

  @Test
  void theAdviceNamesTheEntriesAhead() {
    List<String> messages = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.kex.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(messages.get(0).startsWith("curve25519 is listed before") && messages.get(0).contains("mlkem768x25519"),
        messages.get(0));
    assertTrue(messages.get(1).startsWith("ecdhp256, dhg14 is listed before")
        || messages.get(1).startsWith("ecdhp256, dhg14 are listed before"), messages.get(1));
  }

  private static Set<Long> lines(String source) {
    var result = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.kex.T1", source);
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
