package io.codekoll.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Remembers which builds the user has already agreed to run, so the CLI-SPEC §4.3 question is
 * not asked on every run, and is asked again whenever what would run has changed.
 *
 * <p>A yes covers the build as it was when it was given. It is stored as one SHA-256 over the
 * build directory's real path, the executable, and a fingerprint of the repository's build
 * definitions, so the store holds digests only and no path text can add a line to it.
 *
 * <p>The fingerprint hashes every file that decides what Maven or Gradle executes: poms, Gradle
 * scripts and properties, version catalogs, wrapper scripts, and everything under {@code .mvn/},
 * {@code gradle/} and {@code buildSrc/}. When the repository has a Gradle build it hashes every
 * file, because Gradle compiles and runs included builds and convention plugins from ordinary
 * source files; there, any edit asks again. Symbolic links are followed. Directories named like
 * build output ({@code target}, {@code build}, {@code out}, ...) are skipped only when they sit
 * next to a build file and hold none themselves. When the walk fails or passes
 * {@link #DEFAULT_MAX_FILES} files, there is no fingerprint: the build cannot be approved once,
 * and the question is asked on every run. Stored in the user's cache directory, never in the
 * repository, which must not be able to pre-approve itself.
 */
final class BuildApprovals {

  static final int DEFAULT_MAX_FILES = 50_000;

  /** Directory names of build output, skipped only next to a build file (see the class doc). */
  private static final Set<String> OUTPUT_DIRS =
      Set.of("target", "build", "out", ".gradle", "node_modules", ".idea");

  /** Directories whose every file is build definition. */
  private static final Set<String> BUILD_DIRS = Set.of(".mvn", "gradle", "buildSrc");

  private static final List<String> BUILD_FILE_NAMES = List.of("pom.xml", "build.gradle",
      "build.gradle.kts", "settings.gradle", "settings.gradle.kts");

  private final @Nullable Path file;
  private final Path repoRoot;
  private final int maxFiles;
  private @Nullable Optional<String> fingerprint;

  BuildApprovals(@Nullable Path cacheDir, Path repoRoot) {
    this(cacheDir, repoRoot, DEFAULT_MAX_FILES);
  }

  BuildApprovals(@Nullable Path cacheDir, Path repoRoot, int maxFiles) {
    this.file = cacheDir == null ? null : cacheDir.resolve("build-approvals.txt");
    this.repoRoot = repoRoot;
    this.maxFiles = maxFiles;
  }

  boolean approved(Path directory, String executable) {
    Optional<String> key = key(directory, executable);
    if (file == null || key.isEmpty() || !Files.isRegularFile(file)) {
      return false;
    }
    try {
      return Files.readAllLines(file, StandardCharsets.UTF_8).contains(key.get());
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Records a yes. Not recorded when the repository has no fingerprint; failing to record only
   * means the question comes back next time.
   */
  void approve(Path directory, String executable) {
    Optional<String> key = key(directory, executable);
    if (file == null || key.isEmpty()) {
      return;
    }
    try {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(file, key.get() + System.lineSeparator(),
          StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException ignored) {
      // Asked again next run; nothing else depends on it.
    }
  }

  private Optional<String> key(Path directory, String executable) {
    Optional<String> print = fingerprint();
    if (print.isEmpty()) {
      return Optional.empty();
    }
    try {
      MessageDigest sha = sha256();
      for (String part : List.of(directory.toRealPath().toString(), executable, print.get())) {
        sha.update(part.getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
      }
      return Optional.of(HexFormat.of().formatHex(sha.digest()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private Optional<String> fingerprint() {
    Optional<String> known = fingerprint;
    if (known == null) {
      known = computeFingerprint();
      fingerprint = known;
    }
    return known;
  }

  private Optional<String> computeFingerprint() {
    Walk walk = new Walk();
    try {
      Files.walkFileTree(repoRoot, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE,
          walk);
    } catch (IOException e) {
      return Optional.empty();
    }
    if (walk.incomplete) {
      return Optional.empty();
    }
    List<Path> files = walk.gradle ? walk.all : walk.build;
    files.sort(null);
    try {
      MessageDigest sha = sha256();
      for (Path path : files) {
        sha.update(repoRoot.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
        sha.update(Files.readAllBytes(path));
        sha.update((byte) 0);
      }
      return Optional.of(HexFormat.of().formatHex(sha.digest()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every JDK provides SHA-256", e);
    }
  }

  private static boolean holdsBuildFile(@Nullable Path dir) {
    return dir != null && BUILD_FILE_NAMES.stream().anyMatch(n -> Files.isRegularFile(dir.resolve(n)));
  }

  /** One pass over the repository, collecting both candidate file sets. */
  private final class Walk extends SimpleFileVisitor<Path> {
    final List<Path> all = new ArrayList<>();
    final List<Path> build = new ArrayList<>();
    boolean gradle;
    boolean incomplete;

    @Override
    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
      Path name = dir.getFileName();
      if (dir.equals(repoRoot) || name == null) {
        return FileVisitResult.CONTINUE;
      }
      if (".git".equals(name.toString())) {
        return FileVisitResult.SKIP_SUBTREE;
      }
      boolean plainOutput = OUTPUT_DIRS.contains(name.toString())
          && holdsBuildFile(dir.getParent()) && !holdsBuildFile(dir);
      return plainOutput ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
      if (!attrs.isRegularFile()) {
        return FileVisitResult.CONTINUE;
      }
      if (all.size() >= maxFiles) {
        incomplete = true;
        return FileVisitResult.TERMINATE;
      }
      all.add(path);
      Path fileName = path.getFileName();
      String name = fileName == null ? "" : fileName.toString();
      gradle |= name.endsWith(".gradle") || name.endsWith(".gradle.kts");
      if (isBuildFile(path, name)) {
        build.add(path);
      }
      return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFileFailed(Path path, IOException e) {
      // A loop through a symbolic link, or an unreadable file: what it holds is unknown.
      incomplete = true;
      return FileVisitResult.TERMINATE;
    }

    private boolean isBuildFile(Path path, String name) {
      for (Path part : repoRoot.relativize(path)) {
        if (BUILD_DIRS.contains(part.toString())) {
          return true;
        }
      }
      return BUILD_FILE_NAMES.contains(name) || name.endsWith(".gradle")
          || name.endsWith(".gradle.kts") || "gradle.properties".equals(name)
          || name.endsWith(".versions.toml") || name.startsWith("mvnw")
          || name.startsWith("gradlew");
    }
  }
}
