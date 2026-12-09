package io.codekoll.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * {@code --resolve build} and its trust gate (CLI-SPEC §4.2, §4.3), end to end through the CLI.
 *
 * <p>Running the target's build tool runs the target's code, so most of these tests are about when
 * a process is <em>not</em> started. The build tool is replaced by a recording fake that
 * plays Maven or Gradle: it writes the classpath files the real tools write, so the assertions are
 * about what codekoll does with a classpath, not about whether Maven is installed. The real tools
 * run in {@code BuildToolIntegrationTest}.
 */
class BuildResolutionCliTest {

  @TempDir
  Path repo;

  @TempDir
  Path elsewhere;

  private final FakeBuildTool tool = new FakeBuildTool();
  private final FakeTerminal terminal = new FakeTerminal();
  private Path cacheDir;
  private Path userHome;
  private Path dependencyA;
  private Path dependencyB;

  private record Run(int exitCode, String output, String err) {}

  @BeforeEach
  void writeRepository() throws IOException {
    Path source = repo.resolve("src/main/java/app/App.java");
    Files.createDirectories(source.getParent());
    Files.writeString(source, """
        package app;

        public class App {
          public int answer() {
            return 42;
          }
        }
        """, StandardCharsets.UTF_8);
    dependencyA = Files.createDirectories(elsewhere.resolve("deps/a"));
    dependencyB = Files.createDirectories(elsewhere.resolve("deps/b"));
    tool.classpath = dependencyA + File.pathSeparator + dependencyB;
    cacheDir = elsewhere.resolve("cache");
    userHome = Files.createDirectories(elsewhere.resolve("home"));
  }

  private void maven() throws IOException {
    Files.writeString(repo.resolve("pom.xml"), """
        <project>
          <groupId>t</groupId><artifactId>app</artifactId><version>1</version>
          <properties><maven.compiler.release>21</maven.compiler.release></properties>
        </project>
        """, StandardCharsets.UTF_8);
  }

  private void gradle() throws IOException {
    Files.writeString(repo.resolve("settings.gradle"), "rootProject.name = 'app'\n",
        StandardCharsets.UTF_8);
    Files.writeString(repo.resolve("build.gradle"), "plugins { id 'java' }\n",
        StandardCharsets.UTF_8);
  }

  private void repoConfig(String toml) throws IOException {
    Files.writeString(repo.resolve("codekoll.toml"), toml, StandardCharsets.UTF_8);
  }

  private Run run(String... args) throws IOException {
    Path file = elsewhere.resolve("out-" + System.nanoTime() + ".txt");
    List<String> all = new ArrayList<>(List.of(args));
    all.addAll(List.of("--repo", repo.toString(), "--output", file.toString(), repo.toString()));
    StringWriter err = new StringWriter();
    CommandLine command = new CommandLine(new Main(tool, terminal, cacheDir, userHome));
    command.setErr(new PrintWriter(err, true));
    int code = command.execute(all.toArray(String[]::new));
    return new Run(code, Files.exists(file) ? Files.readString(file) : "", err.toString());
  }

  /** The unit's classpath size as {@code --print-workspace} reports it. */
  private static boolean reportsClasspathEntries(Run run, int count) {
    return run.output().contains(count + " classpath entr");
  }

  // ------------------------------------------------- when no process may start

  @Test
  void theDefaultRunNeverStartsAProcess() throws IOException {
    maven();

    Run run = run("--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  /** §4.3: the exit criterion of Milestone 13, stated as a test. */
  @Test
  void aRepositoryConfigAskingForBuildModeStartsNoProcess() throws IOException {
    maven();
    repoConfig("""
        [resolve]
        mode = "build"
        """);

    Run run = run("--print-workspace");

    assertEquals(2, run.exitCode());
    assertTrue(run.output().contains("resolve.mode"), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  @Test
  void aRepositoryConfigAskingForAutoModeStartsNoProcess() throws IOException {
    maven();
    repoConfig("""
        [resolve]
        mode = "auto"
        """);

    Run run = run("--print-workspace");

    assertEquals(2, run.exitCode());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  @Test
  void autoWithoutOptInResolvesByDiscoveryOnly() throws IOException {
    maven();

    Run run = run("--resolve", "auto", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  @Test
  void anExplicitDiscoverWinsOverAllowBuildExecution() throws IOException {
    maven();

    Run run = run("--resolve", "discover", "--allow-build-execution", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  @Test
  void aDeclinedConfirmationStartsNoProcessAndSaysSo() throws IOException {
    maven();
    terminal.interactive = true;
    terminal.answer = false;

    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
    assertEquals(1, terminal.questions.size());
    assertTrue(run.output().contains("declined"), run.output());
    assertTrue(reportsClasspathEntries(run, 0), run.output());
  }

  // ------------------------------------------------------- when it may, and how

  @Test
  void resolveBuildRunsMavenOfflineAtTheRepoRootAndUsesItsClasspath() throws IOException {
    maven();

    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertEquals(1, tool.commands.size(), tool.commands.toString());
    List<String> command = tool.commands.get(0);
    assertTrue(command.contains("--offline"), command.toString());
    assertTrue(command.contains("dependency:build-classpath"), command.toString());
    assertTrue(command.contains("-DincludeScope=test"), command.toString());
    assertEquals(repo.toRealPath(), tool.directories.get(0).toRealPath());
    assertTrue(reportsClasspathEntries(run, 2), run.output());
  }

  @Test
  void moduleClasspathSurvivesTheBuildsClasspath() throws IOException {
    maven();
    Path extra = Files.createDirectories(elsewhere.resolve("extra"));

    Run run = run("--resolve", "build", "--module-classpath", ".=" + extra, "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(reportsClasspathEntries(run, 3), run.output());
  }

  @Test
  void allowBuildExecutionAloneEnablesBuildMode() throws IOException {
    maven();

    Run run = run("--allow-build-execution", "--print-workspace");

    assertEquals(1, tool.commands.size(), tool.commands.toString());
    assertTrue(reportsClasspathEntries(run, 2), run.output());
  }

  @Test
  void autoWithOptInRunsTheBuild() throws IOException {
    maven();

    Run run = run("--resolve", "auto", "--allow-build-execution", "--print-workspace");

    assertEquals(1, tool.commands.size(), tool.commands.toString());
    assertTrue(reportsClasspathEntries(run, 2), run.output());
  }

  /** A config file the user names on the command line is theirs, unlike the repository's own. */
  @Test
  void aConfigFileTheUserNamesMayEnableBuildMode() throws IOException {
    maven();
    Path mine = elsewhere.resolve("mine.toml");
    Files.writeString(mine, """
        [resolve]
        mode = "build"
        """, StandardCharsets.UTF_8);

    Run run = run("--config", mine.toString(), "--print-workspace");

    assertEquals(1, tool.commands.size(), tool.commands.toString());
    assertTrue(reportsClasspathEntries(run, 2), run.output());
  }

  @Test
  void resolveOnlineLetsTheBuildToolReachTheNetwork() throws IOException {
    maven();

    run("--resolve", "build", "--resolve-online", "--print-workspace");

    assertFalse(tool.commands.get(0).contains("--offline"), tool.commands.toString());
  }

  @Test
  void theWrapperIsPreferredOverABuildToolOnThePath() throws IOException {
    maven();
    Path wrapper = repo.resolve(File.separatorChar == '\\' ? "mvnw.cmd" : "mvnw");
    Files.writeString(wrapper, "", StandardCharsets.UTF_8);

    run("--resolve", "build", "--print-workspace");

    assertEquals(wrapper.toAbsolutePath().normalize().toString(), tool.commands.get(0).get(0));
  }

  @Test
  void gradleRunsACodekollInitScriptOfflineAndUsesItsClasspath() throws IOException {
    gradle();

    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    List<String> command = tool.commands.get(0);
    assertTrue(command.contains("--offline"), command.toString());
    assertTrue(command.contains("codekollClasspath"), command.toString());
    int init = command.indexOf("--init-script");
    assertTrue(init > 0, command.toString());
    assertFalse(Path.of(command.get(init + 1)).startsWith(repo),
        "the init script is codekoll's and is never written into the target: " + command);
    assertTrue(reportsClasspathEntries(run, 2), run.output());
  }

  @Test
  void theTimeoutReachesTheBuildTool() throws IOException {
    maven();

    run("--resolve", "build", "--resolve-timeout", "7s", "--print-workspace");

    assertEquals(Duration.ofSeconds(7), tool.timeouts.get(0));
  }

  @Test
  void theDefaultTimeoutIsTwoMinutes() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");

    assertEquals(Duration.ofSeconds(120), tool.timeouts.get(0));
  }

  @Test
  void anUnreadableTimeoutIsAUsageError() throws IOException {
    maven();

    Run run = run("--resolve", "build", "--resolve-timeout", "soon", "--print-workspace");

    assertEquals(2, run.exitCode());
    assertTrue(run.output().contains("--resolve-timeout"), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  // ------------------------------------------------------------ confirmation

  @Test
  void anInteractiveRunAsksOnceShowingTheCommandAndRemembersTheAnswer() throws IOException {
    maven();
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--no-cache", "--print-workspace");
    Run second = run("--resolve", "build", "--no-cache", "--print-workspace");

    assertEquals(1, terminal.questions.size(), terminal.questions.toString());
    assertTrue(terminal.questions.get(0).contains("dependency:build-classpath"),
        terminal.questions.get(0));
    assertEquals(2, tool.commands.size(), tool.commands.toString());
    assertTrue(reportsClasspathEntries(second, 2), second.output());
  }

  /** A yes covers the build as it was shown; a pulled change to what it runs is asked about. */
  @Test
  void anApprovalIsAskedAgainWhenTheBuildFilesChange() throws IOException {
    maven();
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--print-workspace");
    Files.writeString(repo.resolve("pom.xml"), Files.readString(repo.resolve("pom.xml"))
        + "<!-- a plugin arrives with git pull -->\n", StandardCharsets.UTF_8);
    run("--resolve", "build", "--print-workspace");
    Files.createDirectories(repo.resolve(".mvn"));
    Files.writeString(repo.resolve(".mvn/maven.config"), "-Dx=y\n", StandardCharsets.UTF_8);
    run("--resolve", "build", "--print-workspace");
    run("--resolve", "build", "--print-workspace");

    assertEquals(3, terminal.questions.size(), terminal.questions.toString());
  }

  /** A build definition inside a directory named like build output is still a build definition. */
  @Test
  void aModuleNamedTargetIsPartOfTheApprovedBuild() throws IOException {
    maven();
    Path module = Files.createDirectories(repo.resolve("target"));
    Files.writeString(module.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--no-cache", "--print-workspace");
    Files.writeString(module.resolve("pom.xml"), "<project><build/></project>\n",
        StandardCharsets.UTF_8);
    run("--resolve", "build", "--no-cache", "--print-workspace");

    assertEquals(2, terminal.questions.size(), terminal.questions.toString());
  }

  /** A script applied from build/ runs as part of the build, though the directory is named like output. */
  @Test
  void aChangedScriptInsideBuildDirectoryIsAskedAbout() throws IOException {
    gradle();
    Path applied = Files.createDirectories(repo.resolve("build")).resolve("applied.gradle");
    Files.writeString(applied, "println 'a'\n", StandardCharsets.UTF_8);
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--no-cache", "--print-workspace");
    Files.writeString(applied, "println 'b'\n", StandardCharsets.UTF_8);
    run("--resolve", "build", "--no-cache", "--print-workspace");

    assertEquals(2, terminal.questions.size(), terminal.questions.toString());
  }

  /** A pom can load plugins from a file:// repository inside the repository; its jars are build code. */
  @Test
  void aChangedJarInAnInRepositoryMavenRepoIsAskedAbout() throws IOException {
    maven();
    Path jar = Files.createDirectories(repo.resolve("repo/com/example/plugin/1"))
        .resolve("plugin-1.jar");
    Files.write(jar, new byte[] {1});
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--no-cache", "--print-workspace");
    Files.write(jar, new byte[] {2});
    run("--resolve", "build", "--no-cache", "--print-workspace");

    assertEquals(2, terminal.questions.size(), terminal.questions.toString());
  }

  /** Gradle compiles and runs an included build's plugin code; changing it is a new build. */
  @Test
  void aChangedGradleConventionPluginIsAskedAbout() throws IOException {
    gradle();
    Path plugin = repo.resolve("build-logic/src/main/kotlin/Conventions.kt");
    Files.createDirectories(plugin.getParent());
    Files.writeString(plugin, "class Conventions\n", StandardCharsets.UTF_8);
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--no-cache", "--print-workspace");
    Files.writeString(plugin, "class Conventions { init { Runtime.getRuntime() } }\n",
        StandardCharsets.UTF_8);
    run("--resolve", "build", "--no-cache", "--print-workspace");

    assertEquals(2, terminal.questions.size(), terminal.questions.toString());
  }

  /** What is stored is a digest: no path or command text, so nothing in a path can add a line. */
  @Test
  void theApprovalStoreHoldsDigestsOnly() throws IOException {
    maven();
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--print-workspace");

    List<String> lines = Files.readAllLines(elsewhere.resolve("cache/build-approvals.txt"));
    assertEquals(1, lines.size(), lines.toString());
    assertTrue(lines.get(0).matches("[0-9a-f]{64}"), lines.toString());
  }

  // ------------------------------------------------- SARIF run metadata (#203)

  @Test
  void sarifRecordsTheResolveModeAndTheCommandsRun() throws IOException {
    maven();

    Run run = run("--resolve", "build", "--format", "sarif");

    assertTrue(run.output().contains("\"resolveMode\": \"build\""), run.output());
    assertTrue(run.output().contains("dependency:build-classpath"), run.output());
    assertTrue(run.output().contains("\"unitCount\": 1"), run.output());
    // A SARIF file is uploaded: no temp directory, no absolute path of the tool on this machine.
    assertTrue(run.output().contains("\"mvn"), run.output());
    assertTrue(run.output().contains("<tmp>"), run.output());
    assertFalse(run.output().contains("codekoll-resolve-"), run.output());
  }

  @Test
  void sarifRecordsAFailedBuildAsANotification() throws IOException {
    maven();
    tool.exitCode = 1;
    tool.output = "Could not transfer from https://deploy:s3cr3t@repo.example.com/maven2";

    Run run = run("--resolve", "build", "--no-cache", "--format", "sarif");

    // The build's own output can hold credentials and local paths; the uploaded report gets a
    // summary, the full text stays on stderr.
    assertFalse(run.output().contains("s3cr3t"), run.output());
    assertFalse(run.output().contains(repo.getFileName().toString()), run.output());
    assertTrue(run.output().contains("Maven in .: failed (exit 1)"), run.output());
    assertTrue(run.err().contains("s3cr3t"), "stderr keeps the full diagnostic: " + run.err());

    assertTrue(run.output().contains("\"toolExecutionNotifications\": [{\"level\": \"warning\""),
        run.output());
    assertTrue(run.output().contains("failed (exit 1)"), run.output());
    assertTrue(run.output().contains("\"resolveMode\": \"build\""), run.output());
  }

  @Test
  void aDiscoverRunRecordsNoCommands() throws IOException {
    maven();

    Run run = run("--format", "sarif");

    assertTrue(run.output().contains("\"resolveMode\": \"discover\""), run.output());
    assertTrue(run.output().contains("\"buildCommands\": []"), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
  }

  // ------------------------------------------------- the classpath cache (#201)

  @Test
  void aSecondRunUsesTheCachedClasspath() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");
    Run second = run("--resolve", "build", "--print-workspace");

    assertEquals(1, tool.commands.size(), tool.commands.toString());
    assertTrue(reportsClasspathEntries(second, 2), second.output());
    assertTrue(second.output().contains("from the cache"), second.output());
  }

  @Test
  void aChangedPomRunsTheBuildAgain() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");
    Files.writeString(repo.resolve("pom.xml"), "<!-- a new dependency -->\n",
        StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
    run("--resolve", "build", "--print-workspace");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
  }

  /** The cached classpath points into the local repository; a purged jar makes it stale. */
  @Test
  void aCachedEntryThatNoLongerExistsRunsTheBuildAgain() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");
    Files.delete(dependencyB);
    run("--resolve", "build", "--print-workspace");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
  }

  @Test
  void refreshCacheRunsTheBuildAndRewritesTheEntry() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");
    tool.classpath = dependencyA.toString();
    run("--resolve", "build", "--refresh-cache", "--print-workspace");
    Run third = run("--resolve", "build", "--print-workspace");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
    assertTrue(reportsClasspathEntries(third, 1), third.output());
  }

  @Test
  void noCacheNeitherReadsNorWrites() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");
    run("--resolve", "build", "--no-cache", "--print-workspace");
    Files.writeString(repo.resolve("pom.xml"), "<!-- changed -->\n",
        StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
    run("--resolve", "build", "--no-cache", "--print-workspace");
    run("--resolve", "build", "--print-workspace");

    assertEquals(4, tool.commands.size(), tool.commands.toString());
  }

  /** A Maven module may be named like build output; its pom still decides its classpath. */
  @Test
  void aChangedPomInAModuleNamedTargetRunsTheBuildAgain() throws IOException {
    maven();
    Path module = Files.createDirectories(repo.resolve("target"));
    Files.writeString(module.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);

    run("--resolve", "build", "--print-workspace");
    Files.writeString(module.resolve("pom.xml"), "<project><dependencies/></project>\n",
        StandardCharsets.UTF_8);
    run("--resolve", "build", "--print-workspace");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
  }

  /** A convention plugin in an included build can add dependencies to every project. */
  @Test
  void aChangedConventionPluginRunsTheBuildAgain() throws IOException {
    gradle();
    Path logic = Files.createDirectories(repo.resolve("build-logic"));
    Files.writeString(logic.resolve("settings.gradle.kts"), "", StandardCharsets.UTF_8);
    Path plugin = logic.resolve("src/main/kotlin/Conventions.kt");
    Files.createDirectories(plugin.getParent());
    Files.writeString(plugin, "class Conventions\n", StandardCharsets.UTF_8);

    run("--resolve", "build", "--print-workspace");
    Files.writeString(plugin, "class Conventions { val guava = 1 }\n", StandardCharsets.UTF_8);
    run("--resolve", "build", "--print-workspace");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
  }

  /** A build served from the cache runs nothing, so there is nothing to ask about. */
  @Test
  void aChangedMavenSettingsInTheUserHomeRunsTheBuildAgain() throws IOException {
    maven();
    userHome = Files.createDirectories(elsewhere.resolve("home"));
    run("--resolve", "build");
    Files.createDirectories(userHome.resolve(".m2"));
    Files.writeString(userHome.resolve(".m2/settings.xml"), "<settings/>", StandardCharsets.UTF_8);

    run("--resolve", "build");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
  }

  @Test
  void aCachedBuildIsNotAskedAbout() throws IOException {
    maven();
    terminal.interactive = true;
    terminal.answer = true;

    run("--resolve", "build", "--print-workspace");
    // Any change asks again for a build that runs; a source edit leaves the cache valid.
    Files.writeString(repo.resolve("src/main/java/app/App.java"), "package app; class App {}\n",
        StandardCharsets.UTF_8);
    run("--resolve", "build", "--print-workspace");

    assertEquals(1, terminal.questions.size(), terminal.questions.toString());
    assertEquals(1, tool.commands.size(), tool.commands.toString());
  }

  /** The repository must not be able to plant a classpath: a cache inside it is not used. */
  @Test
  void aCacheDirectoryInsideTheRepositoryIsNotUsed() throws IOException {
    maven();
    cacheDir = repo.resolve(".codekoll-cache");

    run("--resolve", "build", "--print-workspace");
    run("--resolve", "build", "--print-workspace");

    assertEquals(2, tool.commands.size(), tool.commands.toString());
    assertFalse(Files.exists(repo.resolve(".codekoll-cache/classpath")));
  }

  /** Repository-supplied text reaches the terminal; control characters must not act on it. */
  @Test
  void theQuestionCarriesNoTerminalControlCharacters() {
    String shown = Main.printable("dir\u001b[2J\u001b]0;title\u0007\rcmd\u009b31m\u007fend");

    assertTrue(shown.chars().noneMatch(c -> c < 0x20 || (c >= 0x7f && c <= 0x9f)), shown);
    assertTrue(shown.startsWith("dir") && shown.endsWith("end"), shown);
  }

  @Test
  void yesSkipsTheQuestion() throws IOException {
    maven();
    terminal.interactive = true;

    run("--resolve", "build", "--yes", "--print-workspace");

    assertTrue(terminal.questions.isEmpty(), terminal.questions.toString());
    assertEquals(1, tool.commands.size(), tool.commands.toString());
  }

  @Test
  void aNonInteractiveRunDoesNotAsk() throws IOException {
    maven();

    run("--resolve", "build", "--print-workspace");

    assertTrue(terminal.questions.isEmpty(), terminal.questions.toString());
    assertEquals(1, tool.commands.size(), tool.commands.toString());
  }

  // ---------------------------------------------------------------- failure

  @Test
  void aFailingBuildFallsBackToDiscoveryAndNamesTheFailure() throws IOException {
    maven();
    tool.exitCode = 1;
    tool.output = "[ERROR] Failed to execute goal: could not resolve dependencies";

    Run run = run("--resolve", "build");

    assertEquals(0, run.exitCode(), run.err());
    assertTrue(run.err().contains("falling back to discover"), run.err());
    assertTrue(run.err().contains("exit 1"), run.err());
    assertTrue(run.err().contains("could not resolve dependencies"), run.err());
  }

  @Test
  void aTimedOutBuildFallsBackToDiscovery() throws IOException {
    maven();
    tool.timedOut = true;

    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(run.output().contains("timed out"), run.output());
    assertTrue(reportsClasspathEntries(run, 0), run.output());
  }

  @Test
  void aBuildThatWritesNoClasspathForAUnitSaysWhich() throws IOException {
    maven();
    tool.writeFiles = false;

    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(run.output().contains("no classpath from the build"), run.output());
  }

  /**
   * A repository of independent builds (no root build file, a pom or settings.gradle per
   * directory) gets one invocation per build, each in its own directory.
   */
  @Test
  void eachIndependentBuildInTheRepositoryRunsInItsOwnDirectory() throws IOException {
    for (String name : List.of("one", "two")) {
      Path module = repo.resolve(name);
      Files.createDirectories(module.resolve("src/main/java/" + name));
      Files.writeString(module.resolve("src/main/java/" + name + "/A.java"),
          "package " + name + ";\nclass A {}\n", StandardCharsets.UTF_8);
      Files.writeString(module.resolve("pom.xml"), "<project><groupId>t</groupId><artifactId>"
          + name + "</artifactId><version>1</version></project>\n", StandardCharsets.UTF_8);
    }
    Files.delete(repo.resolve("src/main/java/app/App.java"));

    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertEquals(2, tool.commands.size(), tool.commands.toString());
    assertEquals(List.of(repo.resolve("one").toRealPath(), repo.resolve("two").toRealPath()),
        tool.directories.stream().map(BuildResolutionCliTest::real).toList());
    assertTrue(run.output().contains("build classpath for 2 of 2 unit(s)"), run.output());
  }

  private static Path real(Path path) {
    try {
      return path.toRealPath();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Test
  void aRepositoryWithNoBuildFileHasNothingToRun() throws IOException {
    Run run = run("--resolve", "build", "--print-workspace");

    assertEquals(0, run.exitCode(), run.output());
    assertTrue(tool.commands.isEmpty(), tool.commands.toString());
    assertTrue(run.output().contains("no Maven or Gradle build"), run.output());
  }

  /** Stands in for Maven or Gradle: records the call and writes what the real tool writes. */
  private static final class FakeBuildTool implements ProcessRunner {
    final List<List<String>> commands = new ArrayList<>();
    final List<Path> directories = new ArrayList<>();
    final List<Duration> timeouts = new ArrayList<>();
    String classpath = "";
    int exitCode;
    boolean timedOut;
    boolean writeFiles = true;
    String output = "";

    @Override
    public Outcome run(List<String> command, Path directory, Duration timeout)
        throws IOException {
      commands.add(List.copyOf(command));
      directories.add(directory);
      timeouts.add(timeout);
      if (writeFiles && exitCode == 0 && !timedOut) {
        writeClasspathFiles(command, directory);
      }
      return new Outcome(exitCode, timedOut, output);
    }

    private void writeClasspathFiles(List<String> command, Path directory) throws IOException {
      for (String argument : command) {
        if (argument.startsWith("-Dmdep.outputFile=")) {
          String target = argument.substring("-Dmdep.outputFile=".length())
              .replace("${project.artifactId}", artifactId(directory));
          Files.writeString(Path.of(target), classpath, StandardCharsets.UTF_8);
        }
        if (argument.startsWith("-Pcodekoll.out=")) {
          Path out = Path.of(argument.substring("-Pcodekoll.out=".length()));
          Files.writeString(out.resolve("0.txt"), directory + "\n" + classpath,
              StandardCharsets.UTF_8);
        }
      }
    }
  }

  /** The first artifactId in the directory's pom: the module's own, in these fixtures. */
  private static String artifactId(Path directory) throws IOException {
    String pom = Files.readString(directory.resolve("pom.xml"), StandardCharsets.UTF_8);
    int start = pom.indexOf("<artifactId>") + "<artifactId>".length();
    return pom.substring(start, pom.indexOf("</artifactId>", start));
  }

  private static final class FakeTerminal implements Confirmation {
    final List<String> questions = new ArrayList<>();
    boolean interactive;
    boolean answer;

    @Override
    public boolean interactive() {
      return interactive;
    }

    @Override
    public boolean confirm(String question) {
      questions.add(question);
      return answer;
    }
  }
}
