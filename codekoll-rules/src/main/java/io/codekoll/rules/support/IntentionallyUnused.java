package io.codekoll.rules.support;

import java.util.List;
import java.util.Set;

/**
 * The names that mark a variable as unused on purpose, one list for every rule that honours them
 * (CK-UNUSED-LOCAL, CK-EMPTY-CATCH), so users learn one convention (#113): the unnamed variable
 * {@code _}, the exact names {@code ignore} and {@code expected} (JUnit's catch idiom), and any name
 * starting with {@code ignored} or {@code unused} ({@code ignoredResult}). {@code expected} is not a
 * prefix: an unused {@code expectedCount} is an ordinary variable.
 */
public final class IntentionallyUnused {

  private static final Set<String> EXACT = Set.of("_", "ignore", "expected");
  private static final List<String> PREFIXES = List.of("ignored", "unused");

  private IntentionallyUnused() {}

  /** Whether {@code name} says the variable is unused on purpose. */
  public static boolean isMarked(String name) {
    return EXACT.contains(name) || PREFIXES.stream().anyMatch(name::startsWith);
  }
}
