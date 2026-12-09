package io.codekoll.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * {@code --resolve build} against the real build tools: a file that imports a library is not
 * type-checked by discovery and is once the build supplies the classpath.
 *
 * <p>Online ({@code --resolve-online}), because the CI runner's Maven cache need not hold the
 * dependency plugin. The library is jsr305, which is
 * on neither the test classpath (javac's fallback when discovery finds nothing) nor anywhere
 * discovery looks.
 * Gradle runs only where a {@code gradle} is on the PATH; elsewhere that test reports as skipped
 * by condition, which is not a pass.
 */
class BuildToolIntegrationTest {

  private static final String SOURCE = """
      package app;

      import javax.annotation.CheckForNull;

      public class App {
        @CheckForNull
        public String name() {
          return null;
        }
      }
      """;

  @TempDir
  Path repo;

  @TempDir
  Path work;

  private void source() throws IOException {
    Path file = repo.resolve("src/main/java/app/App.java");
    Files.createDirectories(file.getParent());
    Files.writeString(file, SOURCE, StandardCharsets.UTF_8);
  }

  /** What the CLI wrote to stderr in the last {@link #run}, so a failed assertion says why. */
  private String err = "";

  private int run(String... args) {
    String[] all = Stream.concat(Stream.of(args), Stream.of("--min-attribution", "100",
        "--repo", repo.toString(), "--output", work.resolve("out.txt").toString(),
        repo.toString())).toArray(String[]::new);
    // A cache of its own: the real tools run here, and their classpath must not land in the
    // user cache of whoever runs the tests.
    CommandLine command = new CommandLine(
        new Main(new SystemProcessRunner(), new ConsoleConfirmation(), work.resolve("cache")));
    StringWriter captured = new StringWriter();
    command.setErr(new PrintWriter(captured, true));
    int exit = command.execute(all);
    err = captured.toString();
    return exit;
  }

  private List<Path> tree() throws IOException {
    try (Stream<Path> walk = Files.walk(repo)) {
      return walk.sorted().toList();
    }
  }

  @Test
  void mavenSuppliesTheClasspathDiscoveryCannot() throws IOException {
    source();
    Files.writeString(repo.resolve("pom.xml"), """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>t</groupId><artifactId>app</artifactId><version>1</version>
          <properties><maven.compiler.release>21</maven.compiler.release></properties>
          <dependencies>
            <dependency>
              <groupId>com.google.code.findbugs</groupId><artifactId>jsr305</artifactId>
              <version>3.0.2</version>
            </dependency>
          </dependencies>
        </project>
        """, StandardCharsets.UTF_8);
    List<Path> before = tree();

    assertEquals(2, run(), "discover cannot see jsr305, so coverage is below 100 %");
    assertEquals(0, run("--resolve", "build", "--resolve-online"), () -> err);
    assertEquals(before, tree(), "codekoll and the build tool wrote nothing into the repo");
  }

  @Test
  @EnabledIf("gradleOnPath")
  void gradleSuppliesTheClasspathDiscoveryCannot() throws IOException {
    source();
    Files.writeString(repo.resolve("settings.gradle"), "rootProject.name = 'app'\n",
        StandardCharsets.UTF_8);
    Files.writeString(repo.resolve("build.gradle"), """
        plugins { id 'java' }
        repositories { mavenCentral() }
        dependencies { implementation 'com.google.code.findbugs:jsr305:3.0.2' }
        """, StandardCharsets.UTF_8);
    List<Path> before = tree();

    assertEquals(2, run(), "discover cannot see jsr305, so coverage is below 100 %");
    assertEquals(0, run("--resolve", "build", "--resolve-online"), () -> err);
    assertEquals(before, tree(), "codekoll and the build tool wrote nothing into the repo");
  }

  static boolean gradleOnPath() {
    String path = System.getenv("PATH");
    if (path == null) {
      return false;
    }
    for (String dir : path.split(File.pathSeparator, -1)) {
      for (String name : List.of("gradle", "gradle.bat", "gradle.cmd", "gradle.exe")) {
        if (!dir.isBlank() && Files.isRegularFile(Path.of(dir.strip(), name))) {
          return true;
        }
      }
    }
    return false;
  }
}
