package io.codekoll.rules.correctness;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import io.codekoll.api.RuleId;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import io.codekoll.rules.support.AbstractRule;
import io.codekoll.rules.support.RuleContext;
import java.util.Set;
import javax.lang.model.type.TypeMirror;
import org.jspecify.annotations.Nullable;

/**
 * CK-REF-EQUALITY: {@code ==}/{@code !=} on String or boxed types compares references, not
 * contents. Exemptions: comparison with the {@code null} literal, comparison with a primitive
 * operand (unboxing makes it a value comparison), the {@code this == obj} identity
 * fast-path inside an {@code equals} implementation, and the {@code s == s.intern()} idiom,
 * which is the only way to ask whether a string is interned and is therefore deliberate
 * identity comparison.
 */
public final class RefEqualityRule extends AbstractRule {

  private static final RuleId ID = new RuleId("CK-REF-EQUALITY");

  private static final Set<String> BOXED = Set.of(
      "java.lang.Integer", "java.lang.Long", "java.lang.Double", "java.lang.Float",
      "java.lang.Short", "java.lang.Byte", "java.lang.Character", "java.lang.Boolean");

  @Override
  public RuleId id() {
    return ID;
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
    return "== or != on String/boxed types compares references, not values";
  }

  @Override
  public String explanation() {
    return "On objects, == compares memory addresses, not contents. Two equal Strings (or "
        + "boxed Integers outside the -128..127 cache) can be different objects, so the "
        + "comparison is false even when the values match — the classic works-in-test, "
        + "fails-in-production bug.";
  }

  @Override
  public String fix() {
    return "Use .equals(), or Objects.equals(a, b) when either side may be null. "
        + "(== stays correct for enums and for null checks.)";
  }

  @Override
  protected TreePathScanner<Void, RuleContext> scanner() {
    return new TreePathScanner<>() {
      @Override
      public Void visitBinary(BinaryTree node, RuleContext ctx) {
        if ((node.getKind() == Tree.Kind.EQUAL_TO || node.getKind() == Tree.Kind.NOT_EQUAL_TO)
            && !isNullLiteral(node.getLeftOperand())
            && !isNullLiteral(node.getRightOperand())
            && !isThisIdentityFastPath(node)
            && !isInternIdentityIdiom(node)) {
          TypeMirror left = ctx.typeOf(new TreePath(getCurrentPath(), node.getLeftOperand()));
          TypeMirror right = ctx.typeOf(new TreePath(getCurrentPath(), node.getRightOperand()));
          if (isFlagged(left, right, ctx) || isFlagged(right, left, ctx)) {
            ctx.report(node, "== compares references, not contents. Use .equals() "
                + "(or Objects.equals() if either side may be null).");
          }
        }
        return super.visitBinary(node, ctx);
      }

      private boolean isFlagged(@Nullable TypeMirror candidate, @Nullable TypeMirror other,
          RuleContext ctx) {
        if (candidate == null || other == null || other.getKind().isPrimitive()) {
          return false;
        }
        String name = ctx.qualifiedNameOf(candidate);
        return "java.lang.String".equals(name) || BOXED.contains(name);
      }

      /**
       * {@code s == s.intern()} (in either operand order, through casts and parentheses) asks
       * whether the string is the interned instance. Comparing with equals() would answer a
       * different question and always be true, so identity is the point, not a mistake.
       */
      private boolean isInternIdentityIdiom(BinaryTree node) {
        return isInternOf(node.getRightOperand(), node.getLeftOperand())
            || isInternOf(node.getLeftOperand(), node.getRightOperand());
      }

      private boolean isInternOf(ExpressionTree candidate, ExpressionTree other) {
        if (!(unwrap(candidate) instanceof MethodInvocationTree call)
            || !call.getArguments().isEmpty()
            || !(call.getMethodSelect() instanceof MemberSelectTree select)
            || !select.getIdentifier().contentEquals("intern")) {
          return false;
        }
        ExpressionTree receiver = unwrap(select.getExpression());
        // new String(s).intern() == s: the copy keeps s itself out of the pool as a side effect.
        if (receiver instanceof NewClassTree created && created.getArguments().size() == 1
            && created.getIdentifier().toString().equals("String")) {
          receiver = unwrap(created.getArguments().get(0));
        }
        return receiver.toString().equals(unwrap(other).toString());
      }

      /** Strip parentheses and casts so {@code ((String) obj).intern()} still matches {@code obj}. */
      private ExpressionTree unwrap(ExpressionTree expr) {
        ExpressionTree current = expr;
        while (true) {
          if (current instanceof ParenthesizedTree paren) {
            current = paren.getExpression();
          } else if (current instanceof TypeCastTree cast) {
            current = cast.getExpression();
          } else {
            return current;
          }
        }
      }

      private boolean isThisIdentityFastPath(BinaryTree node) {
        if (!isThisKeyword(node.getLeftOperand()) && !isThisKeyword(node.getRightOperand())) {
          return false;
        }
        TreePath path = getCurrentPath();
        while (path != null) {
          if (path.getLeaf() instanceof MethodTree method) {
            return method.getName().contentEquals("equals")
                && method.getParameters().size() == 1;
          }
          path = path.getParentPath();
        }
        return false;
      }

      private boolean isThisKeyword(ExpressionTree expr) {
        return expr.getKind() == Tree.Kind.IDENTIFIER && "this".equals(expr.toString());
      }

      private boolean isNullLiteral(ExpressionTree expr) {
        return expr.getKind() == Tree.Kind.NULL_LITERAL;
      }
    };
  }
}
