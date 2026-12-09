package io.codekoll.cli;

import java.io.Console;
import java.util.Set;

/**
 * Asks on the controlling terminal. Reads and writes the console device, not stdout, so a report
 * redirected with {@code --output} or a pipe never contains the question.
 */
final class ConsoleConfirmation implements Confirmation {

  /**
   * The answers that mean yes, spelled out rather than case-folded: this answer decides whether
   * another repository's code runs, so it is matched exactly, with no locale in the way.
   */
  private static final Set<String> YES = Set.of("y", "Y", "yes", "Yes", "YES");

  @Override
  public boolean interactive() {
    Console console = System.console();
    return console != null && console.isTerminal();
  }

  @Override
  public boolean confirm(String question) {
    Console console = System.console();
    if (console == null) {
      return false;
    }
    String answer = console.readLine("%s", question);
    if (answer == null) {
      return false;
    }
    return YES.contains(answer.strip());
  }
}
