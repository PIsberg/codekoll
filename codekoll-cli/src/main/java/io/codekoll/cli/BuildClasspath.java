package io.codekoll.cli;

import io.codekoll.workspace.BuildFiles;
import io.codekoll.workspace.BuildSystem;
import io.codekoll.workspace.SourceUnit;
import io.codekoll.workspace.Workspace;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * {@code --resolve build}: asks the repository's own Maven or Gradle for each unit's classpath
 * (CLI-SPEC §4.2).
 *
 * <p>Whether this may run at all is decided before it is reached (the §4.3 trust gate in
 * {@link Main}). This class only plans the command, runs it once for the whole build, and lays
 * what it printed over the classpath discovery already found. It never fails the run: a build
 * that cannot be started, exits non-zero or runs past the timeout leaves every unit with its
 * discovered classpath and adds a diagnostic that says so.
 *
 * <p>Nothing is written inside the repository. Maven writes one file per module into a temp
 * directory ({@code -Dmdep.outputFile} with {@code ${project.artifactId}}, which Maven expands per
 * module); Gradle runs an init script codekoll writes to that same temp directory.
 */
final class BuildClasspath {

  /** CLI-SPEC §4.2: the whole resolution, not each module. */
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);

  private static final String MAVEN_OUTPUT = "-Dmdep.outputFile=";
  private static final String GRADLE_OUTPUT = "-Pcodekoll.out=";
  private static final String GRADLE_TASK = "codekollClasspath";

  /**
   * Registers a task in every project that writes the project directory and its compile plus
   * test-compile classpath to a file. Groovy, so it serves Groovy and Kotlin DSL builds alike.
   */
  private static final String GRADLE_INIT_SCRIPT = """
      allprojects { p ->
        p.tasks.register('codekollClasspath') { t ->
          if (t.metaClass.respondsTo(t, 'notCompatibleWithConfigurationCache', String)) {
            t.notCompatibleWithConfigurationCache('codekoll reads resolved configurations')
          }
          t.doLast {
            def out = new File(p.findProperty('codekoll.out').toString())
            def files = new LinkedHashSet()
            ['compileClasspath', 'testCompileClasspath'].each { name ->
              def conf = p.configurations.findByName(name)
              if (conf != null && conf.canBeResolved) {
                files.addAll(conf.resolve())
              }
            }
            def id = p.path == ':' ? 'root' : p.path.substring(1).replace(':', '__')
            new File(out, id + '.txt').setText(
                p.projectDir.absolutePath + '\\n' + files.join(File.pathSeparator), 'UTF-8')
          }
        }
      }
      """;

  private final ProcessRunner runner;
  private final List<String> failures = new ArrayList<>();

  BuildClasspath(ProcessRunner runner) {
    this.runner = runner;
  }

  /**
   * One planned build-tool invocation.
   *
   * @param buildSystem Maven or Gradle
   * @param directory the build's root, where the command runs
   * @param command the full command line, executable first
   * @param scratch the temp directory the tool writes its classpath files into
   * @param units the workspace units this build covers
   */
  record Plan(BuildSystem buildSystem, Path directory, List<String> command, Path scratch,
      List<SourceUnit> units) {

    Plan {
      command = List.copyOf(command);
      units = List.copyOf(units);
    }

    /** The command as one line, for the confirmation prompt and the diagnostics. */
    String commandLine() {
      StringBuilder sb = new StringBuilder(command.size() * 24);
      for (String part : command) {
        if (sb.length() > 0) {
          sb.append(' ');
        }
        sb.append(part.contains(" ") ? '"' + part + '"' : part);
      }
      return sb.toString();
    }

    /** The executable, which a remembered confirmation is keyed on with the directory. */
    String executable() {
      return command.get(0);
    }

    /**
     * The command as a report may show it: the executable by file name, and the temp directory as
     * {@code <tmp>}, so an uploaded report carries no path of this machine.
     */
    String reportedCommandLine() {
      List<String> parts = new ArrayList<>(command.size());
      Path exe = Path.of(executable()).getFileName();
      parts.add(exe == null ? executable() : exe.toString());
      String tmp = scratch.toString();
      command.subList(1, command.size()).forEach(part -> parts.add(part.replace(tmp, "<tmp>")));
      return String.join(" ", parts);
    }
  }

  /**
   * Plans one command per build in the workspace: the reactor or Gradle settings root above each
   * Maven or Gradle unit. A repository whose root has a build has one; a repository of
   * independent builds (examples, tools, a separate reactor) has one per build.
   *
   * @return the plans in directory order, empty when no unit has a Maven or Gradle build
   */
  static List<Plan> plan(Workspace workspace, boolean online) throws IOException {
    Path repoRoot = workspace.repoRoot().toAbsolutePath().normalize();
    Map<Path, List<SourceUnit>> maven = new TreeMap<>();
    Map<Path, List<SourceUnit>> gradle = new TreeMap<>();
    for (SourceUnit unit : workspace.units()) {
      Path dir = unit.moduleDir().toAbsolutePath().normalize();
      if (unit.buildSystem() == BuildSystem.MAVEN) {
        maven.computeIfAbsent(mavenRoot(dir, repoRoot), k -> new ArrayList<>()).add(unit);
      } else if (unit.buildSystem() == BuildSystem.GRADLE) {
        gradle.computeIfAbsent(gradleRoot(dir, repoRoot), k -> new ArrayList<>()).add(unit);
      }
    }
    List<Plan> plans = new ArrayList<>(maven.size() + gradle.size());
    for (Map.Entry<Path, List<SourceUnit>> entry : maven.entrySet()) {
      plans.add(mavenPlan(entry.getKey(), online, entry.getValue()));
    }
    for (Map.Entry<Path, List<SourceUnit>> entry : gradle.entrySet()) {
      plans.add(gradlePlan(entry.getKey(), online, entry.getValue()));
    }
    plans.sort(Comparator.comparing(Plan::directory));
    return plans;
  }

  /** The highest directory reached from {@code dir} through parents that all have a pom. */
  private static Path mavenRoot(Path dir, Path repoRoot) {
    Path top = dir;
    Path parent = dir.getParent();
    while (parent != null && parent.startsWith(repoRoot)
        && Files.isRegularFile(parent.resolve("pom.xml"))) {
      top = parent;
      parent = parent.getParent();
    }
    return top;
  }

  /** The highest directory at or above {@code dir} with a settings file, else {@code dir}. */
  private static Path gradleRoot(Path dir, Path repoRoot) {
    Path found = dir;
    for (Path d = dir; d != null && d.startsWith(repoRoot); d = d.getParent()) {
      if (Files.isRegularFile(d.resolve("settings.gradle"))
          || Files.isRegularFile(d.resolve("settings.gradle.kts"))) {
        found = d;
      }
    }
    return found;
  }

  private static Plan mavenPlan(Path root, boolean online, List<SourceUnit> units)
      throws IOException {
    Path scratch = Files.createTempDirectory("codekoll-resolve-");
    List<String> command = new ArrayList<>();
    command.add(executable(root, "mvnw.cmd", "mvnw", "mvn"));
    command.addAll(List.of("-q", "-B"));
    if (!online) {
      command.add("--offline");
    }
    command.addAll(List.of("--fail-at-end", "dependency:build-classpath", "-DincludeScope=test",
        MAVEN_OUTPUT + scratch.resolve("${project.artifactId}.txt")));
    return new Plan(BuildSystem.MAVEN, root, command, scratch, units);
  }

  private static Plan gradlePlan(Path root, boolean online, List<SourceUnit> units)
      throws IOException {
    Path scratch = Files.createTempDirectory("codekoll-resolve-");
    Path init = Files.writeString(scratch.resolve("codekoll-classpath.init.gradle"),
        GRADLE_INIT_SCRIPT, StandardCharsets.UTF_8);
    Path out = Files.createDirectory(scratch.resolve("out"));
    List<String> command = new ArrayList<>();
    command.add(executable(root, "gradlew.bat", "gradlew", "gradle"));
    command.addAll(List.of("-q", "--no-daemon"));
    if (!online) {
      command.add("--offline");
    }
    // --project-cache-dir keeps Gradle's .gradle directory out of the repository as well.
    command.addAll(List.of("--project-cache-dir", scratch.resolve("project-cache").toString(),
        "--init-script", init.toString(), GRADLE_OUTPUT + out, GRADLE_TASK));
    return new Plan(BuildSystem.GRADLE, root, command, scratch, units);
  }

  /**
   * The build's wrapper when it has one, else the tool found on {@code PATH}, else the bare
   * name (which then fails to start, and that failure is reported like any other).
   */
  private static String executable(Path root, String windowsWrapper, String wrapper,
      String tool) {
    boolean windows = File.separatorChar == '\\';
    Path local = root.resolve(windows ? windowsWrapper : wrapper);
    if (Files.isRegularFile(local)) {
      return local.toAbsolutePath().normalize().toString();
    }
    List<String> names = windows
        ? List.of(tool + ".cmd", tool + ".bat", tool + ".exe")
        : List.of(tool);
    String path = System.getenv("PATH");
    for (String dir : path == null ? new String[0] : path.split(File.pathSeparator, -1)) {
      if (dir.isBlank()) {
        continue;
      }
      for (String name : names) {
        Path candidate = Path.of(dir.strip()).resolve(name);
        if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
          return candidate.toString();
        }
      }
    }
    return tool;
  }

  /**
   * Runs the plans in order within one time budget and returns the workspace with each unit's
   * classpath extended by what its build reported, plus a diagnostic for every way that fell
   * short. A plan the budget no longer covers is not started.
   */
  Workspace apply(Workspace workspace, List<Plan> plans, Duration timeout) {
    return apply(workspace, plans, Map.of(), timeout, ClasspathCache.none());
  }

  /**
   * Runs {@code plans} and merges what they resolved with {@code cached}, the classpaths already
   * taken from {@code cache}; a run that exits 0 is written to it.
   */
  /** The resolution failures of the last {@link #apply}, as written to the diagnostics. */
  List<String> failures() {
    return List.copyOf(failures);
  }

  Workspace apply(Workspace workspace, List<Plan> plans, Map<Path, List<Path>> cached,
      Duration timeout, ClasspathCache cache) {
    List<String> diagnostics = new ArrayList<>(workspace.diagnostics());
    Map<Path, List<Path>> byModule = new HashMap<>(cached);
    long deadline = System.nanoTime() + timeout.toNanos();
    try {
      for (int i = 0; i < plans.size(); i++) {
        Plan plan = plans.get(i);
        Duration left = Duration.ofNanos(deadline - System.nanoTime());
        if (left.isNegative() || left.isZero()) {
          fail(diagnostics, "resolve: no time left in the " + timeout.toSeconds()
              + " s budget for " + where(plan) + "; its units keep the discovered classpath",
              summary(plan, workspace.repoRoot()) + "not started, no time left in the " + timeout.toSeconds()
              + " s budget");
          continue;
        }
        // The first plan gets the whole budget exactly, so a one-build repository sees the
        // timeout it asked for.
        runOne(plan, i == 0 ? timeout : left, byModule, diagnostics, cache, workspace.repoRoot());
      }
    } finally {
      plans.forEach(BuildClasspath::discard);
    }
    return with(workspace, merge(workspace, byModule, diagnostics), diagnostics);
  }

  private void runOne(Plan plan, Duration timeout,
      Map<Path, List<Path>> byModule, List<String> diagnostics, ClasspathCache cache, Path root) {
    try {
      ProcessRunner.Outcome outcome = runner.run(plan.command(), plan.directory(), timeout);
      if (outcome.timedOut()) {
        fail(diagnostics, "resolve: " + where(plan) + " timed out after " + timeout.toSeconds()
            + " s; falling back to discover for its units",
            summary(plan, root) + "timed out after " + timeout.toSeconds() + " s");
        return;
      }
      Map<Path, List<Path>> found = read(plan);
      if (outcome.exitCode() != 0) {
        fail(diagnostics, "resolve: " + where(plan) + " failed (exit " + outcome.exitCode()
            + (found.isEmpty() ? "); falling back to discover for its units"
                : "); using the classpath of the modules it did resolve")
            + ". Last output: " + oneLine(outcome.output()),
            summary(plan, root) + "failed (exit " + outcome.exitCode() + ")");
      } else {
        cache.write(plan, found);
      }
      byModule.putAll(found);
    } catch (IOException e) {
      fail(diagnostics, "resolve: could not run " + plan.executable() + " (" + e.getMessage()
          + "); falling back to discover for its units",
          summary(plan, root) + "could not start " + plan.reportedCommandLine().split(" ", 2)[0]);
    }
  }

  /**
   * Records a failure: the full {@code message} on stderr, and {@code summary} for the report,
   * which may be uploaded. The build tool's own output can hold credentials (a repository URL with
   * a password) and local paths, so the summary names only the build, its repository-relative
   * directory and the outcome.
   */
  private void fail(List<String> diagnostics, String message, String summary) {
    diagnostics.add(message);
    failures.add(summary);
  }

  /** {@code resolve: Maven in examples/app: }, the directory relative to the repository root. */
  private static String summary(Plan plan, Path root) {
    String relative = key(root).relativize(key(plan.directory())).toString().replace('\\', '/');
    return "resolve: " + plan.buildSystem().label() + " in " + (relative.isEmpty() ? "." : relative) + ": ";
  }

  /** Short enough to read in a list of twenty builds; --verbose prints the full commands. */
  static String where(Plan plan) {
    return plan.buildSystem().label() + " in " + plan.directory();
  }

  /** Discards a plan that will not run, with its temp directory. */
  static void discard(Plan plan) {
    deleteQuietly(plan.scratch());
  }

  private static List<SourceUnit> merge(Workspace workspace, Map<Path, List<Path>> byModule,
      List<String> diagnostics) {
    List<SourceUnit> units = new ArrayList<>(workspace.units().size());
    int resolved = 0;
    for (SourceUnit unit : workspace.units()) {
      List<Path> fromBuild = byModule.get(key(unit.moduleDir()));
      if (fromBuild == null) {
        if (unit.buildSystem() == BuildSystem.MAVEN || unit.buildSystem() == BuildSystem.GRADLE) {
          diagnostics.add("resolve: no classpath from the build for unit " + unit.name()
              + "; it keeps the discovered one");
        }
        units.add(unit);
        continue;
      }
      Set<Path> entries = new LinkedHashSet<>(fromBuild);
      entries.addAll(unit.classpath());
      units.add(unit.withClasspath(List.copyOf(entries)));
      resolved++;
    }
    diagnostics.add("resolve: build classpath for " + resolved + " of " + units.size()
        + " unit(s)");
    return units;
  }

  /** The classpath files the tool wrote, keyed by module directory. */
  private static Map<Path, List<Path>> read(Plan plan) throws IOException {
    return plan.buildSystem() == BuildSystem.MAVEN
        ? readMaven(plan)
        : readGradle(plan.scratch().resolve("out"));
  }

  private static Map<Path, List<Path>> readMaven(Plan plan) throws IOException {
    Map<SourceUnit, String> ids = new HashMap<>();
    Map<String, Integer> idCounts = new HashMap<>();
    for (SourceUnit unit : plan.units()) {
      BuildFiles.mavenArtifactId(unit.moduleDir()).ifPresent(id -> {
        ids.put(unit, id);
        idCounts.merge(id, 1, Integer::sum);
      });
    }
    Map<Path, List<Path>> byModule = new HashMap<>();
    for (Map.Entry<SourceUnit, String> entry : ids.entrySet()) {
      String id = entry.getValue();
      Path file = plan.scratch().resolve(id + ".txt");
      // Two modules of one build sharing an artifact id (under different groupIds) would read
      // one file; both are left to discovery.
      if (idCounts.get(id) == 1 && Files.isRegularFile(file)) {
        byModule.put(key(entry.getKey().moduleDir()),
            entries(Files.readString(file, StandardCharsets.UTF_8)));
      }
    }
    return byModule;
  }

  private static Map<Path, List<Path>> readGradle(Path out) throws IOException {
    Map<Path, List<Path>> byModule = new HashMap<>();
    if (!Files.isDirectory(out)) {
      return byModule;
    }
    try (Stream<Path> files = Files.list(out)) {
      for (Path file : files.sorted().toList()) {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        int newline = text.indexOf('\n');
        if (newline > 0) {
          byModule.put(key(Path.of(text.substring(0, newline).strip())),
              entries(text.substring(newline + 1)));
        }
      }
    }
    return byModule;
  }

  private static List<Path> entries(String classpath) {
    List<Path> entries = new ArrayList<>();
    for (String part : classpath.strip().split(File.pathSeparator, -1)) {
      if (!part.isBlank()) {
        entries.add(Path.of(part.strip()));
      }
    }
    return entries;
  }

  /**
   * One spelling per directory: the build tool reports canonical paths, discovery may hold a
   * short or differently cased one (Windows temp directories are both).
   */
  static Path key(Path dir) {
    try {
      return dir.toRealPath();
    } catch (IOException e) {
      return dir.toAbsolutePath().normalize();
    }
  }

  private static Workspace with(Workspace workspace, List<SourceUnit> units,
      List<String> diagnostics) {
    return new Workspace(workspace.repoRoot(), workspace.buildSystem(), units,
        workspace.sourcePath(), diagnostics);
  }

  private static String oneLine(String output) {
    String text = output.replace('\r', ' ').replace('\n', ' ').strip();
    return text.isEmpty() ? "(none)" : text;
  }

  private static void deleteQuietly(Path dir) {
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException ignored) {
      // A temp directory left behind is the OS's to clean; it must not fail the run.
    }
  }

  /** Parses {@code 120s}, {@code 2m}, {@code 500ms} or a bare number of seconds. */
  static Duration parseTimeout(String text) {
    String value = text.strip().toLowerCase(Locale.ROOT);
    try {
      Duration duration;
      if (value.endsWith("ms")) {
        duration = Duration.ofMillis(Long.parseLong(value.substring(0, value.length() - 2)));
      } else if (value.endsWith("s")) {
        duration = Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
      } else if (value.endsWith("m")) {
        duration = Duration.ofMinutes(Long.parseLong(value.substring(0, value.length() - 1)));
      } else {
        duration = Duration.ofSeconds(Long.parseLong(value));
      }
      if (duration.isNegative() || duration.isZero()) {
        throw new NumberFormatException("not positive");
      }
      return duration;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("--resolve-timeout / resolve.timeout '" + text
          + "': expected a positive duration such as 120s or 2m", e);
    }
  }
}
