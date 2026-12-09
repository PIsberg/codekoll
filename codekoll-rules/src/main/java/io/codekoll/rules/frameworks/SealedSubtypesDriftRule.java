package io.codekoll.rules.frameworks;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import io.codekoll.api.RuleId;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import io.codekoll.rules.support.AbstractRule;
import io.codekoll.rules.support.RuleContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import org.jspecify.annotations.Nullable;

/**
 * CK-SEALED-SUBTYPES-DRIFT: a sealed type whose {@code @JsonSubTypes}/{@code @XmlSeeAlso} list,
 * or whose Gson {@code RuntimeTypeAdapterFactory} registrations, omit a permitted subtype. javac
 * checks the permits clause against switches, never against the annotation or the registrations,
 * so a new subtype compiles and then fails to (de)serialize.
 */
public final class SealedSubtypesDriftRule extends AbstractRule {

  private static final RuleId ID = new RuleId("CK-SEALED-SUBTYPES-DRIFT");

  private static final List<String> REGISTRIES = List.of("JsonSubTypes", "XmlSeeAlso");

  /** Gson's extras class that registers subtypes in code, matched by simple name like the annotations. */
  private static final String GSON_FACTORY = "RuntimeTypeAdapterFactory";

  @Override
  public RuleId id() {
    return ID;
  }

  @Override
  public RulePack pack() {
    return RulePack.FRAMEWORKS;
  }

  @Override
  public Severity defaultSeverity() {
    return Severity.WARNING;
  }

  @Override
  public String description() {
    return "@JsonSubTypes/@XmlSeeAlso or a Gson RuntimeTypeAdapterFactory on a sealed type omits a "
        + "permitted subtype";
  }

  @Override
  public String explanation() {
    return "The compiler keeps switches over a sealed type in step with its permits clause, but "
        + "nothing checks the subtype list in @JsonSubTypes or @XmlSeeAlso. Adding a permitted "
        + "subtype compiles and serializes, and reading it back fails at runtime with "
        + "InvalidTypeIdException (Could not resolve type id), typically in another service or "
        + "after a deploy, when the first such message arrives. Gson's RuntimeTypeAdapterFactory has "
        + "the same gap in code: a subtype never passed to registerSubtype fails to serialize with "
        + "JsonParseException.";
  }

  @Override
  public String fix() {
    return "Add the missing subtypes to the annotation, or drop the list and use "
        + "@JsonTypeInfo(use = Id.CLASS) if the class name may appear in the payload. For Gson, add "
        + "a registerSubtype call for each.";
  }

  @Override
  protected TreePathScanner<Void, RuleContext> scanner() {
    return new TreePathScanner<>() {
      @Override
      public @Nullable Void visitClass(ClassTree node, RuleContext ctx) {
        @Nullable Element element = ctx.trees().getElement(getCurrentPath());
        if (element instanceof TypeElement type && type.getModifiers().contains(Modifier.SEALED)
            && !serializesClassName(node)) {
          for (String registry : REGISTRIES) {
            Annotations.find(node.getModifiers(), registry)
                .ifPresent(annotation -> check(annotation, type, ctx));
          }
        }
        return super.visitClass(node, ctx);
      }

      @Override
      public @Nullable Void visitMethodInvocation(MethodInvocationTree node, RuleContext ctx) {
        checkGson(node, ctx);
        return super.visitMethodInvocation(node, ctx);
      }

      /**
       * {@code RuntimeTypeAdapterFactory.of(Shape.class)} on a sealed type (#134), when every
       * {@code registerSubtype} call on it is in view: chained on it, or on a local holding it whose
       * other uses only pass it to {@code registerTypeAdapterFactory}. A factory returned, stored in a
       * field or handed to another method may get its other subtypes there, so it is not checked.
       */
      private void checkGson(MethodInvocationTree node, RuleContext ctx) {
        if (!(node.getMethodSelect() instanceof MemberSelectTree select)
            || !select.getIdentifier().contentEquals("of")
            || !GSON_FACTORY.equals(Annotations.simpleName(select.getExpression()))
            || node.getArguments().isEmpty()) {
          return;
        }
        TreePath path = getCurrentPath();
        if (!(classLiteral(new TreePath(path, node.getArguments().get(0)), ctx) instanceof TypeElement base)
            || !base.getModifiers().contains(Modifier.SEALED)) {
          return;
        }
        Set<Element> listed = new HashSet<>();
        if (!allRegistrations(path, listed, ctx)) {
          return;
        }
        List<String> missing = missing(base, listed, ctx);
        if (!missing.isEmpty()) {
          ctx.report(node, GSON_FACTORY + " for sealed " + base.getSimpleName()
              + " omits permitted subtype(s) " + String.join(", ", missing) + ": writing one fails with "
              + "JsonParseException (did you forget to register a subtype?). Register them.");
        }
      }

      private void check(AnnotationTree annotation, TypeElement sealed, RuleContext ctx) {
        Set<Element> listed = listedTypes(new TreePath(getCurrentPath(), annotation), ctx);
        List<String> missing = missing(sealed, listed, ctx);
        if (!missing.isEmpty()) {
          ctx.report(annotation, "@" + Annotations.simpleName(annotation.getAnnotationType())
              + " on sealed " + sealed.getSimpleName() + " omits permitted subtype(s) "
              + String.join(", ", missing) + ": reading them back fails with "
              + "InvalidTypeIdException. Add them to the list.");
        }
      }
    };
  }

  private static List<String> missing(TypeElement sealed, Set<Element> listed, RuleContext ctx) {
    List<String> missing = new ArrayList<>();
    for (TypeMirror permitted : sealed.getPermittedSubclasses()) {
      if (ctx.types().asElement(permitted) instanceof TypeElement subtype) {
        collectMissing(subtype, listed, ctx, missing);
      }
    }
    return missing;
  }

  /** The type of {@code X.class}, or {@code null} when the expression is not a class literal. */
  private static @Nullable Element classLiteral(TreePath expression, RuleContext ctx) {
    return expression.getLeaf() instanceof MemberSelectTree select && select.getIdentifier().contentEquals("class")
        ? ctx.trees().getElement(new TreePath(expression, select.getExpression()))
        : null;
  }

  /**
   * Adds the class of every {@code .registerSubtype(X.class, ...)} chained on {@code start} to
   * {@code listed}; returns the chain's outermost call, or {@code null} when a registration is not a
   * class literal.
   */
  private static @Nullable TreePath registerChain(TreePath start, Set<Element> listed, RuleContext ctx) {
    TreePath current = start;
    while (current.getParentPath() != null
        && current.getParentPath().getLeaf() instanceof MemberSelectTree select
        && select.getIdentifier().contentEquals("registerSubtype")
        && current.getParentPath().getParentPath().getLeaf() instanceof MethodInvocationTree call
        && call.getMethodSelect().equals(select)) {
      TreePath callPath = current.getParentPath().getParentPath();
      @Nullable Element type = call.getArguments().isEmpty() ? null
          : classLiteral(new TreePath(callPath, call.getArguments().get(0)), ctx);
      if (type == null) {
        return null;
      }
      listed.add(type);
      current = callPath;
    }
    return current;
  }

  /**
   * Whether every registration on the factory created at {@code of} was collected into
   * {@code listed}: the chain ends as {@code registerTypeAdapterFactory}'s argument, or initialises
   * a local whose every use registers a subtype or is that argument.
   */
  private static boolean allRegistrations(TreePath of, Set<Element> listed, RuleContext ctx) {
    TreePath end = registerChain(of, listed, ctx);
    if (end == null) {
      return false;
    }
    if (isFactoryArgument(end)) {
      return true;
    }
    TreePath holder = end.getParentPath();
    if (!(holder.getLeaf() instanceof VariableTree variable) || !end.getLeaf().equals(variable.getInitializer())
        || !(ctx.trees().getElement(holder) instanceof VariableElement local)
        || local.getKind() != ElementKind.LOCAL_VARIABLE) {
      return false;
    }
    TreePath method = holder;
    while (method != null && !(method.getLeaf() instanceof MethodTree)) {
      method = method.getParentPath();
    }
    if (method == null) {
      return false;
    }
    boolean[] inView = {true};
    new TreePathScanner<Void, Void>() {
      @Override
      public @Nullable Void visitIdentifier(IdentifierTree node, Void unused) {
        TreePath use = getCurrentPath();
        if (inView[0] && local.equals(ctx.trees().getElement(use))) {
          TreePath useEnd = registerChain(use, listed, ctx);
          inView[0] = useEnd != null && (isFactoryArgument(useEnd)
              || !useEnd.equals(use) && useEnd.getParentPath().getLeaf() instanceof ExpressionStatementTree);
        }
        return super.visitIdentifier(node, unused);
      }
    }.scan(method, null);
    return inView[0];
  }

  /** Whether {@code expression} is an argument of a {@code registerTypeAdapterFactory} call. */
  private static boolean isFactoryArgument(TreePath expression) {
    return expression.getParentPath().getLeaf() instanceof MethodInvocationTree call
        && call.getArguments().contains(expression.getLeaf())
        && call.getMethodSelect() instanceof MemberSelectTree select
        && select.getIdentifier().contentEquals("registerTypeAdapterFactory");
  }

  /** {@code @JsonTypeInfo(use = Id.CLASS)} or {@code MINIMAL_CLASS}: no list needed. */
  private static boolean serializesClassName(ClassTree node) {
    Optional<AnnotationTree> info = Annotations.find(node.getModifiers(), "JsonTypeInfo");
    return info.isPresent() && info.get().getArguments().stream()
        .anyMatch(arg -> arg instanceof AssignmentTree assignment
            && assignment.getVariable() instanceof IdentifierTree name
            && name.getName().contentEquals("use")
            && assignment.getExpression().toString().endsWith("CLASS"));
  }

  /** Every {@code X.class} literal anywhere in the annotation's arguments. */
  private static Set<Element> listedTypes(TreePath annotation, RuleContext ctx) {
    Set<Element> listed = new HashSet<>();
    new TreePathScanner<Void, Void>() {
      @Override
      public @Nullable Void visitMemberSelect(MemberSelectTree node, Void unused) {
        if (node.getIdentifier().contentEquals("class")) {
          ExpressionTree type = node.getExpression();
          @Nullable Element element = ctx.trees().getElement(new TreePath(getCurrentPath(), type));
          if (element != null) {
            listed.add(element);
          }
        }
        return super.visitMemberSelect(node, unused);
      }
    }.scan(annotation, null);
    return listed;
  }

  /**
   * A concrete subtype must be listed. An abstract or interface subtype is covered when listed,
   * or when sealed and all of its own permitted subtypes are covered; a non-sealed abstract one
   * cannot be enumerated and is treated as covered.
   */
  private static void collectMissing(TypeElement subtype, Set<Element> listed, RuleContext ctx,
      List<String> missing) {
    if (listed.contains(subtype)) {
      return;
    }
    boolean isAbstract = subtype.getKind() == ElementKind.INTERFACE
        || subtype.getModifiers().contains(Modifier.ABSTRACT);
    if (!isAbstract) {
      missing.add(subtype.getSimpleName().toString());
      return;
    }
    if (subtype.getModifiers().contains(Modifier.SEALED)) {
      for (TypeMirror permitted : subtype.getPermittedSubclasses()) {
        if (ctx.types().asElement(permitted) instanceof TypeElement nested) {
          collectMissing(nested, listed, ctx, missing);
        }
      }
    }
  }
}
