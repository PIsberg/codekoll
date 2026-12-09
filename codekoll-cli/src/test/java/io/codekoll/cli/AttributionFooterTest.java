package io.codekoll.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.engine.Attribution;
import io.codekoll.engine.Attribution.Cause;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The footer's causes line (#126): named only when something other than a missing dependency failed. */
class AttributionFooterTest {

  @Test
  void namesTheFilesThatFailedForAnotherReason() {
    List<String> lines = AttributionFooter.lines(new Attribution(10, 4, Map.of("org.missing", 3),
        Map.of(Cause.MISSING_SYMBOL, 3, Cause.SYNTAX_ERROR, 2, Cause.OTHER, 1)));

    assertTrue(lines.contains("  Not a missing dependency: 2 files with a syntax error, 1 file with"
        + " another compile error. --verbose names them."), lines::toString);
  }

  @Test
  void saysNothingMoreWhenEveryFailureIsAMissingDependency() {
    List<String> lines = AttributionFooter.lines(new Attribution(10, 7, Map.of("org.missing", 3),
        Map.of(Cause.MISSING_SYMBOL, 3)));

    assertEquals(0, lines.stream().filter(line -> line.contains("Not a missing dependency")).count(),
        lines::toString);
  }

  @Test
  void namesOnlyTheCausesThatOccurred() {
    List<String> lines = AttributionFooter.lines(new Attribution(3, 2, Map.of(),
        Map.of(Cause.OTHER, 1)));

    assertTrue(lines.contains("  Not a missing dependency: 1 file with another compile error."
        + " --verbose names them."), lines::toString);
  }
}
