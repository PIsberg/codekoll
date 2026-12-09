package io.codekoll.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.jspecify.annotations.Nullable;

/**
 * Remembers which repositories the user has already agreed to build, so the CLI-SPEC §4.3
 * question is asked the first time only.
 *
 * <p>Keyed on the build's directory and the executable: a wrapper script that appears later is new
 * code to run and is asked about again. Kept in the user's cache directory, never in the
 * repository, which must not be able to pre-approve itself.
 */
final class BuildApprovals {

  private final @Nullable Path file;

  BuildApprovals(@Nullable Path cacheDir) {
    this.file = cacheDir == null ? null : cacheDir.resolve("build-approvals.txt");
  }

  boolean approved(Path directory, String executable) {
    if (file == null || !Files.isRegularFile(file)) {
      return false;
    }
    try {
      return Files.readAllLines(file, StandardCharsets.UTF_8).contains(key(directory, executable));
    } catch (IOException e) {
      return false;
    }
  }

  /** Records a yes; failing to record only means the question comes back next time. */
  void approve(Path directory, String executable) {
    if (file == null) {
      return;
    }
    try {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(file, key(directory, executable) + System.lineSeparator(),
          StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException ignored) {
      // Asked again next run; nothing else depends on it.
    }
  }

  private static String key(Path directory, String executable) {
    return directory.toAbsolutePath().normalize() + "\t" + executable;
  }
}
