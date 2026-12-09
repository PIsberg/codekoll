package io.codekoll.cli;

/** Asks the person at the terminal before codekoll runs a build (CLI-SPEC §4.3). */
interface Confirmation {

  /** Whether a person can answer: an interactive terminal, not CI or a pipe. */
  boolean interactive();

  /** Shows {@code question} and returns whether the answer was yes. */
  boolean confirm(String question);
}
