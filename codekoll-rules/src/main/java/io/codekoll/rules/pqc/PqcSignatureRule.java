package io.codekoll.rules.pqc;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TreePathScanner;
import io.codekoll.api.RuleId;
import io.codekoll.api.RulePack;
import io.codekoll.api.Severity;
import io.codekoll.rules.support.AbstractRule;
import io.codekoll.rules.support.RuleContext;
import io.codekoll.rules.support.SourceKinds;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * CK-PQC-SIGNATURE: signatures a quantum computer can forge (RSA, RSASSA-PSS, DSA, ECDSA, EdDSA),
 * including TLS signature schemes, XML signature methods, JOSE algorithms and the Bouncy Castle and
 * Nimbus classes that sign.
 */
public final class PqcSignatureRule extends AbstractRule {

  private static final RuleId ID = new RuleId("CK-PQC-SIGNATURE");

  private static final Set<RequestType> REPORTED = EnumSet.of(RequestType.SIGNATURE,
      RequestType.TLS_SIGNATURE_SCHEME, RequestType.XML_SIGNATURE_METHOD,
      RequestType.JOSE_SIGNATURE, RequestType.SIGNER_CLASS, RequestType.JOSE_SIGNER_CLASS, RequestType.CIPHER_CLASS,
      RequestType.TINK_SIGNATURE, RequestType.TINK_JWT_SIGNATURE, RequestType.SSH_SIGNATURE,
      RequestType.OPENPGP, RequestType.JSCH_KEY_TYPE, RequestType.SSH_SIGNATURE_LIST);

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
    return Severity.WARNING;
  }

  @Override
  public String description() {
    return "Quantum-vulnerable digital signature (RSA, RSASSA-PSS, DSA, ECDSA, EdDSA, pairing-based; TLS signature "
        + "schemes; XML signature methods; JWS algorithms; Bouncy Castle and Nimbus signers; Tink signature "
        + "parameters and primitives; Apache SSHD signatures; Bouncy Castle OpenPGP signers and signing keys; "
        + "PGPainless signing key types; JSch user key types and signature algorithm lists)";
  }

  @Override
  public String explanation() {
    return "RSA, RSASSA-PSS, DSA, ECDSA and EdDSA signatures rest on problems Shor's algorithm solves on "
        + "a large quantum computer, which could then forge them. The deadline is later than for key "
        + "establishment, because a signature only has to resist forgery when it is verified, but "
        + "long-lived signatures and trust anchors are exposed first. ML-DSA is not a drop-in: keys and "
        + "signatures are several times larger and every verifier must support it. Codekoll reports the "
        + "site and never rewrites code.";
  }

  @Override
  public String fix() {
    return "Sign with ML-DSA (FIPS 204, ML-DSA-65 by default); while verifiers differ, sign with both "
        + "algorithms (hybrid). ML-DSA is built into Java 24 and later "
        + "(Signature.getInstance(\"ML-DSA-65\")), JDK 17.0.21.1 and 21.0.13.1 also provide it by name, "
        + "and elsewhere Bouncy Castle PQC does. For JWS, "
        + "RFC 9964 registers ML-DSA-44, ML-DSA-65 and ML-DSA-87; for Google Tink, use MlDsaParameters or "
        + "CompositeMlDsaParameters (JwtMlDsaParameters for JWT) with Conscrypt on the classpath; for "
        + "OpenPGP, Bouncy Castle 1.87 signs with ML-DSA-65 and Ed25519 (MLDSA65_Ed25519); for SSH, TLS and "
        + "XML signatures the migration waits on certificates and on the platform offering "
        + "ML-DSA there.";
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

      /** Library signers and signer builders name their algorithm in the constructor call. */
      @Override
      public Void visitNewClass(NewClassTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitNewClass(node, ctx);
      }

      /** JOSE algorithm constants are field accesses, not calls. */
      @Override
      public Void visitMemberSelect(MemberSelectTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitMemberSelect(node, ctx);
      }

      /** Tink and SSHD constants used bare, through a static import. */
      @Override
      public Void visitIdentifier(IdentifierTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitIdentifier(node, ctx);
      }

      /** A reference to a library method that chooses an algorithm, as the call would (#166). */
      @Override
      public Void visitMemberReference(MemberReferenceTree node, RuleContext ctx) {
        check(node, ctx);
        return super.visitMemberReference(node, ctx);
      }

      private void check(Tree node, RuleContext ctx) {
        PqcSites.match(getCurrentPath(), ctx)
            .filter(request -> REPORTED.contains(request.type()))
            .filter(request -> !request.vulnerable().isEmpty())
            .filter(request -> request.type() != RequestType.OPENPGP || request.role() == Role.SIGNATURE)
            // A cipher engine that blinds for an RSA blind signature (RSABlindingEngine) signs; one
            // created for a signer's constructor is that signer's, which is reported instead.
            .filter(request -> request.type() != RequestType.CIPHER_CLASS
                || request.role() == Role.SIGNATURE && !PqcSites.onlyReachesSigners(getCurrentPath(), ctx))
            .ifPresent(request -> {
              List<String> names = request.vulnerableNames();
              if (request.type() == RequestType.SSH_SIGNATURE) {
                // A list of SSH signatures is one finding, at its first entry, naming them all.
                List<PqcSites.Request> listed =
                    PqcSites.listedWith(getCurrentPath(), ctx, RequestType.SSH_SIGNATURE);
                if (!listed.isEmpty()) {
                  if (!PqcSites.firstVulnerable(listed).equals(node)) {
                    return;
                  }
                  names = listed.stream().flatMap(entry -> entry.vulnerableNames().stream()).toList();
                }
              }
              ctx.report(node, request.type() == RequestType.SIGNER_CLASS
                      && PqcSites.wrapsSigningCipher(getCurrentPath(), ctx)
                  ? PqcGuidance.blindRsa(names)
                  : PqcGuidance.signature(request.type(), names, builtIn(ctx)));
            });
      }
    };
  }
}
