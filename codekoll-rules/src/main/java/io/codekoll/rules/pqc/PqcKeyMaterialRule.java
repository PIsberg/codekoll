package io.codekoll.rules.pqc;

import com.sun.source.tree.BindingPatternTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.InstanceOfTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import io.codekoll.api.RuleId;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import io.codekoll.rules.support.AbstractRule;
import io.codekoll.rules.support.RuleContext;
import io.codekoll.rules.support.SourceKinds;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * CK-PQC-KEY-MATERIAL: quantum-vulnerable keys and parameters (RSA, EC, DSA, DH, XDH, EdDSA): key
 * factories and generators, key and parameter specifications, casts and type tests to
 * algorithm-specific key types, Bouncy Castle and Nimbus key generators, and Bouncy Castle OpenPGP
 * keys that both sign and encrypt. INFO, because the key's use is decided elsewhere and those sites
 * carry the warnings; an OpenPGP key with a single use goes to the rule for that use instead.
 */
public final class PqcKeyMaterialRule extends AbstractRule {

  private static final RuleId ID = new RuleId("CK-PQC-KEY-MATERIAL");

  private static final Set<RequestType> FACTORIES = EnumSet.of(RequestType.KEY_PAIR_GENERATOR,
      RequestType.KEY_FACTORY, RequestType.ALGORITHM_PARAMETERS,
      RequestType.ALGORITHM_PARAMETER_GENERATOR, RequestType.KEY_PAIR_CLASS);

  /**
   * Sites that only describe a key: reported unless the method already reports where a key of the
   * same family comes from.
   */
  private static final Set<RequestType> DESCRIPTIONS =
      EnumSet.of(RequestType.PARAMETER_SPEC, RequestType.KEY_TYPE);

  @Override
  public RuleId id() {
    return ID;
  }

  @Override
  public RulePack pack() {
    return RulePack.PQC;
  }

  @Override
  public Severity defaultSeverity() {
    return Severity.INFO;
  }

  @Override
  public String description() {
    return "Quantum-vulnerable key pair, key factory, key specification, key type or algorithm "
        + "parameters (RSA, EC, DSA, DH, XDH, EdDSA, pairing-based), and Bouncy Castle OpenPGP and "
        + "PGPainless RSA keys that both sign and encrypt";
  }

  @Override
  public String explanation() {
    return "RSA, EC, DSA, Diffie-Hellman, XDH and EdDSA keys are quantum-vulnerable: Shor's algorithm "
        + "recovers the private key from the public one, so traffic recorded today under such keys can "
        + "be decrypted later and signatures made with them can be forged. Replacing them is not a "
        + "drop-in: ML-KEM and ML-DSA keys have different types and sizes and peers must support them. "
        + "Reported as info because the key's use is decided elsewhere; the key-establishment and "
        + "signature sites carry the warnings. Codekoll never rewrites code.";
  }

  @Override
  public String fix() {
    return "Generate ML-KEM keys for key establishment, hybrid with the classical key while peers "
        + "migrate, and ML-DSA keys for signatures. Both are built into Java 24 and later, JDK 17.0.21.1 "
        + "and 21.0.13.1 also provide them by name, and elsewhere Bouncy Castle PQC does. For OpenPGP keys, "
        + "Bouncy Castle 1.87 generates an ML-DSA-65 and Ed25519 key with an ML-KEM-768 and X25519 "
        + "subkey (OpenPGPKeyGenerator.mlDsa65Ed25519MlKem768X25519Key).";
  }

  @Override
  protected TreePathScanner<Void, RuleContext> scanner() {
    return new TreePathScanner<>() {
      /** Resolved on the first finding only: most units have none and must not load platform symbols. */
      private @Nullable Boolean builtIn;

      @Override
      public Void visitCompilationUnit(CompilationUnitTree node, RuleContext ctx) {
        if (SourceKinds.isTestSource(ctx)) {
          return null;
        }
        builtIn = null;
        return super.visitCompilationUnit(node, ctx);
      }

      private boolean builtIn(RuleContext ctx) {
        Boolean known = builtIn;
        if (known == null) {
          known = PqcGuidance.builtInPqc(ctx.elements());
          builtIn = known;
        }
        return known;
      }

      @Override
      public Void visitMethodInvocation(MethodInvocationTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitMethodInvocation(node, ctx);
      }

      @Override
      public Void visitNewClass(NewClassTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitNewClass(node, ctx);
      }

      @Override
      public Void visitMemberSelect(MemberSelectTree node, RuleContext ctx) {
        check(node, ctx);
        checkDeclaration(node, ctx);
        return super.visitMemberSelect(node, ctx);
      }

      @Override
      public Void visitIdentifier(IdentifierTree node, RuleContext ctx) {
        // A statically imported NamedParameterSpec.X25519.
        check(node, ctx);
        checkDeclaration(node, ctx);
        return super.visitIdentifier(node, ctx);
      }

      /** A reference to a library method that chooses an algorithm, as the call would (#166). */
      @Override
      public Void visitMemberReference(MemberReferenceTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitMemberReference(node, ctx);
      }

      @Override
      public Void visitTypeCast(TypeCastTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitTypeCast(node, ctx);
      }

      @Override
      public Void visitInstanceOf(InstanceOfTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitInstanceOf(node, ctx);
      }

      @Override
      public Void visitBindingPattern(BindingPatternTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitBindingPattern(node, ctx);
      }

      /**
       * A key type written only in declarations (#151): reported once per family per top-level
       * class, at the first declaration, and not when the class reports the family another way.
       * Measured on the #73 corpora (jjwt, santuario): every declaration would have added 145 and
       * 19 findings to 36 and 50; this adds about 20 and 1, each a class otherwise uninventoried.
       */
      private void checkDeclaration(Tree node, RuleContext ctx) {
        TreePath path = getCurrentPath();
        PqcSites.matchKeyTypeDeclaration(path, ctx)
            .filter(request -> !PqcSites.earlierKeyTypeDeclaration(path, request, ctx))
            .filter(request -> !PqcSites.topLevelClassContains(path, ctx,
                other -> !Collections.disjoint(other.keyFamilies(), request.keyFamilies())))
            .ifPresent(request -> ctx.report(node,
                PqcGuidance.keyMaterial(request.vulnerableNames(), request.role(), builtIn(ctx))));
      }

      private long start(TreePath path, Tree tree, RuleContext ctx) {
        return ctx.trees().getSourcePositions().getStartPosition(path.getCompilationUnit(), tree);
      }

      private void check(Tree node, RuleContext ctx) {
        TreePath path = getCurrentPath();
        PqcSites.match(path, ctx)
            .filter(request -> !request.vulnerable().isEmpty())
            .filter(request -> request.type() != RequestType.OPENPGP || request.role() == Role.KEY_MATERIAL)
            .filter(request -> FACTORIES.contains(request.type())
                // An OpenPGP key pair usually wraps a key a JCA generator in the method made.
                || (DESCRIPTIONS.contains(request.type()) || request.type() == RequestType.OPENPGP)
                    && !PqcSites.enclosingMethodContains(path, ctx,
                        other -> FACTORIES.contains(other.type())
                            && !Collections.disjoint(other.keyFamilies(), request.keyFamilies())))
            // A type test and the cast it guards are one use: the first key type site of a family
            // in the method reports, later ones of that family do not (#199).
            .filter(request -> request.type() != RequestType.KEY_TYPE
                || !PqcSites.enclosingMethodContains(path, ctx,
                    other -> other.type() == RequestType.KEY_TYPE
                        && start(path, other.tree(), ctx) < start(path, request.tree(), ctx)
                        && !Collections.disjoint(other.keyFamilies(), request.keyFamilies())))
            .ifPresent(request -> ctx.report(node, request.type() == RequestType.OPENPGP
                ? PqcGuidance.openPgp(request.vulnerableNames(), Role.KEY_MATERIAL)
                : PqcGuidance.keyMaterial(request.vulnerableNames(), request.role(), builtIn(ctx))));
      }
    };
  }
}
