package io.codekoll.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Remembers which builds the user has already agreed to run, so the CLI-SPEC §4.3 question is
 * not asked on every run, and is asked again whenever what would run has changed.
 *
 * <p>A yes covers the build as it was when it was given. The key is the build directory's real
 * path, the executable, and a SHA-256 over every file in the repository that decides what a
 * Maven or Gradle run executes: poms, Gradle scripts and properties, version catalogs, wrapper
 * scripts, and everything under {@code .mvn/}, {@code gradle/} and {@code buildSrc/}. A
 * {@code git pull} that adds a plugin or swaps the wrapper changes the digest, so the next run
 * asks again. Stored in the user's cache directory, never in the repository, which must not be
 * able to pre-approve itself.
 */
final class BuildApprovals {

  /** Directories that hold output or caches, never build definitions. */
  private static final Set<String> SKIPPED_DIRS =
      Set.of(".git", "target", "build", "node_modules", ".gradle", ".idea", "out");

  /** Directories whose every file is build definition. */
  private static final Set<String> BUILD_DIRS = Set.of(".mvn", "gradle", "buildSrc");

  /** A bound on the walk, so a huge repository costs a fixed amount; past it the digest says so. */
  private static final int MAX_FILES = 20_000;

  private final @Nullable Path file;
  private final Path repoRoot;
  private @Nullable String fingerprint;

  BuildApprovals(@Nullable Path cacheDir, Path repoRoot) {
    this.file = cacheDir == null ? null : cacheDir.resolve("build-approvals.txt");
    this.repoRoot = repoRoot;
  }

  boolean approved(Path directory, String executable) {
    if (file == null || !Files.isRegularFile(file)) {
      return false;
    }
    try {
      return Files.readAllLines(file, StandardCharsets.UTF_8).contains(key(directory, executable));
    } catch (IOException | UncheckedIOException e) {
      return false;
    }
  }

  /** Records a yes; failing to record only means the question comes back next time. */
  void approve(Path directory, String executable) {
    if (file == null) {
      return;
    }
    try {
      String key = key(directory, executable);
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(file, key + System.lineSeparator(),
          StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException | UncheckedIOException ignored) {
      // Asked again next run; nothing else depends on it.
    }
  }

  private String key(Path directory, String executable) throws IOException {
    return directory.toRealPath() + "\t" + executable + "\t" + fingerprint();
  }

  private String fingerprint() throws IOException {
    if (fingerprint == null) {
      fingerprint = digest(buildFiles());
    }
    return fingerprint;
  }

  private List<Path> buildFiles() throws IOException {
    List<Path> found = new ArrayList<>();
    Files.walkFileTree(repoRoot, new SimpleFileVisitor<>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
        Path name = dir.getFileName();
        return !dir.equals(repoRoot) && name != null && SKIPPED_DIRS.contains(name.toString())
            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
        if (attrs.isRegularFile() && isBuildFile(path)) {
          found.add(path);
        }
        return found.size() >= MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
      }
    });
    found.sort(null);
    return found;
  }

  private boolean isBuildFile(Path path) {
    for (Path part : repoRoot.relativize(path)) {
      if (BUILD_DIRS.contains(part.toString())) {
        return true;
      }
    }
    Path fileName = path.getFileName();
    String name = fileName == null ? "" : fileName.toString();
    return "pom.xml".equals(name) || name.endsWith(".gradle") || name.endsWith(".gradle.kts")
        || "gradle.properties".equals(name) || name.endsWith(".versions.toml")
        || name.startsWith("mvnw") || name.startsWith("gradlew");
  }

  private String digest(List<Path> files) throws IOException {
    MessageDigest sha;
    try {
      sha = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every JDK provides SHA-256", e);
    }
    for (Path path : files) {
      sha.update(repoRoot.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
      sha.update((byte) 0);
      sha.update(Files.readAllBytes(path));
      sha.update((byte) 0);
    }
    if (files.size() >= MAX_FILES) {
      sha.update("truncated".getBytes(StandardCharsets.UTF_8));
    }
    return HexFormat.of().formatHex(sha.digest());
  }
}
