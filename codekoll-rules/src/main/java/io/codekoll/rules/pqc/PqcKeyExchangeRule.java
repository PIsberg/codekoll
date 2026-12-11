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
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * CK-PQC-KEY-EXCHANGE: key establishment a quantum computer can break (RSA encryption, (EC)DH, XDH,
 * DHKEM, HPKE, classical TLS groups and suites, TLS protocol lists that leave out TLS 1.3, JWE key
 * management, the Bouncy Castle and Nimbus classes that do the same, Google Tink hybrid
 * encryption parameters, Apache SSHD key exchange, Bouncy Castle OpenPGP encryption keys and JSch's
 * "kex" setting). Warning, not error: the
 * migration needs peers.
 */
public final class PqcKeyExchangeRule extends AbstractRule {

  private static final RuleId ID = new RuleId("CK-PQC-KEY-EXCHANGE");

  /** JSch's ML-KEM-768 with X25519 key exchange, present in the JSch releases that offer it. */
  private static final String JSCH_MLKEM_CLASS = "com.jcraft.jsch.DH25519MLKEM768";

  private static final Set<RequestType> REPORTED = EnumSet.of(RequestType.KEY_AGREEMENT,
      RequestType.KEM, RequestType.CIPHER, RequestType.TLS_NAMED_GROUP,
      RequestType.TLS_CIPHER_SUITE, RequestType.TLS_PROTOCOL, RequestType.JOSE_KEY_MANAGEMENT,
      RequestType.CIPHER_CLASS,
      RequestType.KEM_CLASS, RequestType.AGREEMENT_CLASS, RequestType.JOSE_ENCRYPTER_CLASS,
      RequestType.TINK_HYBRID, RequestType.SSH_KEX, RequestType.OPENPGP, RequestType.SSH_KEX_LIST);

  /** Classical agreement or KEM next to ML-KEM in one method is the recommended hybrid, not a finding. */
  private static final Set<RequestType> HYBRID_CANDIDATES = EnumSet.of(RequestType.KEY_AGREEMENT,
      RequestType.KEM, RequestType.AGREEMENT_CLASS, RequestType.KEM_CLASS);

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
    return "Quantum-vulnerable key establishment (RSA encryption, (EC)DH, XDH, DHKEM, HPKE, pairing-based, classical "
        + "TLS groups and suites, TLS protocol lists without TLS 1.3, JWE key management, Bouncy Castle "
        + "and Nimbus classes, Tink hybrid encryption parameters and primitives, Apache SSHD key exchange, "
        + "Bouncy Castle OpenPGP encryption keys, PGPainless key types and key ring templates, "
        + "JSch kex settings)";
  }

  @Override
  public String explanation() {
    return "RSA encryption, Diffie-Hellman, ECDH, XDH, DHKEM and HPKE rest on problems Shor's algorithm "
        + "solves on a large quantum computer. Key establishment is the urgent case: traffic recorded "
        + "today can be decrypted once such a computer exists (harvest now, decrypt later). ML-KEM is "
        + "not a drop-in: it encapsulates a shared secret instead of encrypting or agreeing on one, "
        + "Cipher.getInstance(\"ML-KEM\") does not exist, and every peer must support it. Codekoll "
        + "reports the site and never rewrites code.";
  }

  @Override
  public String fix() {
    return "Move key establishment to ML-KEM (FIPS 203, ML-KEM-768 by default) and run it hybrid with "
        + "the classical algorithm until every peer migrates. ML-KEM is built into Java 24 and later "
        + "(KEM.getInstance(\"ML-KEM-768\")), JDK 17.0.21.1 and 21.0.13.1 also provide it by name, and "
        + "elsewhere Bouncy Castle PQC does. The finding "
        + "names the fix for its site: for TLS, list the hybrid group X25519MLKEM768 first (JDK 25.0.5+ "
        + "and 27+ offer it and enable it by default; the client's list order decides, and a JDK "
        + "without the group skips the name), prefer TLS 1.3 suites and keep TLSv1.3 in every "
        + "protocol list (the hybrid group is TLS 1.3 only); for RSA or ECIES "
        + "encryption, encapsulate an AES key with ML-KEM and encrypt with AES/GCM; for JWE, move to an "
        + "ML-KEM algorithm once the JOSE library supports one; for Tink hybrid encryption, use its X-Wing "
        + "KEM (ML-KEM-768 with X25519); for Apache SSHD, list mlkem768x25519 first or keep its default "
        + "key exchange list; for OpenPGP, Bouncy Castle 1.87 encrypts with ML-KEM-768 and X25519 "
        + "(MLKEM768_X25519); for JSch, drop the kex setting (its default leads with "
        + "mlkem768x25519-sha256) or list that first.";
  }

  @Override
  protected TreePathScanner<Void, RuleContext> scanner() {
    return new TreePathScanner<>() {
      /** Resolved on the first finding only: most units have none and must not load platform symbols. */
      private @Nullable Boolean builtIn;
      private @Nullable Boolean jschMlKem;

      @Override
      public Void visitCompilationUnit(CompilationUnitTree node, RuleContext ctx) {
        if (SourceKinds.isTestSource(ctx)) {
          return null;
        }
        builtIn = null;
        jschMlKem = null;
        return super.visitCompilationUnit(node, ctx);
      }

      /** Whether the JSch on the classpath has ML-KEM key exchange; resolved on first use per unit. */
      private boolean jschHasMlKem(RuleContext ctx) {
        Boolean known = jschMlKem;
        if (known == null) {
          known = ctx.elements().getTypeElement(JSCH_MLKEM_CLASS) != null;
          jschMlKem = known;
        }
        return known;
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

      /** Library classes name their algorithm in the constructor call. */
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
            // OpenPGP sites carry their use: signatures and keys that do both go to the other rules.
            .filter(request -> request.type() != RequestType.OPENPGP
                || request.role() == Role.KEY_ESTABLISHMENT)
            // RSABlindingEngine is a cipher engine that blinds for a signature: the signature rule's.
            .filter(request -> request.type() != RequestType.CIPHER_CLASS
                || request.role() == Role.KEY_ESTABLISHMENT)
            // An engine that only reaches signers' constructors signs; the signature rule reports
            // the signer.
            .filter(request -> request.type() != RequestType.CIPHER_CLASS
                || !PqcSites.onlyReachesSigners(getCurrentPath(), ctx))
            // A Tink subtle ECIES KEM beside ML-KEM is a library KEM in a hybrid, as Bouncy Castle's is.
            .filter(request -> !HYBRID_CANDIDATES.contains(request.type()) && !PqcSites.isTinkSubtleKem(request)
                || !PqcSites.enclosingMethodContains(getCurrentPath(), ctx,
                    // A TLS group list configures connections, not this method's own exchange.
                    // An OpenPGP key generator configures OpenPGP, not this exchange, either.
                    other -> other.type() != RequestType.TLS_NAMED_GROUP
                        && other.type() != RequestType.OPENPGP
                        && other.type() != RequestType.SSH_KEX_LIST
                        && other.type() != RequestType.SSH_KEX
                        && other.selectsPostQuantum(Family.ML_KEM)))
            .ifPresent(request -> {
              @Nullable String message = message(request, ctx);
              if (message != null) {
                ctx.report(node, message);
              }
            });
      }

      /**
       * A TLS group list is ordered: led by a post-quantum group it keeps its classical groups as
       * fallback and is not a finding; with classical groups ahead of that group, those are.
       */
      private @Nullable String message(PqcSites.Request request, RuleContext ctx) {
        if (request.type() == RequestType.SSH_KEX) {
          return sshKexMessage(request, ctx);
        }
        if (request.type() == RequestType.SSH_KEX_LIST) {
          return sshKexListMessage(request, ctx);
        }
        if (request.type() == RequestType.TLS_PROTOCOL && request.tree() instanceof NewClassTree) {
          return PqcGuidance.tlsProtocolsWithSuites(request.vulnerableNames(),
              PqcSites.constructorSuites(getCurrentPath(), ctx),
              PqcSites.constructorSuitesComplete(getCurrentPath(), ctx));
        }
        Optional<String> postQuantum = request.type() == RequestType.TLS_NAMED_GROUP
            ? request.firstPostQuantum(Family.ML_KEM)
            : Optional.empty();
        if (postQuantum.isEmpty()) {
          return PqcGuidance.keyEstablishment(request.type(), request.family(),
              request.vulnerableNames(), builtIn(ctx));
        }
        List<String> ahead = request.vulnerableNamesAheadOf(Family.ML_KEM);
        return ahead.isEmpty() ? null : PqcGuidance.tlsGroupOrder(ahead, postQuantum.get());
      }

      /**
       * A JSch "kex" setting or an SSHD list parsed from wire names is one ordered list: led by a
       * post-quantum entry, its classical entries are the fallback; with classical entries ahead of
       * the first post-quantum one, those are reported.
       */
      private @Nullable String sshKexListMessage(PqcSites.Request request, RuleContext ctx) {
        List<String> ahead = new ArrayList<>();
        boolean sshd = PqcSites.isSshdKexList(request.tree());
        boolean configured = PqcSites.isSshdConfigureKex(request.tree());
        for (PqcSites.Named named : request.names()) {
          if (named.classification() instanceof Classification.PostQuantum) {
            if (ahead.isEmpty()) {
              return null;
            }
            if (PqcSites.isSshdValues(request.tree())) {
              return PqcGuidance.sshdValuesOrder(PqcSites.sshdAllConstantsLabel(request.tree()), ahead,
                  named.written());
            }
            return sshd ? PqcGuidance.sshdKexListOrder(ahead, named.written(), configured)
                : PqcGuidance.jschKexOrder(ahead, named.written());
          }
          ahead.add(named.written());
        }
        if (!sshd) {
          return PqcGuidance.jschKex(ahead, jschHasMlKem(ctx));
        }
        // As for SSHD constants: a method that starts from SSHD's defaults or names a post-quantum
        // entry elsewhere builds its list some other way. configureKeyExchanges replaces the
        // manager's list, so reading the defaults in the same method does not excuse it.
        return !configured && PqcSites.enclosingMethodUsesSshdDefaults(getCurrentPath())
            || PqcSites.enclosingMethodNamesSshdPostQuantum(getCurrentPath(), ctx)
            ? null
            : PqcGuidance.sshdKexList(ahead, configured);
      }

      /**
       * SSH key exchange is an ordered list, reported once at its first classical entry. A
       * post-quantum entry ahead of every classical one makes them the fallback; one behind some of
       * them is an order problem naming those. A list without one, or an entry outside a list, is
       * silent when the method also names a post-quantum entry or starts from SSHD's defaults: the
       * list is then built some other way, and the pack prefers a missed finding to a wrong one.
       */
      private @Nullable String sshKexMessage(PqcSites.Request request, RuleContext ctx) {
        List<PqcSites.Request> listed = PqcSites.listedWith(getCurrentPath(), ctx, RequestType.SSH_KEX);
        List<String> names = request.vulnerableNames();
        if (!listed.isEmpty()) {
          if (!PqcSites.firstVulnerable(listed).equals(request.tree())) {
            return null;
          }
          List<String> ahead = new ArrayList<>();
          for (PqcSites.Request entry : listed) {
            if (entry.allPostQuantum()) {
              return ahead.isEmpty() ? null : PqcGuidance.sshKexOrder(ahead, entry.names().get(0).written());
            }
            ahead.addAll(entry.vulnerableNames());
          }
          names = ahead;
        }
        if (PqcSites.enclosingMethodUsesSshdDefaults(getCurrentPath())
            || PqcSites.enclosingMethodNamesSshdPostQuantum(getCurrentPath(), ctx)) {
          return null;
        }
        return PqcGuidance.keyEstablishment(request.type(), request.family(), names, builtIn(ctx));
      }
    };
  }
}
