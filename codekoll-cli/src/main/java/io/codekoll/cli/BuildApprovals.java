package io.codekoll.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Remembers which builds the user has already agreed to run, so the CLI-SPEC §4.3 question is
 * not asked on every run, and is asked again whenever what would run has changed.
 *
 * <p>A yes covers the build as it was when it was given. It is stored as one SHA-256 over the
 * build directory's real path, the executable, and a fingerprint of the repository, so the store
 * holds digests only and no path text can add a line to it.
 *
 * <p>The fingerprint hashes every regular file in the repository except under {@code .git}.
 * Narrower sets were each bypassable: a Gradle script can apply a file from {@code build/}, an
 * included build compiles ordinary sources, and a pom can load plugins from a {@code file://}
 * repository committed next to it. The price is that a rebuild which rewrites {@code target/} or
 * {@code build/} asks again. Symbolic links are followed. When the walk fails or passes
 * {@link #DEFAULT_MAX_FILES} files there is no fingerprint: the build cannot be approved once, and
 * the question is asked on every run. Stored in the user's cache directory, never in the
 * repository, which must not be able to pre-approve itself.
 */
final class BuildApprovals {

  static final int DEFAULT_MAX_FILES = 50_000;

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
        field(sha, part.getBytes(StandardCharsets.UTF_8));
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
    List<Path> files = walk.files;
    files.sort(null);
    try {
      MessageDigest sha = sha256();
      for (Path path : files) {
        field(sha, repoRoot.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
        MessageDigest content = sha256();
        try (InputStream in = new DigestInputStream(Files.newInputStream(path), content)) {
          in.transferTo(OutputStream.nullOutputStream());
        }
        field(sha, content.digest());
      }
      return Optional.of(HexFormat.of().formatHex(sha.digest()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  /**
   * Adds one length-prefixed field, so no field's bytes can imitate a boundary: a file holding a
   * NUL is not two files. File contents go in as their own SHA-256 for the same reason.
   */
  private static void field(MessageDigest sha, byte[] value) {
    sha.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
    sha.update(value);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every JDK provides SHA-256", e);
    }
  }

  /** One pass over the repository, collecting every regular file outside .git. */
  private final class Walk extends SimpleFileVisitor<Path> {
    final List<Path> files = new ArrayList<>();
    boolean incomplete;

    @Override
    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
      Path name = dir.getFileName();
      return !dir.equals(repoRoot) && name != null && ".git".equals(name.toString())
          ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
      if (!attrs.isRegularFile()) {
        return FileVisitResult.CONTINUE;
      }
      if (files.size() >= maxFiles) {
        incomplete = true;
        return FileVisitResult.TERMINATE;
      }
      files.add(path);
      return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFileFailed(Path path, IOException e) {
      // A loop through a symbolic link, or an unreadable file: what it holds is unknown.
      incomplete = true;
      return FileVisitResult.TERMINATE;
    }
  }
}
