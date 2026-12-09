package io.codekoll.rules.resources;

import io.codekoll.engine.testing.RuleTestHarness;
import org.junit.jupiter.api.Test;

class EmptyCatchRuleTest {

  private final EmptyCatchRule rule = new EmptyCatchRule();

  @Test
  void flagsEmptyCatch() {
    RuleTestHarness.assertFixture(rule, "P1", """
        class P1 {
          void m() {
            try {
              System.gc();
            } catch (RuntimeException e) { // :: CK-EMPTY-CATCH
            }
          }
        }
        """);
  }

  @Test
  void flagsEmptyCatchAmongMultipleCatches() {
    RuleTestHarness.assertFixture(rule, "P2", """
        class P2 {
          void m() {
            try {
              System.gc();
            } catch (IllegalStateException e) {
              throw new RuntimeException(e);
            } catch (RuntimeException e) { // :: CK-EMPTY-CATCH
            }
          }
        }
        """);
  }

  @Test
  void allowsIgnoredNamingConvention() {
    RuleTestHarness.assertFixture(rule, "N1", """
        class N1 {
          void m() {
            try {
              System.gc();
            } catch (RuntimeException ignored) {
            }
            try {
              System.gc();
            } catch (RuntimeException expected) {
            }
          }
        }
        """);
  }

  /**
   * The intentionally-unused names are one list shared with CK-UNUSED-LOCAL (#113): {@code unused} and
   * the {@code ignored}/{@code unused} prefixes too; an ordinary name stays a finding.
   */
  @Test
  void allowsTheNamesUnusedLocalAccepts() {
    RuleTestHarness.assertFixture(rule, "N3", """
        class N3 {
          void m() {
            try {
              System.gc();
            } catch (RuntimeException unused) {
            }
            try {
              System.gc();
            } catch (RuntimeException ignoredFailure) {
            }
            try {
              System.gc();
            } catch (RuntimeException failure) { // :: CK-EMPTY-CATCH
            }
          }
        }
        """);
  }

  @Test
  void allowsNonEmptyCatch() {
    RuleTestHarness.assertFixture(rule, "N2", """
        class N2 {
          void m() {
            try {
              System.gc();
            } catch (RuntimeException e) {
              throw new IllegalStateException(e);
            }
          }
        }
        """);
  }
}
