package io.codekoll.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Starts one external process and waits for it, bounded by a timeout.
 *
 * <p>The seam between codekoll and the target repository's build tool (CLI-SPEC §4.2). Everything
 * that decides <em>whether</em> to run a build lives in front of this interface, so tests
 * replace it with a recording fake and assert on the commands that were, or were not, started.
 */
@FunctionalInterface
interface ProcessRunner {

  /**
   * Runs {@code command} in {@code directory}.
   *
   * @throws IOException if the process could not be started at all (no such executable)
   */
  Outcome run(List<String> command, Path directory, Duration timeout) throws IOException;

  /**
   * How a process ended.
   *
   * @param exitCode the exit status; meaningless when {@code timedOut}
   * @param timedOut whether the process was killed for running past its timeout
   * @param output the end of its combined stdout and stderr, for a diagnostic
   */
  record Outcome(int exitCode, boolean timedOut, String output) {}
}
