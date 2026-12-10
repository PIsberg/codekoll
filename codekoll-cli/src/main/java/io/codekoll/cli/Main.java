package io.codekoll.cli;

import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import io.codekoll.engine.AnalysisResult;
import io.codekoll.engine.Attribution;
import io.codekoll.engine.CompilationDriver;
import io.codekoll.engine.RuleRegistry;
import io.codekoll.report.ConsoleReporter;
import io.codekoll.report.JsonReporter;
import io.codekoll.report.PathRenderer;
import io.codekoll.report.Reporter;
import io.codekoll.report.RunMetadata;
import io.codekoll.report.SarifReporter;
import io.codekoll.workspace.ConfigException;
import io.codekoll.workspace.ConfigLoader;
import io.codekoll.workspace.ResolveMode;
import io.codekoll.workspace.SourceUnit;
import io.codekoll.workspace.Workspace;
import io.codekoll.workspace.WorkspaceDiscovery;
import io.codekoll.workspace.WorkspaceOptions;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** Codekoll: finds Java bugs that compile cleanly but fail at runtime. */
@Command(name = "codekoll", mixinStandardHelpOptions = true,
    versionProvider = Main.Version.class,
    description = "Static analyzer for Java source: finds bugs that compile cleanly "
        + "but fail at runtime.")
public final class Main implements Callable<Integer> {

  @Parameters(arity = "0..*", paramLabel = "<path>",
      description = "Source files or directories (default: the current directory).")
  private List<Path> paths = List.of();

  @Option(names = "--repo", paramLabel = "<dir>",
      description = "Repo root that reported paths are relative to (default: detected).")
  private @Nullable Path repo;

  @Option(names = "--include", paramLabel = "<glob>",
      description = "Only analyze discovered files matching this glob (repeatable).")
  private List<String> includes = List.of();

  @Option(names = "--exclude", paramLabel = "<glob>",
      description = "Drop discovered files matching this glob (repeatable).")
  private List<String> excludes = List.of();

  // Nullable rather than defaulted: "not given on the command line" has to stay distinguishable
  // from "given the same value the default happens to have", or a config file could never win.
  @Option(names = "--no-tests", description = "Skip test source sets.")
  private @Nullable Boolean noTests;

  @Option(names = "--no-gitignore", description = "Do not honour .gitignore.")
  private @Nullable Boolean noGitignore;

  @Option(names = "--classpath", paramLabel = "<cp>",
      description = "Classpath appended to every unit's resolved classpath.")
  private @Nullable String classpath;

  @Option(names = "--resolve", paramLabel = "<mode>",
      description = "Classpath strategy: discover, build, auto, none (default: discover). "
          + "build runs the repository's own Maven or Gradle, which executes its code.")
  private @Nullable String resolve;

  @Option(names = "--allow-build-execution",
      description = "Permit running the repository's build tool to resolve its classpath "
          + "(enables --resolve build, and build for --resolve auto).")
  private boolean allowBuildExecution;

  @Option(names = "--resolve-online",
      description = "Let the build tool reach the network (default: offline).")
  private boolean resolveOnline;

  @Option(names = "--resolve-timeout", paramLabel = "<dur>",
      description = "Bound on the whole build-tool resolution, e.g. 120s or 2m (default: 120s).")
  private @Nullable String resolveTimeout;

  /** What the run was allowed to resolve with, and what resolving did, for the SARIF invocation. */
  private String resolveModeName = "discover";
  private final List<String> resolveCommands = new ArrayList<>();
  private final List<String> resolveFailures = new ArrayList<>();

  @Option(names = "--module-classpath", paramLabel = "<unit>=<cp>",
      description = "Classpath appended to one unit's resolved classpath, the unit named as "
          + "--print-workspace prints it. Repeatable.")
  private List<String> moduleClasspath = new ArrayList<>();

  @Option(names = "--no-cache",
      description = "Neither read nor write the build classpath cache.")
  private boolean noCache;

  @Option(names = "--refresh-cache",
      description = "Run the build even when its classpath is cached, and cache the new result.")
  private boolean refreshCache;

  @Option(names = "--yes",
      description = "Run the build tool without asking first, even in an interactive terminal.")
  private boolean yes;

  @Option(names = "--release", paramLabel = "<n>",
      description = "Override the detected language level for all units.")
  private @Nullable Integer release;

  @Option(names = "--format", paramLabel = "<format>",
      description = "Output format: console, json, sarif (default: console).")
  private @Nullable String format;

  @Option(names = "--fail-on", paramLabel = "<level>",
      description = "Exit-code threshold: error, warning, never (default: error).")
  private @Nullable String failOn;

  @Option(names = "--min-attribution", paramLabel = "<pct>",
      description = "Exit 2 when fewer than this percentage of files type-checked "
          + "(default: 0, off; CI: 90).")
  private @Nullable Integer minAttribution;

  @Option(names = "--strict",
      description = "Exit 2 on rule crashes and on any file that could not be type-checked.")
  private boolean strict;

  @Option(names = "--rules", split = ",", paramLabel = "<id>",
      description = "Only run these rule ids.")
  private Set<String> ruleIds = Set.of();

  @Option(names = "--packs", split = ",", paramLabel = "<pack>",
      description = "Only run these packs.")
  private Set<String> packs = Set.of();

  @Option(names = "--explain", paramLabel = "<id>",
      description = "Print a rule's explanation and fix, then exit.")
  private String explain = "";

  @Option(names = "--catalog",
      description = "Print the full rule catalog as Markdown, then exit.")
  private boolean catalog;

  @Option(names = "--print-workspace",
      description = "Print the detected repo root, build system and units, then exit.")
  private boolean printWorkspace;

  @Option(names = "--absolute-paths",
      description = "Report absolute paths instead of repo-relative ones.")
  private @Nullable Boolean absolutePaths;

  @Option(names = "--verbose",
      description = "Print the workspace header and every discovery diagnostic.")
  private boolean verbose;

  @Option(names = "--config", paramLabel = "<file>",
      description = "Read this config file instead of the repository's codekoll.toml.")
  private @Nullable Path configFile;

  @Option(names = "--print-config",
      description = "Print the effective configuration and where each value came from, then exit.")
  private boolean printConfig;

  @Option(names = "--output", paramLabel = "<file>",
      description = "Write output to this file instead of stdout.")
  private @Nullable Path output;

  @Spec
  private CommandSpec spec;

  private final ProcessRunner processRunner;
  private final Confirmation confirmation;
  private final @Nullable Path cacheDir;
  private final Path userHome;

  /** The real thing: processes, the console, and the user's cache directory. */
  public Main() {
    this(new SystemProcessRunner(), new ConsoleConfirmation(), userCacheDir());
  }

  /** Tests swap the build tool and the terminal; nothing else differs. */
  Main(ProcessRunner processRunner, Confirmation confirmation, @Nullable Path cacheDir) {
    this(processRunner, confirmation, cacheDir, Path.of(System.getProperty("user.home")));
  }

  /** And the home directory whose Maven and Gradle settings key the classpath cache. */
  Main(ProcessRunner processRunner, Confirmation confirmation, @Nullable Path cacheDir,
      Path userHome) {
    this.processRunner = processRunner;
    this.confirmation = confirmation;
    this.cacheDir = cacheDir;
    this.userHome = userHome;
  }

  /** {@code $GRADLE_USER_HOME}, else {@code ~/.gradle}, as Gradle itself resolves it. */
  private Path gradleUserHome() {
    String env = System.getenv("GRADLE_USER_HOME");
    return env == null || env.isBlank() ? userHome.resolve(".gradle") : Path.of(env);
  }

  // The CLI is the one component allowed to write to stdout/stderr (ArchUnit-enforced);
  // this startup error precedes the output writer's creation.
  @Override
  @SuppressWarnings("PMD.SystemPrintln")
  public Integer call() {
    if (output == null) {
      // The command line's own writer, so a caller that redirects it (setOut) captures the output.
      PrintWriter out = spec.commandLine().getOut();
      try {
        return run(out);
      } finally {
        out.flush();
      }
    }
    PrintWriter out;
    try {
      out = new PrintWriter(Files.newBufferedWriter(output, StandardCharsets.UTF_8));
    } catch (IOException e) {
      System.err.println("Cannot write to " + output + ": " + e.getMessage());
      return 2;
    }
    try (out) {
      return run(out);
    }
  }

  private int run(PrintWriter out) {
    List<Rule> allRules = RuleRegistry.loadAll();
    if (catalog) {
      printCatalog(allRules, out);
      return 0;
    }
    if (!explain.isEmpty()) {
      return explainRule(allRules, out);
    }

    Settings settings;
    List<String> configDiagnostics = new ArrayList<>();
    try {
      Path repoRoot = WorkspaceDiscovery.repoRootFor(paths, repo);
      settings = new Settings(
          ConfigLoader.load(repoRoot, configFile, userConfigDir(), configDiagnostics));
    } catch (ConfigException e) {
      out.println(e.getMessage());
      return 2;
    }

    if (printConfig) {
      printConfig(settings, out);
      return 0;
    }

    Workspace workspace;
    List<Rule> rules;
    Map<String, Severity> severityOverrides;
    boolean build;
    Duration buildTimeout;
    Map<String, List<Path>> perUnit;
    try {
      build = buildExecutionAllowed(settings);
      buildTimeout = BuildClasspath.parseTimeout(
          settings.string("resolve.timeout", resolveTimeout, "120s"));
      workspace = new WorkspaceDiscovery(options(settings)).discover(paths);
      perUnit = moduleClasspaths(workspace);
      rules = settings.select(allRules, ruleIds, packs);
      severityOverrides = settings.severityOverrides(allRules);
    } catch (ConfigException | IllegalArgumentException e) {
      out.println(e.getMessage());
      return 2;
    }
    resolveModeName = build ? "build" : resolveMode(settings).name().toLowerCase(Locale.ROOT);
    if (build) {
      workspace = resolveByBuild(workspace, buildTimeout);
    }
    workspace = withModuleClasspaths(workspace, perUnit);

    if (printWorkspace) {
      printWorkspace(workspace, out);
      return 0;
    }
    if (rules.isEmpty()) {
      out.println("No rules selected.");
      return 2;
    }
    if (workspace.units().isEmpty()) {
      // Nothing to analyze is a fact worth stating: silence here reads as "clean".
      out.println("No Java sources found under " + workspace.repoRoot()
          + ". Run with --print-workspace to see what discovery decided.");
      reportDiagnostics(workspace,
          new AnalysisResult(List.of(), Map.of(), List.of(), Attribution.empty()));
      return 0;
    }

    AnalysisResult result = applyOverrides(analyze(workspace, rules), severityOverrides);
    reporter(workspace, settings, rules, result).report(result.findings(), out);
    reportDiagnostics(workspace, result);
    configDiagnostics.forEach(this::warn);
    settings.notes().forEach(this::warn);
    reportAttribution(result.attribution());
    return exitCode(result, settings);
  }

  /**
   * Re-stamps findings whose rule has a {@code [severity]} override.
   *
   * <p>Applied before reporting <em>and</em> before {@link #exitCode}: an override that changed
   * only the printed word, while the exit code still followed the rule's default, would be a
   * setting that looks obeyed and is not.
   */
  private static AnalysisResult applyOverrides(AnalysisResult result,
      Map<String, Severity> overrides) {
    if (overrides.isEmpty()) {
      return result;
    }
    List<Finding> restamped = result.findings().stream()
        .map(f -> {
          Severity override = overrides.get(f.rule().value());
          return override == null || override == f.severity() ? f
              : new Finding(f.rule(), override, f.file(), f.line(), f.column(), f.message(),
                  f.snippet());
        })
        .toList();
    return new AnalysisResult(restamped, result.skippedFiles(), result.ruleFailures(),
        result.attribution());
  }

  /**
   * The user's config directory, or {@code null} when there is none to read.
   *
   * <p>{@code XDG_CONFIG_HOME} first so that a caller can point codekoll somewhere reproducible;
   * this is the only configuration codekoll reads from outside the repository, and it is also the
   * only place allowed to enable build execution (CLI-SPEC §4.3).
   */
  /**
   * Codekoll's directory under the user cache ({@code $XDG_CACHE_HOME/codekoll}, else
   * {@code ~/.cache/codekoll}), where build approvals are remembered (CLI-SPEC §4.2, §4.3).
   */
  private static @Nullable Path userCacheDir() {
    String xdg = System.getenv("XDG_CACHE_HOME");
    if (xdg != null && !xdg.isBlank()) {
      return Path.of(xdg, "codekoll");
    }
    String home = System.getProperty("user.home");
    return home == null || home.isBlank() ? null : Path.of(home, ".cache", "codekoll");
  }

  private static @Nullable Path userConfigDir() {
    String xdg = System.getenv("XDG_CONFIG_HOME");
    if (xdg != null && !xdg.isBlank()) {
      return Path.of(xdg);
    }
    String home = System.getProperty("user.home");
    return home == null || home.isBlank() ? null : Path.of(home, ".config");
  }

  private WorkspaceOptions options(Settings settings) {
    return new WorkspaceOptions(repo,
        settings.union("sources.include", includes),
        settings.union("sources.exclude", concat(excludes, settings.list("suppress.paths",
            List.of()))),
        settings.flag("sources.tests", noTests == null ? null : !noTests, true),
        settings.flag("sources.gitignore", noGitignore == null ? null : !noGitignore, true),
        settings.integer("compile.release", release, 0),
        resolveMode(settings),
        settings.string("compile.classpath", classpath, ""),
        WorkspaceOptions.DEFAULT_MAX_FILE_BYTES);
  }

  private static List<String> concat(List<String> first, List<String> second) {
    List<String> all = new ArrayList<>(first);
    all.addAll(second);
    return all;
  }

  /**
   * The mode discovery runs in. Discovery is hermetic whatever was asked for: {@code build} and
   * {@code auto} discover first, and {@link #resolveByBuild} lays the build's classpath over the
   * result, so a build that fails leaves exactly the {@code discover} answer.
   */
  private ResolveMode resolveMode(Settings settings) {
    return requestedMode(settings) == ResolveMode.NONE ? ResolveMode.NONE : ResolveMode.DISCOVER;
  }

  private @Nullable ResolveMode requestedMode(Settings settings) {
    String requested = settings.string("resolve.mode", resolve, "");
    return requested.isEmpty() ? null : ResolveMode.parse(requested);
  }

  /**
   * The CLI-SPEC §4.3 trust gate: whether this run may execute the repository's build tool.
   *
   * <p>Only the person running codekoll can say yes: {@code --resolve build},
   * {@code --allow-build-execution}, or {@code resolve.mode} in their own config or a
   * {@code --config} file they named. The repository's {@code codekoll.toml} cannot, because
   * {@link ConfigLoader} rejects {@code build} and {@code auto} there before this is reached. An
   * explicit {@code discover} or {@code none} wins over {@code --allow-build-execution}, and
   * {@code auto} builds only with it.
   */
  private boolean buildExecutionAllowed(Settings settings) {
    ResolveMode mode = requestedMode(settings);
    if (mode == null) {
      return allowBuildExecution;
    }
    return switch (mode) {
      case BUILD -> true;
      case AUTO -> allowBuildExecution;
      case DISCOVER, NONE -> false;
    };
  }

  /**
   * Runs the build tool for the classpath, after asking the first time in a terminal. Every way
   * this does not happen (no build file, a no at the prompt, a failed build) is a diagnostic and
   * leaves the discovered classpath, never an error.
   */
  private Workspace resolveByBuild(Workspace workspace, Duration timeout) {
    List<String> diagnostics = new ArrayList<>(workspace.diagnostics());
    List<BuildClasspath.Plan> plans;
    try {
      plans = BuildClasspath.plan(workspace, resolveOnline);
    } catch (IOException e) {
      diagnostics.add("resolve: could not prepare the build (" + e.getMessage()
          + "); falling back to discover");
      resolveFailures.add("resolve: could not prepare the build");
      return withDiagnostics(workspace, diagnostics);
    }
    if (plans.isEmpty()) {
      diagnostics.add("resolve: no Maven or Gradle build at " + workspace.repoRoot()
          + "; nothing to run, falling back to discover");
      resolveFailures.add("resolve: no Maven or Gradle build to run");
      return withDiagnostics(workspace, diagnostics);
    }
    ClasspathCache cache = noCache ? ClasspathCache.none()
        : new ClasspathCache(cacheDir, workspace.repoRoot(), !refreshCache, userHome,
            gradleUserHome(), System.getenv());
    Map<Path, List<Path>> cached = new HashMap<>();
    List<BuildClasspath.Plan> toRun = new ArrayList<>();
    for (BuildClasspath.Plan plan : plans) {
      Optional<Map<Path, List<Path>>> hit = cache.read(plan);
      if (hit.isPresent()) {
        cached.putAll(hit.get());
        BuildClasspath.discard(plan);
        if (verbose) {
          diagnostics.add("resolve: " + BuildClasspath.where(plan) + ": classpath from the cache");
        }
      } else {
        toRun.add(plan);
      }
    }
    if (toRun.size() < plans.size()) {
      diagnostics.add("resolve: classpath of " + (plans.size() - toRun.size()) + " of " + plans.size()
          + " build(s) from the cache; --refresh-cache runs them again");
    }
    plans = toRun;
    BuildApprovals approvals = new BuildApprovals(cacheDir, workspace.repoRoot());
    boolean allApproved = plans.stream()
        .allMatch(p -> approvals.approved(p.directory(), p.executable()));
    if (!yes && confirmation.interactive() && !allApproved) {
      StringBuilder question = new StringBuilder(256)
          .append("codekoll is about to run the build tool of ")
          .append(printable(workspace.repoRoot().toString()))
          .append(", which executes code from that repository:").append(System.lineSeparator());
      for (BuildClasspath.Plan plan : plans) {
        question.append("  in ").append(printable(plan.directory().toString())).append(": ")
            .append(printable(plan.commandLine())).append(System.lineSeparator());
      }
      if (!confirmation.confirm(question.append("Run it? [y/N] ").toString())) {
        plans.forEach(BuildClasspath::discard);
        diagnostics.add("resolve: build declined at the prompt; falling back to discover");
        resolveFailures.add(diagnostics.get(diagnostics.size() - 1));
        return withDiagnostics(workspace, diagnostics);
      }
      plans.forEach(p -> approvals.approve(p.directory(), p.executable()));
    }
    if (verbose) {
      plans.forEach(p -> diagnostics.add("resolve: running " + p.commandLine() + " in "
          + p.directory()));
    }
    plans.forEach(p -> resolveCommands.add(p.reportedCommandLine()));
    BuildClasspath classpath = new BuildClasspath(processRunner);
    Workspace resolved = classpath.apply(withDiagnostics(workspace, diagnostics), plans, cached,
        timeout, cache);
    resolveFailures.addAll(classpath.failures());
    return resolved;
  }

  /**
   * Repository-supplied text (directory names, wrapper paths) made safe to print in the
   * confirmation: every C0 and C1 control character, ESC and CR included, becomes {@code ?}, so a
   * directory name cannot clear the screen or rewrite the command line the user is approving.
   */
  static String printable(String text) {
    StringBuilder sb = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      sb.append(c < 0x20 || (c >= 0x7f && c <= 0x9f) ? '?' : c);
    }
    return sb.toString();
  }

  /**
   * Parses {@code --module-classpath} against the discovered units, before any build runs, so a
   * misspelt unit is a usage error rather than a classpath that silently applies to nothing.
   */
  private Map<String, List<Path>> moduleClasspaths(Workspace workspace) {
    Map<String, List<Path>> perUnit = new LinkedHashMap<>();
    for (String value : moduleClasspath) {
      int eq = value.indexOf('=');
      if (eq <= 0) {
        throw new IllegalArgumentException("--module-classpath: expected <unit>=<classpath>, got '"
            + value + "'");
      }
      String unit = value.substring(0, eq);
      if (workspace.units().stream().noneMatch(u -> u.name().equals(unit))) {
        throw new IllegalArgumentException("--module-classpath: no unit named '" + unit
            + "'; the units are " + String.join(", ",
                workspace.units().stream().map(SourceUnit::name).toList())
            + " (see --print-workspace)");
      }
      List<Path> entries = perUnit.computeIfAbsent(unit, u -> new ArrayList<>());
      for (String part : value.substring(eq + 1).split(java.io.File.pathSeparator, -1)) {
        if (!part.isBlank()) {
          entries.add(Path.of(part.strip()));
        }
      }
    }
    return perUnit;
  }

  /** Appends each unit's {@code --module-classpath} after whatever the strategy resolved. */
  private static Workspace withModuleClasspaths(Workspace workspace, Map<String, List<Path>> perUnit) {
    if (perUnit.isEmpty()) {
      return workspace;
    }
    List<SourceUnit> units = new ArrayList<>(workspace.units().size());
    for (SourceUnit unit : workspace.units()) {
      List<Path> extra = perUnit.get(unit.name());
      if (extra == null) {
        units.add(unit);
      } else {
        List<Path> entries = new ArrayList<>(unit.classpath());
        extra.stream().filter(p -> !entries.contains(p)).forEach(entries::add);
        units.add(unit.withClasspath(entries));
      }
    }
    return new Workspace(workspace.repoRoot(), workspace.buildSystem(), units,
        workspace.sourcePath(), workspace.diagnostics());
  }

  private static Workspace withDiagnostics(Workspace workspace, List<String> diagnostics) {
    return new Workspace(workspace.repoRoot(), workspace.buildSystem(), workspace.units(),
        workspace.sourcePath(), diagnostics);
  }

  private PathRenderer pathRenderer(Workspace workspace, Settings settings) {
    return settings.flag("report.absolute-paths", absolutePaths, false)
        ? PathRenderer.absolute()
        : workspace::relativize;
  }

  private Reporter reporter(Workspace workspace, Settings settings, List<Rule> rules,
      AnalysisResult result) {
    PathRenderer renderer = pathRenderer(workspace, settings);
    return switch (settings.string("report.format", format, "console")) {
      case "json" -> new JsonReporter(renderer, rules, runMetadata(workspace, result));
      case "sarif" -> new SarifReporter(renderer, rules, runMetadata(workspace, result));
      default -> new ConsoleReporter(renderer);
    };
  }

  /** What this run did, for the SARIF invocation (CLI-SPEC §7.3) and the JSON {@code run} (§7.4). */
  private RunMetadata runMetadata(Workspace workspace, AnalysisResult result) {
    Attribution attribution = result.attribution();
    return new RunMetadata(version(), resolveModeName, workspace.units().size(),
        attribution.attributed(), attribution.discovered(), attribution.coveragePercent(),
        resolveCommands, resolveFailures);
  }

  private static String version() {
    String v = Main.class.getPackage().getImplementationVersion();
    return v == null ? "dev" : v;
  }

  /** Effective settings that {@code --print-config} exists to make visible. */
  private void printConfig(Settings settings, PrintWriter out) {
    if (settings.values().isEmpty()) {
      out.println("No configuration file in effect; every setting is a built-in default or a "
          + "command-line flag.");
      return;
    }
    out.println("key                              value                          from");
    settings.values().forEach((key, value) ->
        out.printf("%-32s %-30s %s%n", key, render(value.value()), value.origin()));
    out.flush();
  }

  private static String render(Object value) {
    return value instanceof List<?> list
        ? list.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ",
            "[", "]"))
        : String.valueOf(value);
  }

  /**
   * Analyzes each source unit at its own language level and with its own classpath, then merges.
   *
   * <p>One {@code javac} invocation per unit, not one for the whole repository: a multi-module
   * repo has modules at different releases and with different dependencies, and compiling them
   * together attributes neither correctly. Batching within a unit and the run timeout of
   * CLI-SPEC §5 are still to come.
   */
  private AnalysisResult analyze(Workspace workspace, List<Rule> rules) {
    List<Finding> findings = new ArrayList<>();
    Map<Path, String> skipped = new LinkedHashMap<>();
    List<String> ruleFailures = new ArrayList<>();
    Attribution attribution = Attribution.empty();
    for (SourceUnit unit : workspace.units()) {
      AnalysisResult unitResult =
          new CompilationDriver(unit.release(), unit.classpathString(), workspace.sourcePath())
              .analyzePaths(unit.files(), unit.testSourceRoots(), rules);
      findings.addAll(unitResult.findings());
      skipped.putAll(unitResult.skippedFiles());
      ruleFailures.addAll(unitResult.ruleFailures());
      attribution = attribution.plus(unitResult.attribution());
    }
    // Sorted once at the end: output order must not depend on how discovery split the repo.
    findings.sort(Comparator.comparing((Finding f) -> f.file().toString())
        .thenComparingLong(Finding::line)
        .thenComparingLong(Finding::column)
        .thenComparing(f -> f.rule().value()));
    return new AnalysisResult(findings, skipped, ruleFailures, attribution);
  }

  /**
   * Diagnostics go to stderr, never to the reporter's stream. With {@code --output} that stream
   * carries a machine-readable payload, and trailing prose after the closing bracket makes the
   * JSON unparseable and the SARIF unusable for GitHub code scanning. Stderr keeps them visible
   * in a terminal (the "fail toward visible" rule) without corrupting the artifact. Written through
   * picocli's error writer, which is {@code System.err} unless a caller redirects it.
   */
  // picocli owns this writer and it wraps System.err; closing it would close the process's
  // stderr for everything printed after it. Flushed, deliberately never closed.
  @SuppressWarnings("PMD.CloseResource")
  private void reportDiagnostics(Workspace workspace, AnalysisResult result) {
    PrintWriter err = spec.commandLine().getErr();
    if (verbose) {
      err.println("repo root: " + workspace.repoRoot()
          + " (" + workspace.buildSystem().label() + ", " + workspace.units().size()
          + " unit(s), " + workspace.fileCount() + " file(s))");
    }
    for (String diagnostic : workspace.diagnostics()) {
      err.println("workspace: " + diagnostic);
    }
    // One line per skipped file only on request: on a repository with missing dependencies
    // there can be hundreds, and the attribution footer already says how many and why.
    if (verbose) {
      for (Map.Entry<Path, String> skip : result.skippedFiles().entrySet()) {
        err.println("skipped (does not compile): " + workspace.relativize(skip.getKey())
            + " — " + skip.getValue());
      }
    }
    result.ruleFailures().forEach(f -> err.println("internal rule failure: " + f));
    err.flush();
  }

  /**
   * Ends the run with the attribution footer when some files could not be type-checked. Last, so
   * that it is the part of the output that gets read; on stderr, like every diagnostic, so that
   * it never lands inside a JSON or SARIF report written to stdout.
   */
  // Same writer as reportDiagnostics: picocli's, wrapping System.err. Flushed, never closed.
  @SuppressWarnings("PMD.CloseResource")
  private void reportAttribution(Attribution attribution) {
    PrintWriter err = spec.commandLine().getErr();
    AttributionFooter.lines(attribution).forEach(err::println);
    err.flush();
  }

  /**
   * Prints what discovery decided, so that a wrong answer is visible before it becomes a wrong
   * report. Human-readable by default; {@code --format json} emits the machine-readable form the
   * fixture-repository tests assert against.
   */
  private void printWorkspace(Workspace workspace, PrintWriter out) {
    if ("json".equals(format)) {
      printWorkspaceJson(workspace, out);
      return;
    }
    out.println("repo root:    " + workspace.repoRoot());
    out.println("build system: " + workspace.buildSystem().label());
    out.println("units:        " + workspace.units().size()
        + " (" + workspace.fileCount() + " file(s))");
    out.println();
    for (SourceUnit unit : workspace.units()) {
      out.printf("  %-28s release %-3d %-10s %4d file(s)  %d classpath entr%s%n",
          unit.name(), unit.release(),
          unit.releaseDetected() ? "(detected)" : "(guessed)",
          unit.files().size(), unit.classpath().size(),
          unit.classpath().size() == 1 ? "y" : "ies");
      for (Path root : unit.sourceRoots()) {
        out.println("      " + workspace.relativize(root));
      }
    }
    if (!workspace.diagnostics().isEmpty()) {
      out.println();
      out.println("diagnostics:");
      workspace.diagnostics().forEach(d -> out.println("  - " + d));
    }
    out.flush();
  }

  private void printWorkspaceJson(Workspace workspace, PrintWriter out) {
    out.println("{");
    out.printf("  \"repoRoot\": \"%s\",%n", escape(workspace.repoRoot().toString()));
    out.printf("  \"buildSystem\": \"%s\",%n", workspace.buildSystem());
    out.println("  \"units\": [");
    List<SourceUnit> units = workspace.units();
    for (int i = 0; i < units.size(); i++) {
      SourceUnit unit = units.get(i);
      out.printf("    {\"name\": \"%s\", \"buildSystem\": \"%s\", \"release\": %d, "
              + "\"releaseDetected\": %b, \"files\": %d, \"sourceRoots\": [%s]}%s%n",
          escape(unit.name()), unit.buildSystem(), unit.release(), unit.releaseDetected(),
          unit.files().size(), jsonPaths(workspace, unit.sourceRoots()),
          i < units.size() - 1 ? "," : "");
    }
    out.println("  ],");
    out.printf("  \"diagnostics\": [%s]%n", jsonStrings(workspace.diagnostics()));
    out.println("}");
    out.flush();
  }

  private static String jsonPaths(Workspace workspace, List<Path> paths) {
    return jsonStrings(paths.stream().map(workspace::relativize).toList());
  }

  private static String jsonStrings(List<String> values) {
    StringBuilder sb = new StringBuilder(values.size() * 24);
    for (String value : values) {
      if (sb.length() > 0) {
        sb.append(", ");
      }
      sb.append('"').append(escape(value)).append('"');
    }
    return sb.toString();
  }

  private static String escape(String text) {
    return text.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  private int explainRule(List<Rule> rules, PrintWriter out) {
    for (Rule rule : rules) {
      if (rule.id().value().equals(explain)) {
        out.println(rule.id() + " [" + rule.pack().id() + ", " + rule.defaultSeverity() + "]");
        out.println();
        out.println(rule.description());
        out.println();
        out.println("What is wrong: " + rule.explanation());
        out.println();
        out.println("How to fix:    " + rule.fix());
        return 0;
      }
    }
    out.println("Unknown rule id: " + explain);
    return 2;
  }

  /** Emits the rule catalog grouped by pack as a Markdown table, generated from metadata. */
  private void printCatalog(List<Rule> rules, PrintWriter out) {
    out.println("# Codekoll rule catalog");
    out.println();
    out.println("Generated from rule metadata — " + rules.size() + " rules.");
    out.println();
    Map<RulePack, List<Rule>> byPack = new EnumMap<>(RulePack.class);
    for (Rule rule : rules) {
      byPack.computeIfAbsent(rule.pack(), k -> new ArrayList<>()).add(rule);
    }
    for (var entry : byPack.entrySet()) {
      out.println("## " + entry.getKey().id() + " (" + entry.getValue().size() + ")");
      out.println();
      out.println("| Rule | Severity | What is wrong |");
      out.println("|------|----------|---------------|");
      for (Rule rule : entry.getValue()) {
        out.printf("| `%s` | %s | %s |%n",
            rule.id(), rule.defaultSeverity(), rule.description());
      }
      out.println();
    }
  }

  private int exitCode(AnalysisResult result, Settings settings) {
    int gate = attributionGate(result, settings);
    return gate != 0 ? gate : findingsExitCode(result, settings);
  }

  /** CLI-SPEC section 6: exit 2 when coverage is below the threshold, or under --strict. */
  private int attributionGate(AnalysisResult result, Settings settings) {
    int threshold = settings.integer("report.min-attribution", minAttribution, 0);
    int coverage = result.attribution().coveragePercent();
    if (threshold > 0 && coverage < threshold) {
      warn("type-check coverage " + coverage + " % is below --min-attribution " + threshold);
      return 2;
    }
    if (strict && !result.attribution().complete()) {
      warn("--strict: " + coverage + " % of files type-checked, not all");
      return 2;
    }
    if (strict && !result.ruleFailures().isEmpty()) {
      warn("--strict: " + result.ruleFailures().size() + " rule failure(s)");
      return 2;
    }
    return 0;
  }

  private int findingsExitCode(AnalysisResult result, Settings settings) {
    return switch (settings.string("report.fail-on", failOn, "error")) {
      case "never" -> 0;
      case "warning" -> result.findings().stream()
          .anyMatch(f -> f.severity() != Severity.INFO) ? 1 : 0;
      default -> result.hasErrors() ? 1 : 0;
    };
  }

  /** Stderr, so that {@code --output} keeps carrying nothing but the report. */
  @SuppressWarnings("PMD.SystemPrintln")
  private void warn(String message) {
    if (verbose || !message.contains("no codekoll.toml")) {
      System.err.println(message);
    }
  }

  public static void main(String[] args) {
    System.exit(new CommandLine(new Main()).execute(args));
  }

  static final class Version implements CommandLine.IVersionProvider {
    @Override
    public String[] getVersion() {
      return new String[] {"codekoll " + version()};
    }
  }
}
