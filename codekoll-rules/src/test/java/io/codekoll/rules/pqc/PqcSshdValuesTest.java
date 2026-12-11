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
 * Apache SSHD's {@code BuiltinDHFactories.VALUES} handed on as a list (#150). In 2.20.1 (javap -c) it
 * is {@code Collections.unmodifiableSet(EnumSet.allOf(...))}, which iterates in declaration order:
 * dhg1 (diffie-hellman-group1-sha1) first, the post-quantum mlkem768x25519 only after 15 classical
 * entries. Given to {@code NamedFactory.setUpTransformedFactories(false, VALUES, DH2KEX)} or copied
 * into a list, the client's first entry the server also supports wins, so the classical ones do.
 * Iterating or querying it chooses nothing. The stand-in carries SSHD's package, which the matcher
 * requires.
 */
class PqcSshdValuesTest {

  private static final String SOURCE = """
      package org.apache.sshd.common.kex;
      import java.util.ArrayList;
      import java.util.Arrays;
      import java.util.Collection;
      import java.util.EnumSet;
      import java.util.List;
      import java.util.Set;
      import java.util.function.Function;
      class T1 {
        enum BuiltinDHFactories {
          dhg1, dhg14, ecdhp256, curve25519, mlkem768x25519, sntrup761x25519;
          static final Set<BuiltinDHFactories> VALUES = EnumSet.allOf(BuiltinDHFactories.class);
        }
        interface NamedFactory {
          static <T, R> List<R> setUpTransformedFactories(boolean ignore, Collection<? extends T> preferred,
              Function<? super T, ? extends R> xform) { return null; }
        }
        static final class Other {
          static final Set<Object> VALUES = Set.of();
          enum Kind { dhg1, mlkem768x25519 }
        }
        void transformed() {
          NamedFactory.setUpTransformedFactories(false, BuiltinDHFactories.VALUES, f -> f); // kex
        }
        void copied() {
          List<BuiltinDHFactories> kex = new ArrayList<>(BuiltinDHFactories.VALUES); // kex
        }
        void iterated() {
          for (BuiltinDHFactories f : BuiltinDHFactories.VALUES) {
            System.out.println(f);
          }
          BuiltinDHFactories.VALUES.stream().count();
          List.of().containsAll(BuiltinDHFactories.VALUES);
        }
        void otherOwner() {
          new ArrayList<>(Other.VALUES);
        }
        void valuesArray() {
          NamedFactory.setUpTransformedFactories(false, Arrays.asList(BuiltinDHFactories.values()), f -> f); // kex
        }
        void allOf() {
          List<BuiltinDHFactories> kex = new ArrayList<>(EnumSet.allOf(BuiltinDHFactories.class)); // kex
        }
        void readOnly(BuiltinDHFactories f) {
          for (BuiltinDHFactories each : BuiltinDHFactories.values()) {
            System.out.println(each);
          }
          Arrays.stream(BuiltinDHFactories.values()).filter(e -> e.name().startsWith("mlkem")).toList();
          Arrays.asList(BuiltinDHFactories.values()).contains(f);
          EnumSet.allOf(BuiltinDHFactories.class).size();
          System.out.println(BuiltinDHFactories.values().length);
          EnumSet.allOf(Other.Kind.class);
        }
      }
      """;

  @Test
  void reportsValuesHandedOnAsAList() {
    assertEquals(tagged(SOURCE), lines(SOURCE));
  }

  @Test
  void theAdviceIsAnOrderProblem() {
    String message = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.kex.T1", SOURCE)
        .findings().get(0).message();
    assertTrue(message.startsWith("BuiltinDHFactories.VALUES lists every key exchange in declaration order, "
        + "so dhg1, dhg14, ecdhp256, curve25519 come before the post-quantum key exchange mlkem768x25519")
        && message.contains("DEFAULT_KEX_PREFERENCE") && !message.contains("JSch"), message);
  }

  /** values() and EnumSet.allOf build the same list in the same order, so the advice names what was written. */
  @Test
  void valuesAndAllOfNameThemselves() {
    List<String> messages = RuleTestHarness.run(new PqcKeyExchangeRule(), "org.apache.sshd.common.kex.T1", SOURCE)
        .findings().stream().map(Finding::message).toList();
    assertTrue(messages.get(2).startsWith("BuiltinDHFactories.values() lists every key exchange in declaration order"),
        messages.get(2));
    assertTrue(messages.get(3).startsWith("EnumSet.allOf(BuiltinDHFactories.class) lists every key exchange"),
        messages.get(3));
  }

  @Test
  void ignoresValuesOutsideSshd() {
    String source = SOURCE.replace("package org.apache.sshd.common.kex;", "package com.example.ssh;")
        .replace(" // kex", "");
    var result = RuleTestHarness.run(new PqcKeyExchangeRule(), "com.example.ssh.T1", source);
    assertTrue(result.findings().isEmpty(), result.findings()::toString);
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
