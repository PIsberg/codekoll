package io.codekoll.workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Optional;

/**
 * Single facts read from a module's build file, for callers outside discovery.
 *
 * <p>The CLI needs a Maven module's artifact id to find the classpath file that
 * {@code dependency:build-classpath} wrote for it (CLI-SPEC §4.2); reading it here keeps the one
 * hardened pom parser the only one.
 */
public final class BuildFiles {

  private BuildFiles() {
  }

  /**
   * The {@code <artifactId>} declared in {@code moduleDir/pom.xml}.
   *
   * @return the id, or empty when there is no pom, it does not parse, or it declares none
   */
  public static Optional<String> mavenArtifactId(Path moduleDir) {
    PomReader pom = PomReader.read(moduleDir, new ArrayList<>());
    return pom == null ? Optional.empty() : Optional.ofNullable(pom.artifactId());
  }
}
