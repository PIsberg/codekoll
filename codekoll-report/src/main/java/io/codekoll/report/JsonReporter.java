package io.codekoll.report;

import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.api.Severity;
import java.io.PrintWriter;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Stable JSON output for custom tooling (SARIF is the CI-oriented format), CLI-SPEC §7.4: one object
 * with a {@code schemaVersion}, the {@code run} (what SARIF records as the invocation, or null when
 * unknown), a {@code summary} of counts by severity and by pack, and the {@code findings} in their
 * flat shape. Every key is always present, so a consumer never branches on shape.
 */
public final class JsonReporter implements Reporter {

  /** Bumped on any change a consumer of an earlier version could trip over. */
  public static final int SCHEMA_VERSION = 1;

  /** The pack counted for a finding whose rule the run did not load. */
  private static final String UNKNOWN_PACK = "unknown";

  private final PathRenderer paths;
  private final Map<String, String> packByRule;
  private final @Nullable RunMetadata run;

  /** Reports absolute paths, with no run metadata. */
  public JsonReporter() {
    this(PathRenderer.absolute());
  }

  /**
   * @param paths how file paths are rendered; repo-relative in a normal CLI run
   */
  public JsonReporter(PathRenderer paths) {
    this(paths, List.of(), null);
  }

  /**
   * @param paths how file paths are rendered
   * @param rules the loaded rules, which give each finding's pack for {@code summary.byPack}; a
   *     finding of a rule not among them counts as {@code unknown}
   * @param run what the run did, written as {@code run}; null writes {@code "run": null}
   */
  public JsonReporter(PathRenderer paths, List<Rule> rules, @Nullable RunMetadata run) {
    this.paths = paths;
    this.run = run;
    Map<String, String> packs = new HashMap<>();
    rules.forEach(rule -> packs.put(rule.id().value(), rule.pack().id()));
    this.packByRule = Map.copyOf(packs);
  }

  @Override
  public void report(List<Finding> findings, PrintWriter out) {
    out.println("{");
    out.println("  \"schemaVersion\": " + SCHEMA_VERSION + ",");
    out.println("  \"run\": " + (run == null ? "null" : run(run)) + ",");
    out.println("  \"summary\": " + summary(findings) + ",");
    out.println("  \"findings\": [");
    for (int i = 0; i < findings.size(); i++) {
      Finding f = findings.get(i);
      out.printf("    {\"rule\":\"%s\",\"severity\":\"%s\",\"file\":\"%s\",\"line\":%d,"
              + "\"column\":%d,\"message\":\"%s\",\"snippet\":\"%s\"}%s%n",
          escape(f.rule().value()), f.severity(), escape(paths.render(f.file())), f.line(), f.column(),
          escape(f.message()), escape(f.snippet()), i < findings.size() - 1 ? "," : "");
    }
    out.println("  ]");
    out.println("}");
    out.flush();
  }

  /** The same facts, under the same names, as the SARIF invocation's properties (§7.3). */
  private static String run(RunMetadata run) {
    return "{\"codekollVersion\": \"" + escape(run.toolVersion()) + "\", \"resolveMode\": \""
        + escape(run.resolveMode()) + "\", \"unitCount\": " + run.unitCount()
        + ", \"attribution\": {\"attributedFiles\": " + run.attributedFiles() + ", \"discoveredFiles\": "
        + run.discoveredFiles() + ", \"percent\": " + run.attributionPercent() + "}, \"buildCommands\": "
        + strings(run.buildCommands()) + ", \"executionSuccessful\": true, \"notifications\": "
        + strings(run.notifications()) + "}";
  }

  /** Counts by severity (every severity, zero included) and by pack (packs seen, sorted). */
  private String summary(List<Finding> findings) {
    Map<Severity, Integer> bySeverity = new EnumMap<>(Severity.class);
    for (Severity severity : Severity.values()) {
      bySeverity.put(severity, 0);
    }
    Map<String, Integer> byPack = new TreeMap<>();
    for (Finding f : findings) {
      bySeverity.merge(f.severity(), 1, Integer::sum);
      byPack.merge(packByRule.getOrDefault(f.rule().value(), UNKNOWN_PACK), 1, Integer::sum);
    }
    StringBuilder sb = new StringBuilder("{\"findings\": ").append(findings.size()).append(", \"bySeverity\": {");
    String separator = "";
    for (Map.Entry<Severity, Integer> entry : bySeverity.entrySet()) {
      sb.append(separator).append('"').append(entry.getKey()).append("\": ").append(entry.getValue());
      separator = ", ";
    }
    sb.append("}, \"byPack\": {");
    separator = "";
    for (Map.Entry<String, Integer> entry : byPack.entrySet()) {
      sb.append(separator).append('"').append(escape(entry.getKey())).append("\": ").append(entry.getValue());
      separator = ", ";
    }
    return sb.append("}}").toString();
  }

  private static String strings(List<String> values) {
    StringBuilder sb = new StringBuilder("[");
    for (String value : values) {
      sb.append(sb.length() == 1 ? "" : ", ").append('"').append(escape(value)).append('"');
    }
    return sb.append(']').toString();
  }

  private static String escape(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.toString();
  }
}
