package io.codekoll.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs a build tool as a child process (CLI-SPEC §4.2).
 *
 * <p>Output goes to a temp file rather than a pipe: Maven and Gradle can print more than a pipe
 * buffer holds, and a child blocked on a full pipe looks exactly like one that hangs until the
 * timeout. Standard input is closed at once, so a build that prompts fails instead of waiting.
 * On timeout the whole process tree is killed: a wrapper script's JVM is a grandchild, and
 * killing only the script would leave it running.
 */
final class SystemProcessRunner implements ProcessRunner {

  /** How much of the output to keep for a diagnostic. */
  private static final int TAIL_CHARS = 1500;

  // The command is codekoll's own (BuildClasspath.plan), not text from the repository; running
  // it is the point of --resolve build, gated by the trust rules in Main before this is reached.
  @Override
  public Outcome run(List<String> command, Path directory, Duration timeout) throws IOException {
    Path log = Files.createTempFile("codekoll-build-", ".log");
    try {
      Process process = new ProcessBuilder(command)
          .directory(directory.toFile())
          .redirectErrorStream(true)
          .redirectOutput(log.toFile())
          .start();
      process.getOutputStream().close();
      boolean finished;
      try {
        finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        finished = false;
      }
      if (!finished) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        return new Outcome(-1, true, tail(log));
      }
      return new Outcome(process.exitValue(), false, tail(log));
    } finally {
      Files.deleteIfExists(log);
    }
  }

  private static String tail(Path log) throws IOException {
    String text = Files.readString(log, StandardCharsets.UTF_8).strip();
    return text.length() <= TAIL_CHARS ? text : text.substring(text.length() - TAIL_CHARS);
  }
}
