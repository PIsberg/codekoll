package io.codekoll.report;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.api.Finding;
import io.codekoll.api.Rule;
import io.codekoll.api.RuleId;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReportersTest {

  private static final Finding SAMPLE = new Finding(
      new RuleId("CK-REF-EQUALITY"), Severity.ERROR, Path.of("src/Foo.java"),
      42, 16, "== compares references, not contents.", "if (a == b) {");

  private String render(Reporter reporter, List<Finding> findings) {
    StringWriter sw = new StringWriter();
    reporter.report(findings, new PrintWriter(sw));
    return sw.toString();
  }

  @Test
  void consoleShowsLocationRuleAndCounts() {
    String out = render(new ConsoleReporter(), List.of(SAMPLE));
    assertTrue(out.contains("CK-REF-EQUALITY"), "rule id");
    assertTrue(out.contains("42:16"), "location");
    assertTrue(out.contains("1 error(s)"), "summary");
  }

  @Test
  void consoleReportsCleanWhenEmpty() {
    assertTrue(render(new ConsoleReporter(), List.of()).contains("No findings"));
  }

  private static final Finding WARNING = new Finding(
      new RuleId("CK-UNKNOWN-TO-THIS-RUN"), Severity.WARNING, Path.of("src/Bar.java"),
      7, 3, "a \"quoted\" message\nover two lines", "x\ty" + (char) 1);

  /**
   * CLI-SPEC 7.4: an object with a schema version, the run (as SARIF's invocation), a summary and
   * the findings in their existing shape. Findings of a rule the run did not load count under the
   * pack {@code unknown}.
   */
  @Test
  void jsonIsAnObjectWithSchemaVersionRunSummaryAndFindings() {
    RunMetadata run = new RunMetadata("0.1.0", "build", 3, 9, 10, 90,
        List.of("mvn -q dependency:build-classpath"), List.of("resolve: Maven in /r failed (exit 1)"));
    String out = render(new JsonReporter(PathRenderer.absolute(), List.of(new SampleRule()), run),
        List.of(SAMPLE, WARNING));
    JsonSyntax.check(out);
    String flat = out.replaceAll("\\s+", "");
    assertTrue(flat.startsWith("{\"schemaVersion\":1,\"run\":{"), out);
    assertTrue(flat.contains("\"run\":{\"codekollVersion\":\"0.1.0\",\"resolveMode\":\"build\",\"unitCount\":3,"
        + "\"attribution\":{\"attributedFiles\":9,\"discoveredFiles\":10,\"percent\":90},"
        + "\"buildCommands\":[\"mvn-qdependency:build-classpath\"],\"executionSuccessful\":true,"
        + "\"notifications\":[\"resolve:Mavenin/rfailed(exit1)\"]}"), out);
    assertTrue(flat.contains("\"summary\":{\"findings\":2,\"bySeverity\":{\"ERROR\":1,\"WARNING\":1,\"INFO\":0},"
        + "\"byPack\":{\"correctness\":1,\"unknown\":1}}"), out);
    assertTrue(out.contains("{\"rule\":\"CK-REF-EQUALITY\",\"severity\":\"ERROR\",\"file\":\"src"), out);
    assertTrue(out.contains("\"line\":42,\"column\":16,"), out);
    // A control character is one JSON escape, not an escaped backslash followed by its digits.
    assertTrue(out.contains("\"snippet\":\"x\\ty\\u0001\""), out);
  }

  /** Without run metadata the keys stay the same: {@code run} is null, so a consumer never branches on shape. */
  @Test
  void jsonWithoutRunMetadataKeepsItsShape() {
    String out = render(new JsonReporter(), List.of(SAMPLE));
    JsonSyntax.check(out);
    String flat = out.replaceAll("\\s+", "");
    assertTrue(flat.startsWith("{\"schemaVersion\":1,\"run\":null,\"summary\":{\"findings\":1,"), out);
    assertTrue(flat.contains("\"byPack\":{\"unknown\":1}"), out);
  }

  @Test
  void jsonOfNoFindingsIsWellFormed() {
    String out = render(new JsonReporter(), List.of());
    JsonSyntax.check(out);
    assertTrue(out.replaceAll("\\s+", "").endsWith("\"byPack\":{}},\"findings\":[]}"), out);
  }

  /** The syntax check itself rejects what a broken writer would produce, so the tests above can fail. */
  @Test
  void theSyntaxCheckRejectsBrokenJson() {
    for (String broken : List.of("{\"a\":1,}", "[1 2]", "{\"a\":\"x\ny\"}", "{\"a\":01}",
        "[\"\\q\"]", "{}x")) {
      org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> JsonSyntax.check(broken),
          broken);
    }
    JsonSyntax.check("{\"a\":[1,-2,true,false,null,\"\\u00e9\\n\"],\"b\":{}}");
  }

  @Test
  void sarifHasSchemaRuleDescriptorAndResult() {
    String out = render(new SarifReporter(), List.of(SAMPLE));
    assertTrue(out.contains("sarif-schema-2.1.0"), "schema");
    assertTrue(out.contains("\"version\": \"2.1.0\""), "version");
    assertTrue(out.contains("\"ruleId\": \"CK-REF-EQUALITY\""), "result ruleId");
    assertTrue(out.contains("\"level\": \"error\""), "sarif level mapping");
    assertTrue(out.contains("\"startLine\": 42"), "region");
    assertTrue(out.contains("src/Foo.java"), "artifact uri");
  }

  /** SPEC section 7: the rules array carries the metadata, and the pack as a tag. */
  /** CLI-SPEC 7.3: the invocation records version, resolve mode, coverage, units and failures. */
  @Test
  void sarifRecordsTheInvocation() {
    RunMetadata run = new RunMetadata("0.1.0", "build", 3, 9, 10, 90,
        List.of("mvn -q dependency:build-classpath"), List.of("resolve: Maven in /r failed (exit 1)"));
    String out = render(new SarifReporter(PathRenderer.absolute(), List.of(), run), List.of(SAMPLE));
    assertTrue(out.contains("\"invocations\": [{"), out);
    assertTrue(out.contains("\"executionSuccessful\": true"), out);
    assertTrue(out.contains("\"codekollVersion\": \"0.1.0\""), out);
    assertTrue(out.contains("\"resolveMode\": \"build\""), out);
    assertTrue(out.contains("\"unitCount\": 3"), out);
    assertTrue(out.contains("\"attribution\": {\"attributedFiles\": 9, \"discoveredFiles\": 10, "
        + "\"percent\": 90}"), out);
    assertTrue(out.contains("\"buildCommands\": [\"mvn -q dependency:build-classpath\"]"), out);
    assertTrue(out.contains("\"toolExecutionNotifications\": [{\"level\": \"warning\", "
        + "\"message\": {\"text\": \"resolve: Maven in /r failed (exit 1)\"}}]"), out);
    assertTrue(out.contains("\"version\": \"0.1.0\""), "driver version: " + out);
  }

  @Test
  void sarifWithoutRunMetadataHasNoInvocation() {
    assertFalse(render(new SarifReporter(), List.of(SAMPLE)).contains("invocations"));
  }

  @Test
  void sarifRuleDescriptorCarriesMetadataAndPackTag() {
    String out = render(new SarifReporter(PathRenderer.absolute(), List.of(new SampleRule())),
        List.of(SAMPLE));
    assertTrue(out.contains("\"shortDescription\": {\"text\": \"Reference equality on Strings\"}"), out);
    assertTrue(out.contains("\"fullDescription\""), out);
    assertTrue(out.contains("\"help\""), out);
    assertTrue(out.contains("\"tags\": [\"correctness\"]"), out);
  }

  /** Without metadata the descriptor keeps its previous shape: id and default level only. */
  @Test
  void sarifWithoutRuleMetadataStaysMinimal() {
    String out = render(new SarifReporter(), List.of(SAMPLE));
    assertTrue(out.contains("{\"id\": \"CK-REF-EQUALITY\", \"defaultConfiguration\""), out);
    assertFalse(out.contains("tags"), out);
  }

  private static final class SampleRule implements Rule {
    @Override
    public RuleId id() {
      return new RuleId("CK-REF-EQUALITY");
    }

    @Override
    public RulePack pack() {
      return RulePack.CORRECTNESS;
    }

    @Override
    public Severity defaultSeverity() {
      return Severity.ERROR;
    }

    @Override
    public String description() {
      return "Reference equality on Strings";
    }

    @Override
    public String explanation() {
      return "== compares references; two equal strings can be different objects.";
    }

    @Override
    public String fix() {
      return "Use equals().";
    }

    @Override
    public void scan(com.sun.source.tree.CompilationUnitTree unit, com.sun.source.util.Trees trees,
        javax.lang.model.util.Types types, javax.lang.model.util.Elements elements,
        io.codekoll.api.FindingCollector out) {
      throw new UnsupportedOperationException("not scanned in reporter tests");
    }
  }

  // ------------------------------------------------- path rendering (CLI-SPEC §7.1)

  private static final Path REPO_ROOT = Path.of(System.getProperty("user.dir")).resolve("repo");

  private static final Path ABSOLUTE_FILE = REPO_ROOT.resolve("src/main/java/Foo.java");

  private static final Finding ABSOLUTE_FINDING = new Finding(
      new RuleId("CK-REF-EQUALITY"), Severity.ERROR, ABSOLUTE_FILE,
      42, 16, "== compares references, not contents.", "if (a == b) {");

  /** Stands in for the workspace's relativizer without dragging that module in. */
  private static PathRenderer under(Path root) {
    return file -> root.relativize(file).toString().replace('\\', '/');
  }

  @Test
  void consoleRendersThroughTheGivenRenderer() {
    String out = render(new ConsoleReporter(under(REPO_ROOT)), List.of(ABSOLUTE_FINDING));

    assertTrue(out.contains("src/main/java/Foo.java"), "repo-relative path");
    assertFalse(out.contains(REPO_ROOT.toString()), "no absolute prefix");
  }

  @Test
  void jsonRendersThroughTheGivenRenderer() {
    String out = render(new JsonReporter(under(REPO_ROOT)), List.of(ABSOLUTE_FINDING));

    assertTrue(out.contains("\"file\":\"src/main/java/Foo.java\""), "repo-relative path");
  }

  /**
   * SARIF URIs decide whether GitHub can annotate a pull request: an absolute path from a build
   * agent annotates nothing, and a Windows separator is not a URI.
   */
  @Test
  void sarifUriIsRelativeAndForwardSlashed() {
    String out = render(new SarifReporter(under(REPO_ROOT)), List.of(ABSOLUTE_FINDING));

    assertTrue(out.contains("\"uri\": \"src/main/java/Foo.java\""), "repo-relative uri");
    assertFalse(out.contains("\\\\"), "no escaped backslashes in the uri");
  }

  @Test
  void defaultRendererStillPrintsAbsolutePaths() {
    String out = render(new ConsoleReporter(), List.of(ABSOLUTE_FINDING));

    assertTrue(out.contains(ABSOLUTE_FILE.toString()), "--absolute-paths behaviour");
  }
}
