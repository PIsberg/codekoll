package io.codekoll.cli;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.workspace.BuildSystem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Inputs outside the build root that change what the build resolves (#206): a parent pom reached
 * through {@code <relativePath>}, and the user-level Maven and Gradle settings. Each must make a
 * cached classpath stale, as a change inside the build root already does.
 */
class ClasspathCacheTest {

  @TempDir
  Path work;

  private Path root;
  private Path home;
  private Path dependency;

  @BeforeEach
  void layout() throws IOException {
    root = Files.createDirectories(work.resolve("outer/app"));
    home = Files.createDirectories(work.resolve("home"));
    dependency = Files.createDirectories(work.resolve("deps/a"));
  }

  private static void write(Path file, String text) throws IOException {
    Files.createDirectories(file.getParent());
    Files.writeString(file, text, StandardCharsets.UTF_8);
  }

  private static String pom(String parent) {
    return "<project><modelVersion>4.0.0</modelVersion>" + parent
        + "<artifactId>a</artifactId></project>";
  }

  private ClasspathCache cache() {
    return new ClasspathCache(work.resolve("cache"), root, true, home, home.resolve(".gradle"));
  }

  private BuildClasspath.Plan plan(BuildSystem system) {
    String exe = system == BuildSystem.MAVEN ? "mvn" : "gradle";
    return new BuildClasspath.Plan(system, root, List.of(exe, "--offline"), work.resolve("tmp"),
        List.of());
  }

  /** Writes an entry, then reports whether it is still served after {@code change} runs. */
  private boolean servedAfter(BuildSystem system, Change change) throws IOException {
    cache().write(plan(system), Map.of(root, List.of(dependency)));
    assertTrue(cache().read(plan(system)).isPresent(), "the entry is served before the change");
    change.apply();
    return cache().read(plan(system)).isPresent();
  }

  private interface Change {
    void apply() throws IOException;
  }

  @Test
  void aChangedParentPomOneLevelUpIsAMiss() throws IOException {
    // No <relativePath> means ../pom.xml, Maven's default.
    write(root.resolve("pom.xml"), pom("<parent><groupId>g</groupId><artifactId>p</artifactId>"
        + "<version>1</version></parent>"));
    write(work.resolve("outer/pom.xml"), pom(""));

    assertFalse(servedAfter(BuildSystem.MAVEN,
        () -> write(work.resolve("outer/pom.xml"), pom("<!-- changed -->"))));
  }

  @Test
  void anExplicitRelativePathIsFollowedThroughTheWholeChain() throws IOException {
    write(root.resolve("pom.xml"), pom("<parent><artifactId>p</artifactId>"
        + "<relativePath>../../shared/parent</relativePath></parent>"));
    write(work.resolve("shared/parent/pom.xml"), pom("<parent><artifactId>gp</artifactId>"
        + "<relativePath>../grand/pom.xml</relativePath></parent>"));
    write(work.resolve("shared/grand/pom.xml"), pom(""));

    assertFalse(servedAfter(BuildSystem.MAVEN,
        () -> write(work.resolve("shared/grand/pom.xml"), pom("<!-- changed -->"))));
  }

  @Test
  void anEmptyRelativePathLooksUpTheRepositoryNotTheDirectoryAbove() throws IOException {
    write(root.resolve("pom.xml"), pom("<parent><artifactId>p</artifactId>"
        + "<relativePath/></parent>"));
    write(work.resolve("outer/pom.xml"), pom(""));

    assertTrue(servedAfter(BuildSystem.MAVEN,
        () -> write(work.resolve("outer/pom.xml"), pom("<!-- changed -->"))));
  }

  @Test
  void anExternalEntityInAPomIsNotExpanded() throws IOException {
    // Expanded, the entity would make the outside pom the parent, and changing it a miss.
    write(work.resolve("shared/parent/pom.xml"), pom(""));
    Path secret = work.resolve("secret.txt");
    write(secret, "../../shared/parent");
    write(root.resolve("pom.xml"), "<!DOCTYPE project [<!ENTITY p SYSTEM \"" + secret.toUri()
        + "\">]>" + pom("<parent><artifactId>p</artifactId><relativePath>&p;</relativePath>"
        + "</parent>"));

    assertTrue(servedAfter(BuildSystem.MAVEN,
        () -> write(work.resolve("shared/parent/pom.xml"), pom("<!-- changed -->"))));
  }

  @Test
  void aCreatedMavenSettingsFileIsAMiss() throws IOException {
    write(root.resolve("pom.xml"), pom(""));

    assertFalse(servedAfter(BuildSystem.MAVEN,
        () -> write(home.resolve(".m2/settings.xml"), "<settings><offline>true</offline></settings>")));
  }

  @Test
  void aChangedGradleUserPropertiesFileIsAMiss() throws IOException {
    write(root.resolve("build.gradle"), "plugins { id 'java' }\n");
    write(home.resolve(".gradle/gradle.properties"), "org.gradle.caching=false\n");

    assertFalse(servedAfter(BuildSystem.GRADLE,
        () -> write(home.resolve(".gradle/gradle.properties"), "org.gradle.caching=true\n")));
  }

  @Test
  void aNewGradleInitScriptIsAMiss() throws IOException {
    write(root.resolve("build.gradle"), "plugins { id 'java' }\n");

    assertFalse(servedAfter(BuildSystem.GRADLE,
        () -> write(home.resolve(".gradle/init.d/repos.gradle"), "allprojects { }\n")));
  }

  @Test
  void mavenSettingsDoNotInvalidateAGradleBuild() throws IOException {
    write(root.resolve("build.gradle"), "plugins { id 'java' }\n");

    assertTrue(servedAfter(BuildSystem.GRADLE,
        () -> write(home.resolve(".m2/settings.xml"), "<settings/>")));
  }
}
