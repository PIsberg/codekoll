package io.codekoll.report;

import java.util.List;

/**
 * What one run did, for the SARIF {@code invocation} (CLI-SPEC §7.3): the codekoll version, the
 * resolve mode, how many units were analyzed, how many of the discovered files type-checked, the
 * build-tool commands run to resolve the classpath, and what went wrong resolving it. The CLI
 * fills it; the report module stays independent of how a workspace is discovered.
 *
 * @param toolVersion codekoll's version, {@code dev} outside a packaged build
 * @param resolveMode {@code discover}, {@code build} or {@code none}: what the run was allowed to
 *     do, so a build that failed and fell back to discovery still says {@code build}
 * @param buildCommands the build-tool command lines run, in order; empty without
 *     {@code --resolve build} or when every build came from the classpath cache
 * @param notifications resolution failures, each written as a warning notification
 */
public record RunMetadata(String toolVersion, String resolveMode, int unitCount, int attributedFiles,
    int discoveredFiles, int attributionPercent, List<String> buildCommands, List<String> notifications) {

  public RunMetadata {
    buildCommands = List.copyOf(buildCommands);
    notifications = List.copyOf(notifications);
  }
}
