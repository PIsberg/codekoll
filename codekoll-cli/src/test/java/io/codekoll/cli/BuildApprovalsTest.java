package io.codekoll.cli;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The approval store's limits, which the CLI tests cannot reach cheaply. */
class BuildApprovalsTest {

  @TempDir
  Path repo;

  @TempDir
  Path cache;

  @Test
  void aYesIsRememberedForTheSameBuild() throws IOException {
    Files.writeString(repo.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

    new BuildApprovals(cache, repo, 100).approve(repo, "mvn");

    assertTrue(new BuildApprovals(cache, repo, 100).approved(repo, "mvn"));
  }

  /**
   * A NUL inside a file must not imitate the boundary between two files: one file holding
   * "X\\0b\\0Y" and two files "X" and "Y" are different builds.
   */
  @Test
  void contentCannotForgeAFileBoundary() throws IOException {
    Files.write(repo.resolve("a"), new byte[] {'X', 0, 'b', 0, 'Y'});
    new BuildApprovals(cache, repo, 100).approve(repo, "mvn");

    Files.write(repo.resolve("a"), new byte[] {'X'});
    Files.write(repo.resolve("b"), new byte[] {'Y'});

    assertFalse(new BuildApprovals(cache, repo, 100).approved(repo, "mvn"));
  }

  /**
   * A repository too large to fingerprint completely cannot be approved once and for all: a
   * change past the cap would go unseen, so the question is asked every time.
   */
  @Test
  void aRepositoryPastTheFileCapIsNeverRemembered() throws IOException {
    for (int i = 0; i < 5; i++) {
      Files.writeString(repo.resolve("pom" + i + ".gradle"), "x", StandardCharsets.UTF_8);
    }

    new BuildApprovals(cache, repo, 3).approve(repo, "mvn");

    assertFalse(new BuildApprovals(cache, repo, 3).approved(repo, "mvn"));
  }
}
