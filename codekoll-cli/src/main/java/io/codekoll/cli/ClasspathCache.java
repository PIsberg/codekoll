package io.codekoll.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The classpath a build root's Maven or Gradle run produced (CLI-SPEC §4.2, #201), so the next
 * {@code --resolve build} run does not invoke the build tool again for an unchanged build.
 *
 * <p>One entry per build root, under {@code <cache>/classpath/<repo-hash>/<build-hash>.txt}. An
 * entry is used only when the SHA-256 of the build root's build definitions still matches what it
 * was written with (poms, Gradle scripts and properties, version catalogs, everything under
 * {@code .mvn/}, {@code gradle/} and {@code buildSrc/}, and every file of a nested Gradle build with
 * its own settings file, such as a {@code build-logic} convention plugin; a directory named like
 * build output is skipped only next to a build file and when it holds none itself),
 * the executable and the online flag are the same, and every cached entry still exists, so a jar
 * purged from the local repository makes it stale. Only a run that exited 0 is written. A cache
 * directory inside the repository is never used: the repository must not be able to plant a
 * classpath.
 */
final class ClasspathCache {

  private static final String HEADER = "codekoll-classpath-cache 1";
  /** Build output, skipped only next to a build file and when it holds none itself. */
  private static final Set<String> OUTPUT_DIRS =
      Set.of("target", "build", "out", ".gradle", "node_modules", ".idea");
  private static final List<String> BUILD_FILES = List.of("pom.xml", "gradle.properties");
  private static final List<String> MARKERS = List.of("pom.xml", "build.gradle", "build.gradle.kts",
      "settings.gradle", "settings.gradle.kts");
  private static final Set<String> BUILD_DIRS = Set.of(".mvn", "gradle", "buildSrc");

  private final @Nullable Path directory;
  private final boolean read;

  /**
   * @param cacheDir the user cache directory, or null for none
   * @param read false for {@code --refresh-cache}: entries are written but not used
   */
  ClasspathCache(@Nullable Path cacheDir, Path repoRoot, boolean read) {
    Path root = real(repoRoot);
    this.directory = cacheDir == null || insideOf(cacheDir, root)
        ? null
        : cacheDir.resolve("classpath").resolve(sha256(root.toString()).substring(0, 16));
    this.read = read;
  }

  /** A cache that reads and writes nothing ({@code --no-cache}). */
  static ClasspathCache none() {
    return new ClasspathCache();
  }

  private ClasspathCache() {
    this.directory = null;
    this.read = false;
  }

  /** The cached classpath of each module the plan's build resolved, when still valid. */
  Optional<Map<Path, List<Path>>> read(BuildClasspath.Plan plan) {
    @Nullable Path file = file(plan);
    if (!read || file == null || !Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
      if (lines.size() < 2 || !HEADER.equals(lines.get(0))
          || !lines.get(1).equals(fingerprint(plan).orElse(null))) {
        return Optional.empty();
      }
      Map<Path, List<Path>> byModule = new HashMap<>();
      for (String line : lines.subList(2, lines.size())) {
        String[] parts = line.split("\t", -1);
        List<Path> entries = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
          Path entry = Path.of(parts[i]);
          if (!Files.exists(entry)) {
            return Optional.empty();
          }
          entries.add(entry);
        }
        byModule.put(Path.of(parts[0]), List.copyOf(entries));
      }
      return Optional.of(byModule);
    } catch (IOException | InvalidPathException e) {
      // An unreadable or malformed entry is a miss; the build runs and rewrites it.
      return Optional.empty();
    }
  }

  /** Stores a successful run's classpaths; failing to store only means the next run builds. */
  void write(BuildClasspath.Plan plan, Map<Path, List<Path>> byModule) {
    @Nullable Path file = file(plan);
    Optional<String> print = fingerprint(plan);
    if (file == null || print.isEmpty() || byModule.isEmpty()) {
      return;
    }
    StringBuilder text = new StringBuilder(HEADER).append('\n').append(print.get()).append('\n');
    for (Map.Entry<Path, List<Path>> module : byModule.entrySet()) {
      List<String> parts = new ArrayList<>();
      parts.add(module.getKey().toString());
      module.getValue().forEach(entry -> parts.add(entry.toString()));
      if (parts.stream().anyMatch(part -> part.indexOf('\t') >= 0 || part.indexOf('\n') >= 0
          || part.indexOf('\r') >= 0)) {
        return;
      }
      text.append(String.join("\t", parts)).append('\n');
    }
    Path parent = file.getParent();
    if (parent == null) {
      return;
    }
    try {
      Files.createDirectories(parent);
      Path temp = Files.createTempFile(parent, "entry", ".tmp");
      Files.writeString(temp, text, StandardCharsets.UTF_8);
      Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | UnsupportedOperationException ignored) {
      // The next run builds again.
    }
  }

  private @Nullable Path file(BuildClasspath.Plan plan) {
    return directory == null ? null
        : directory.resolve(sha256(plan.buildSystem() + "\0" + real(plan.directory())) + ".txt");
  }

  /** The executable, the online flag and the build definitions under the plan's build root. */
  private static Optional<String> fingerprint(BuildClasspath.Plan plan) {
    Path root = plan.directory();
    List<Path> files = new ArrayList<>();
    try {
      List<Path> includedBuilds = new ArrayList<>();
      Files.walkFileTree(root, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
          Path name = dir.getFileName();
          if (dir.equals(root) || name == null) {
            return FileVisitResult.CONTINUE;
          }
          if (".git".equals(name.toString())) {
            return FileVisitResult.SKIP_SUBTREE;
          }
          if (OUTPUT_DIRS.contains(name.toString()) && holdsBuildFile(dir.getParent())
              && !holdsBuildFile(dir)) {
            return FileVisitResult.SKIP_SUBTREE;
          }
          if (holdsSettings(dir)) {
            includedBuilds.add(dir);
          }
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) {
          if (attrs.isRegularFile() && (isBuildFile(root.relativize(path))
              || includedBuilds.stream().anyMatch(path::startsWith))) {
            files.add(path);
          }
          return FileVisitResult.CONTINUE;
        }
      });
      files.sort(null);
      MessageDigest sha = digest();
      field(sha, plan.executable().getBytes(StandardCharsets.UTF_8));
      field(sha, String.valueOf(!plan.command().contains("--offline")).getBytes(StandardCharsets.UTF_8));
      for (Path path : files) {
        field(sha, root.relativize(path).toString().getBytes(StandardCharsets.UTF_8));
        field(sha, digest().digest(Files.readAllBytes(path)));
      }
      return Optional.of(HexFormat.of().formatHex(sha.digest()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private static boolean holdsBuildFile(@Nullable Path dir) {
    return dir != null && MARKERS.stream().anyMatch(name -> Files.isRegularFile(dir.resolve(name)));
  }

  /** A nested directory with its own settings file is an included build (build-logic, ...). */
  private static boolean holdsSettings(Path dir) {
    return Files.isRegularFile(dir.resolve("settings.gradle"))
        || Files.isRegularFile(dir.resolve("settings.gradle.kts"));
  }

  private static boolean isBuildFile(Path relative) {
    for (Path part : relative) {
      if (BUILD_DIRS.contains(part.toString())) {
        return true;
      }
    }
    Path fileName = relative.getFileName();
    String name = fileName == null ? "" : fileName.toString();
    return BUILD_FILES.contains(name) || name.endsWith(".gradle") || name.endsWith(".gradle.kts")
        || name.endsWith(".versions.toml");
  }

  private static void field(MessageDigest sha, byte[] value) {
    sha.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
    sha.update(value);
  }

  private static String sha256(String text) {
    return HexFormat.of().formatHex(digest().digest(text.getBytes(StandardCharsets.UTF_8)));
  }

  private static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every JDK provides SHA-256", e);
    }
  }

  private static Path real(Path path) {
    try {
      return path.toRealPath();
    } catch (IOException e) {
      return path.toAbsolutePath().normalize();
    }
  }

  /** Whether {@code dir}, resolved as far as it exists, lies inside {@code root}. */
  private static boolean insideOf(Path dir, Path root) {
    Path probe = dir.toAbsolutePath().normalize();
    Path existing = probe;
    while (existing != null && !Files.exists(existing)) {
      existing = existing.getParent();
    }
    Path resolved = existing == null ? probe : real(existing).resolve(existing.relativize(probe));
    return resolved.startsWith(root);
  }
}
