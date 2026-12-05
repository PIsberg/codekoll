package io.codekoll.rules.pqc;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import org.jspecify.annotations.Nullable;

/**
 * Finding messages for the pqc rules. The advice follows the site (a TLS group list, an RSA cipher,
 * a JWE algorithm need different fixes) and what the analyzed project's platform provides.
 */
final class PqcGuidance {

  private static final String KEM_CALL = "KEM.getInstance(\"ML-KEM-768\")";
  private static final String DSA_CALL = "Signature.getInstance(\"ML-DSA-65\")";
  private static final String NOT_BUILT_IN =
      "not built into this project's Java release: use Bouncy Castle PQC or target Java 24+";

  /**
   * The hybrid TLS 1.3 group and the JDKs verified to offer it, first in their default list:
   * Temurin and Oracle 25.0.5, Oracle 27.0.1. Absent from Oracle 21.0.13 and OpenJDK 24.0.1, where a
   * handshake with the name in {@code setNamedGroups} or {@code jdk.tls.namedGroups} still succeeds
   * on the classical groups: the unknown name is skipped. The group is a runtime name, so the
   * analyzed release cannot tell whether the deployed JDK has it.
   */
  private static final String HYBRID_GROUP = "X25519MLKEM768";
  private static final String HYBRID_JDKS = "JDK 25.0.5+ and 27+";

  private PqcGuidance() {}

  /**
   * Whether the target platform has ML-KEM and ML-DSA built in. javac resolves platform classes for
   * the {@code --release} it compiles against, so the constants JDK 24 added to
   * {@code NamedParameterSpec} are visible exactly when the project targets release 24 or later.
   */
  static boolean builtInPqc(Elements elements) {
    @Nullable TypeElement spec = elements.getTypeElement("java.security.spec.NamedParameterSpec");
    if (spec == null) {
      return false;
    }
    Set<String> fields = ElementFilter.fieldsIn(spec.getEnclosedElements()).stream()
        .map(field -> field.getSimpleName().toString())
        .collect(Collectors.toSet());
    return fields.contains("ML_KEM_768") && fields.contains("ML_DSA_65");
  }

  /** Advice for quantum-vulnerable key establishment requested through {@code type}. */
  static String keyEstablishment(RequestType type, Family family, List<String> names, boolean builtIn) {
    String written = String.join(", ", names);
    String mlKem = "ML-KEM (FIPS 203), " + availability(builtIn, KEM_CALL);
    return switch (type) {
      case TLS_NAMED_GROUP -> written + " TLS key exchange is quantum-vulnerable: recorded traffic can "
          + "be decrypted later. Put the hybrid group " + HYBRID_GROUP + " first and keep " + written
          + " as fallback: " + HYBRID_JDKS + " support it and enable it by default, so a list without "
          + "it turns it off. A JDK that lacks the group skips the name.";
      case TLS_PROTOCOL -> "The protocol list " + written + " leaves out TLSv1.3, and every "
          + "post-quantum TLS group, " + HYBRID_GROUP + " included, needs TLS 1.3: the key exchange "
          + "stays classical and recorded traffic can be decrypted later. Add TLSv1.3 to the list: "
          + HYBRID_JDKS + " then negotiate " + HYBRID_GROUP + " by default, and a named-group list set "
          + "elsewhere must lead with it.";
      case TLS_CIPHER_SUITE -> written + " TLS 1.2 key exchange is quantum-vulnerable: recorded traffic "
          + "can be decrypted later, and TLS 1.2 cannot negotiate a post-quantum group. Prefer TLS 1.3 "
          + "suites (TLS_AES_256_GCM_SHA384, TLS_AES_128_GCM_SHA256): their key exchange follows the "
          + "named groups, where " + HYBRID_GROUP + " adds ML-KEM on " + HYBRID_JDKS + ".";
      case JOSE_KEY_MANAGEMENT, JOSE_ENCRYPTER_CLASS -> written + " JWE key management is "
          + "quantum-vulnerable: tokens encrypted today can be decrypted later. Move to an ML-KEM "
          + "algorithm once your JOSE library and its peers support one; until then prefer symmetric "
          + "key management (dir, A256KW) where both sides can share a key, and keep encrypted tokens "
          + "short-lived.";
      case KEM, KEM_CLASS -> written + " key encapsulation is quantum-vulnerable: traffic recorded "
          + "today can be decrypted later. Switch to " + mlKem + "; the KEM API stays the same.";
      case CIPHER, CIPHER_CLASS -> family == Family.HPKE
          ? written + " encryption is quantum-vulnerable: every KEM the JDK's HPKE offers is a classical "
              + "DHKEM, so data encrypted today can be decrypted later. Encapsulate an AES key with "
              + mlKem + ", and encrypt with AES/GCM under that key."
          : written + " encryption is quantum-vulnerable: data encrypted today can be decrypted later. "
              + "ML-KEM is not a cipher (there is no Cipher.getInstance(\"ML-KEM\")): encapsulate an "
              + "AES key with " + mlKem + ", and encrypt with AES/GCM under that key.";
      default -> written + " key agreement is quantum-vulnerable: traffic recorded today can be "
          + "decrypted later. Add " + mlKem + ", and derive the key from both shared secrets (hybrid) "
          + "until every peer supports ML-KEM.";
    };
  }

  /**
   * Advice for a TLS group list that names a post-quantum group behind classical ones. In handshakes
   * on Temurin 25.0.5 and Oracle 27.0.1 a client list of {@code x25519, X25519MLKEM768} negotiated
   * x25519 with a server that prefers the hybrid group, and a server list in that order negotiated
   * the hybrid group with a client that prefers it: the client's order decides.
   */
  static String tlsGroupOrder(List<String> ahead, String postQuantum) {
    String written = String.join(", ", ahead);
    return written + " " + (ahead.size() == 1 ? "is" : "are") + " listed before the post-quantum group "
        + postQuantum + ": a JDK client offers its groups in this order and a JDK server takes the first "
        + "one it supports, so the key exchange stays classical and recorded traffic can be decrypted "
        + "later. Move " + postQuantum + " to the front and keep " + written + " as fallback.";
  }

  /** Advice for a quantum-vulnerable signature requested through {@code type}. */
  static String signature(RequestType type, List<String> names, boolean builtIn) {
    String written = String.join(", ", names);
    String threat = " are quantum-vulnerable: a future quantum computer can forge them. ";
    return switch (type) {
      case TLS_SIGNATURE_SCHEME -> written + " TLS signatures" + threat
          + "The migration happens in certificates and peers: plan ML-DSA certificates with your CA, "
          + "and add ML-DSA schemes here once your JDK's TLS stack offers them.";
      case XML_SIGNATURE_METHOD -> written + " XML signatures" + threat
          + "Sign with ML-DSA once your XML Signature stack defines an ML-DSA SignatureMethod (the "
          + "JDK's has none up to JDK 27), and list long-lived signed documents now: they will need "
          + "re-signing.";
      case JOSE_SIGNATURE, JOSE_SIGNER_CLASS -> written + " JWS signatures"
          + threat + "Move to ML-DSA-65 (RFC 9964) once your JWT library "
          + "and every verifier support it, and keep tokens short-lived meanwhile.";
      default -> written + " signatures" + threat + "Replace with ML-DSA "
          + "(FIPS 204), " + availability(builtIn, DSA_CALL) + "; sign with both while verifiers "
          + "migrate.";
    };
  }

  static String keyMaterial(List<String> names, Role role, boolean builtIn) {
    String use;
    String replacement;
    String calls;
    switch (role) {
      case KEY_ESTABLISHMENT -> {
        use = "key establishment";
        replacement = "ML-KEM";
        calls = KEM_CALL;
      }
      case SIGNATURE -> {
        use = "signatures";
        replacement = "ML-DSA";
        calls = DSA_CALL;
      }
      default -> {
        use = "signatures or key establishment";
        replacement = "ML-KEM or ML-DSA";
        calls = KEM_CALL + ", " + DSA_CALL;
      }
    }
    return String.join(", ", names) + " key material is quantum-vulnerable (used for " + use + "). "
        + "Plan its replacement with " + replacement + ", " + availability(builtIn, calls) + ".";
  }

  private static String availability(boolean builtIn, String calls) {
    return builtIn ? "built into this project's Java platform (" + calls + ")" : NOT_BUILT_IN;
  }
}
