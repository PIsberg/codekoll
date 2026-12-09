package io.codekoll.cli;

import io.codekoll.workspace.BuildSystem;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jspecify.annotations.Nullable;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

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
 * the executable and the online flag are the same, the parent poms reached outside the root and the
 * user-level Maven or Gradle settings are unchanged (#206), the Maven installation's settings and
 * the build tool's environment variables are unchanged (#207), and every cached entry still exists, so a jar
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

  /** A chain longer than this is a cycle or a mistake; Maven itself rejects a cycle. */
  private static final int MAX_PARENT_HOPS = 32;

  private final @Nullable Path directory;
  private final boolean read;
  private final List<Path> mavenUserFiles;
  private final List<Path> gradleUserFiles;
  private final @Nullable Path gradleInitDir;
  private final Map<String, String> env;

  /**
   * Variables that change what Maven resolves: extra arguments and JVM options can set
   * {@code -Dmaven.repo.local}, profiles or offline mode, and the JDK can activate profiles.
   */
  private static final List<String> MAVEN_ENV =
      List.of("MAVEN_ARGS", "MAVEN_OPTS", "JAVA_HOME", "JAVA_TOOL_OPTIONS");
  /** The same for Gradle; {@code ORG_GRADLE_PROJECT_<name>} sets project property {@code name}. */
  private static final List<String> GRADLE_ENV =
      List.of("GRADLE_OPTS", "JAVA_OPTS", "JAVA_HOME", "JAVA_TOOL_OPTIONS");
  private static final String GRADLE_PROJECT_PREFIX = "ORG_GRADLE_PROJECT_";

  /**
   * @param cacheDir the user cache directory, or null for none
   * @param read false for {@code --refresh-cache}: entries are written but not used
   * @param userHome where {@code .m2/settings.xml} is read from
   * @param gradleUserHome {@code $GRADLE_USER_HOME}, else {@code ~/.gradle}: its
   *     {@code gradle.properties} and init scripts apply to every Gradle build on the machine
   * @param env the environment the build inherits; only the variables in {@link #MAVEN_ENV} and
   *     {@link #GRADLE_ENV} (and {@code ORG_GRADLE_PROJECT_*}) are keyed on
   */
  ClasspathCache(@Nullable Path cacheDir, Path repoRoot, boolean read, Path userHome,
      Path gradleUserHome, Map<String, String> env) {
    this.env = Map.copyOf(env);
    Path root = real(repoRoot);
    this.directory = cacheDir == null || insideOf(cacheDir, root)
        ? null
        : cacheDir.resolve("classpath").resolve(sha256(root.toString()).substring(0, 16));
    this.read = read;
    this.mavenUserFiles = List.of(userHome.resolve(".m2").resolve("settings.xml"));
    this.gradleUserFiles = List.of(gradleUserHome.resolve("gradle.properties"),
        gradleUserHome.resolve("init.gradle"), gradleUserHome.resolve("init.gradle.kts"));
    this.gradleInitDir = gradleUserHome.resolve("init.d");
  }

  /** A cache that reads and writes nothing ({@code --no-cache}). */
  static ClasspathCache none() {
    return new ClasspathCache();
  }

  private ClasspathCache() {
    this.env = Map.of();
    this.directory = null;
    this.read = false;
    this.mavenUserFiles = List.of();
    this.gradleUserFiles = List.of();
    this.gradleInitDir = null;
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

  /**
   * The executable, the online flag, the build definitions under the plan's build root, the parent
   * poms they reach outside it, and the user-level settings of the plan's build tool.
   */
  private Optional<String> fingerprint(BuildClasspath.Plan plan) {
    Path root = plan.directory().toAbsolutePath().normalize();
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
      List<Path> outside = new ArrayList<>(outsideParents(root, files));
      outside.addAll(userFiles(plan.buildSystem()));
      installSettings(plan).ifPresent(outside::add);
      for (Path path : outside) {
        field(sha, path.toString().getBytes(StandardCharsets.UTF_8));
        field(sha, Files.isRegularFile(path) ? digest().digest(Files.readAllBytes(path))
            : new byte[0]);
      }
      for (String variable : environment(plan.buildSystem())) {
        field(sha, variable.getBytes(StandardCharsets.UTF_8));
      }
      return Optional.of(HexFormat.of().formatHex(sha.digest()));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  /**
   * {@code <install>/conf/settings.xml} of the Maven installation the plan runs ({@code bin/mvn}'s
   * real path, so a {@code current} link resolves to the version it points at): edited or upgraded
   * in place, it changes mirrors and profiles under the same executable path. Empty for Gradle and
   * for an executable that is not a path to an installation, such as a bare {@code mvn}.
   */
  private static Optional<Path> installSettings(BuildClasspath.Plan plan) {
    if (plan.buildSystem() != BuildSystem.MAVEN) {
      return Optional.empty();
    }
    try {
      Path executable = Path.of(plan.executable());
      if (!executable.isAbsolute() || !Files.isRegularFile(executable)) {
        return Optional.empty();
      }
      Path bin = executable.toRealPath().getParent();
      Path install = bin == null ? null : bin.getParent();
      return install == null ? Optional.empty()
          : Optional.of(install.resolve("conf").resolve("settings.xml"));
    } catch (IOException | InvalidPathException e) {
      return Optional.empty();
    }
  }

  /** {@code NAME=value} of each keyed variable that is set, sorted. */
  private List<String> environment(BuildSystem buildSystem) {
    List<String> names = buildSystem == BuildSystem.MAVEN ? MAVEN_ENV
        : buildSystem == BuildSystem.GRADLE ? GRADLE_ENV : List.of();
    List<String> keyed = new ArrayList<>();
    env.forEach((name, value) -> {
      if (names.contains(name)
          || buildSystem == BuildSystem.GRADLE && name.startsWith(GRADLE_PROJECT_PREFIX)) {
        keyed.add(name + "=" + value);
      }
    });
    keyed.sort(null);
    return keyed;
  }

  /** The user-level files of the plan's build tool, present or not, in a stable order. */
  private List<Path> userFiles(BuildSystem buildSystem) throws IOException {
    if (buildSystem == BuildSystem.MAVEN) {
      return mavenUserFiles;
    }
    if (buildSystem != BuildSystem.GRADLE) {
      return List.of();
    }
    List<Path> all = new ArrayList<>(gradleUserFiles);
    if (gradleInitDir != null && Files.isDirectory(gradleInitDir)) {
      try (Stream<Path> scripts = Files.list(gradleInitDir)) {
        scripts.filter(Files::isRegularFile).sorted().forEach(all::add);
      }
    }
    return all;
  }

  /**
   * Parent poms outside the build root, reached from any pom inside it through
   * {@code <parent><relativePath>} (default {@code ../pom.xml}; an empty one means the parent comes
   * from a repository). A parent inside the root is already hashed, but is followed, since it can
   * point outside in turn.
   */
  private static Set<Path> outsideParents(Path root, List<Path> files) {
    Set<Path> outside = new LinkedHashSet<>();
    for (Path file : files) {
      Path name = file.getFileName();
      if (name == null || !"pom.xml".equals(name.toString())) {
        continue;
      }
      Path current = file;
      for (int hop = 0; hop < MAX_PARENT_HOPS; hop++) {
        Optional<Path> parent = parentPom(current);
        if (parent.isEmpty() || !parent.get().startsWith(root) && !outside.add(parent.get())) {
          break;
        }
        current = parent.get();
      }
    }
    return outside;
  }

  private static Optional<Path> parentPom(Path pom) {
    Path dir = pom.getParent();
    if (dir == null) {
      return Optional.empty();
    }
    try (InputStream in = Files.newInputStream(pom)) {
      Element parent = child(secureBuilder().parse(in).getDocumentElement(), "parent");
      if (parent == null) {
        return Optional.empty();
      }
      Element relative = child(parent, "relativePath");
      String path = relative == null ? "../pom.xml" : relative.getTextContent().strip();
      if (path.isEmpty()) {
        return Optional.empty();
      }
      Path target = dir.resolve(path).normalize();
      if (Files.isDirectory(target)) {
        target = target.resolve("pom.xml");
      }
      return Files.isRegularFile(target) ? Optional.of(target) : Optional.empty();
    } catch (IOException | SAXException | ParserConfigurationException | InvalidPathException e) {
      // Maven fails on such a pom too; the in-root content hash already covers the pom itself.
      return Optional.empty();
    }
  }

  private static @Nullable Element child(Element element, String name) {
    NodeList children = element.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (children.item(i) instanceof Element e && name.equals(e.getLocalName() == null
          ? e.getTagName() : e.getLocalName())) {
        return e;
      }
    }
    return null;
  }

  /** The same hardening as the workspace module's pom reader: no DTDs, no external entities. */
  private static DocumentBuilder secureBuilder() throws ParserConfigurationException {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory.newDocumentBuilder();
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
