package io.codekoll.engine;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.Trees;
import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.api.SourceKind;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * Runs the system {@code javac} over source files up to the {@code analyze} phase (fully
 * attributed trees) and dispatches every enabled rule over each compilation unit.
 *
 * <p>Files that fail attribution are reported as skipped, not analyzed, and counted in the result's
 * {@link Attribution} together with the packages and classes their errors name. A rule that
 * throws is recorded as a rule failure and analysis continues.
 */
public final class CompilationDriver {

  private final List<String> options;

  /**
   * @param release the {@code --release} value passed to javac
   * @param classpath user classpath for type resolution of dependencies; empty for none
   */
  public CompilationDriver(int release, String classpath) {
    this(release, classpath, List.of());
  }

  /**
   * @param release the {@code --release} value passed to javac
   * @param classpath user classpath for type resolution of dependencies; empty for none
   * @param sourcePath source roots javac may read to resolve a type no analyzed file declares, such
   *     as a sibling module of an unbuilt reactor; those files are attributed on demand but never
   *     analyzed, so they produce no findings
   */
  public CompilationDriver(int release, String classpath, List<Path> sourcePath) {
    // -Xmaxerrs: javac reports at most 100 errors by default and drops the rest, so a file whose
    // only error came after the cap would look clean and be analyzed with unresolved types.
    List<String> opts = new ArrayList<>(List.of("--release", Integer.toString(release),
        "-proc:none", "-nowarn", "-Xmaxerrs", Integer.toString(Integer.MAX_VALUE)));
    if (!classpath.isEmpty()) {
      opts.add("-classpath");
      opts.add(classpath);
    }
    if (!sourcePath.isEmpty()) {
      opts.add("-sourcepath");
      opts.add(sourcePath.stream().map(Path::toString)
          .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
      // Attribute source-path files without writing class files for them.
      opts.add("-implicit:none");
    }
    this.options = List.copyOf(opts);
  }

  /**
   * Collects {@code .java} files under the given roots (files are taken as-is) and analyzes them,
   * without telling rules which files are tests: every unit is {@link SourceKind#UNKNOWN}.
   */
  public AnalysisResult analyzePaths(List<Path> roots, List<Rule> rules) {
    return analyzePaths(roots, List.of(), rules, false);
  }

  /**
   * As {@link #analyzePaths(List, List)}, with the workspace's test source roots: a file under one
   * of them is {@link SourceKind#TEST}, any other file is {@link SourceKind#MAIN}.
   */
  public AnalysisResult analyzePaths(List<Path> roots, List<Path> testRoots, List<Rule> rules) {
    return analyzePaths(roots, testRoots, rules, true);
  }

  private AnalysisResult analyzePaths(List<Path> roots, List<Path> testRoots, List<Rule> rules,
      boolean sourceKindKnown) {
    List<Path> sources = new ArrayList<>();
    for (Path root : roots) {
      if (Files.isRegularFile(root)) {
        sources.add(root);
      } else {
        try (Stream<Path> walk = Files.walk(root)) {
          walk.filter(p -> p.toString().endsWith(".java"))
              .filter(p -> {
                Path name = p.getFileName();
                return name != null && !"module-info.java".equals(name.toString());
              })
              .forEach(sources::add);
        } catch (IOException e) {
          throw new UncheckedIOException("Cannot walk " + root, e);
        }
      }
    }
    JavaCompiler compiler = systemCompiler();
    try (StandardJavaFileManager fm =
        compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
      fm.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(tempClassOutput()));
      Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(sources);
      List<JavaFileObject> list = new ArrayList<>();
      units.forEach(list::add);
      List<Path> normalisedTestRoots = testRoots.stream().map(Path::toAbsolutePath).toList();
      return analyze(compiler, fm, list, rules,
          path -> sourceKind(path, normalisedTestRoots, sourceKindKnown));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Analyzes pre-built file objects (used by the fixture test harness). Source kind is
   * {@link SourceKind#UNKNOWN}: an in-memory fixture has no build to classify it.
   */
  public AnalysisResult analyzeFileObjects(List<? extends JavaFileObject> files,
      List<Rule> rules) {
    JavaCompiler compiler = systemCompiler();
    try (StandardJavaFileManager fm =
        compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
      fm.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(tempClassOutput()));
      return analyze(compiler, fm, files, rules, path -> SourceKind.UNKNOWN);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SourceKind sourceKind(Path path, List<Path> testRoots, boolean known) {
    if (!known) {
      return SourceKind.UNKNOWN;
    }
    Path absolute = path.toAbsolutePath();
    return testRoots.stream().anyMatch(absolute::startsWith) ? SourceKind.TEST : SourceKind.MAIN;
  }

  private AnalysisResult analyze(JavaCompiler compiler, StandardJavaFileManager fm,
      List<? extends JavaFileObject> files, List<Rule> rules,
      java.util.function.Function<Path, SourceKind> sourceKinds) throws IOException {
    if (files.isEmpty()) {
      return new AnalysisResult(List.of(), Map.of(), List.of(), Attribution.empty());
    }
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    JavacTask task = (JavacTask) compiler.getTask(
        null, fm, diagnostics, options, null, files);
    Iterable<? extends CompilationUnitTree> units = task.parse();
    // Everything reported so far came from the parser: those files have a syntax error.
    int parseDiagnostics = diagnostics.getDiagnostics().size();
    task.analyze();

    Map<Path, String> skipped = new LinkedHashMap<>();
    Map<URI, String> errorsBySource = new HashMap<>();
    Map<URI, Set<String>> unresolvedBySource = new HashMap<>();
    Map<URI, Attribution.Cause> causeBySource = new HashMap<>();
    List<Diagnostic<? extends JavaFileObject>> reported = diagnostics.getDiagnostics();
    for (int i = 0; i < reported.size(); i++) {
      Diagnostic<? extends JavaFileObject> d = reported.get(i);
      if (d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null) {
        URI source = d.getSource().toUri();
        errorsBySource.putIfAbsent(source, d.getLineNumber() + ": " + d.getMessage(Locale.ROOT));
        Attribution.Cause cause = i < parseDiagnostics ? Attribution.Cause.SYNTAX_ERROR
            : UnresolvedNames.isMissingSymbol(d) ? Attribution.Cause.MISSING_SYMBOL
            : Attribution.Cause.OTHER;
        // The first cause in enum order wins: a file that does not parse is a syntax error.
        causeBySource.merge(source, cause, (a, b) -> a.compareTo(b) <= 0 ? a : b);
        String missing = UnresolvedNames.of(d);
        if (missing != null) {
          unresolvedBySource.computeIfAbsent(source, k -> new HashSet<>()).add(missing);
        }
      }
    }

    Trees trees = Trees.instance(task);
    Types types = task.getTypes();
    Elements elements = task.getElements();

    List<Finding> findings = new ArrayList<>();
    List<String> ruleFailures = new ArrayList<>();
    Map<String, Integer> unresolved = new HashMap<>();
    Map<Attribution.Cause, Integer> causes = new EnumMap<>(Attribution.Cause.class);
    int discovered = 0;
    for (CompilationUnitTree unit : units) {
      discovered++;
      URI uri = unit.getSourceFile().toUri();
      Path path = pathOf(unit.getSourceFile());
      String error = errorsBySource.get(uri);
      if (error != null) {
        skipped.put(path, error);
        causes.merge(causeBySource.getOrDefault(uri, Attribution.Cause.OTHER), 1, Integer::sum);
        // Counted per file, not per error: the footer's number is how many files a missing
        // dependency cost, and one file importing three classes from it cost one.
        unresolvedBySource.getOrDefault(uri, Set.of())
            .forEach(name -> unresolved.merge(name, 1, Integer::sum));
        continue;
      }
      String erroneous = ErroneousTypes.first(unit, trees);
      if (erroneous != null) {
        skipped.put(path, "uses a type that does not resolve: " + erroneous);
        causes.merge(Attribution.Cause.MISSING_SYMBOL, 1, Integer::sum);
        continue;
      }
      SuppressionFilter filter = SuppressionFilter.forUnit(unit);
      FindingSink sink = new FindingSink(findings, filter);
      SourceKind kind = sourceKinds.apply(path);
      for (Rule rule : rules) {
        scanGuarded(rule, unit, trees, types, elements, sink, path, ruleFailures, kind);
      }
    }
    findings.sort(Comparator.comparing((Finding f) -> f.file().toString())
        .thenComparingLong(Finding::line)
        .thenComparingLong(Finding::column)
        .thenComparing(f -> f.rule().value()));
    Attribution attribution =
        new Attribution(discovered, discovered - skipped.size(), unresolved, causes);
    return new AnalysisResult(List.copyOf(findings), skipped, List.copyOf(ruleFailures),
        attribution);
  }

  // Intentional broad catch: the engine's contract is that a crashing rule never aborts
  // the analysis of other rules/files — the crash is recorded and surfaced instead.
  @SuppressWarnings("PMD.AvoidCatchingGenericException")
  private static void scanGuarded(Rule rule, CompilationUnitTree unit, Trees trees, Types types,
      Elements elements, io.codekoll.api.FindingCollector sink, Path path,
      List<String> ruleFailures, SourceKind sourceKind) {
    try {
      rule.scan(unit, trees, types, elements, sink, sourceKind);
    } catch (RuntimeException e) {
      ruleFailures.add(rule.id() + " crashed on " + path + ": " + e);
    }
  }

  static Path pathOf(JavaFileObject file) {
    URI uri = file.toUri();
    if ("file".equals(uri.getScheme())) {
      return Path.of(uri);
    }
    String name = file.getName();
    return Path.of(name.startsWith("/") ? name.substring(1) : name);
  }

  private static JavaCompiler systemCompiler() {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    if (compiler == null) {
      throw new IllegalStateException("No system Java compiler: run codekoll on a JDK, not a JRE");
    }
    return compiler;
  }

  private static Path tempClassOutput() throws IOException {
    return Files.createTempDirectory("codekoll-classes");
  }

  /** Applies suppression, then appends to the shared list. */
  private record FindingSink(List<Finding> findings, SuppressionFilter filter)
      implements io.codekoll.api.FindingCollector {
    @Override
    public void report(Finding finding) {
      if (!filter.isSuppressed(finding)) {
        findings.add(finding);
      }
    }
  }
}
