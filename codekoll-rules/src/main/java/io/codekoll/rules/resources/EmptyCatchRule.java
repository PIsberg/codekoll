package io.codekoll.rules.resources;

import com.sun.source.tree.CatchTree;
import com.sun.source.util.TreePathScanner;
import io.codekoll.api.RuleId;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import io.codekoll.rules.support.AbstractRule;
import io.codekoll.rules.support.IntentionallyUnused;
import io.codekoll.rules.support.RuleContext;

/**
 * CK-EMPTY-CATCH: a catch block with zero statements swallows the exception silently.
 * Exemption: an exception variable named as unused on purpose ({@link IntentionallyUnused}: {@code _},
 * {@code ignore}, {@code expected}, or starting with {@code ignored}/{@code unused}).
 */
public final class EmptyCatchRule extends AbstractRule {

  private static final RuleId ID = new RuleId("CK-EMPTY-CATCH");

  @Override
  public RuleId id() {
    return ID;
  }

  @Override
  public RulePack pack() {
    return RulePack.RESOURCES;
  }

  @Override
  public Severity defaultSeverity() {
    return Severity.WARNING;
  }

  @Override
  public String description() {
    return "Empty catch block silently swallows the exception";
  }

  @Override
  public String explanation() {
    return "The catch block contains no statements, so the caught exception disappears without "
        + "a trace. The program continues as if nothing happened, and the failure becomes "
        + "impossible to diagnose in production.";
  }

  @Override
  public String fix() {
    return "Log the exception, rethrow it (wrapped, with the original as cause), or rename the "
        + "exception variable to 'ignored' if dropping it is genuinely intentional.";
  }

  @Override
  protected TreePathScanner<Void, RuleContext> scanner() {
    return new TreePathScanner<>() {
      @Override
      public Void visitCatch(CatchTree node, RuleContext ctx) {
        if (node.getBlock().getStatements().isEmpty()
            && !IntentionallyUnused.isMarked(node.getParameter().getName().toString())) {
          ctx.report(node, "Empty catch block swallows the exception. Log it, rethrow it, or "
              + "rename the variable to 'ignored' if intentional.");
        }
        return super.visitCatch(node, ctx);
      }
    };
  }
}
