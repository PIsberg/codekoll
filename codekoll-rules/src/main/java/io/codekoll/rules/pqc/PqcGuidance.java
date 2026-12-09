package io.codekoll.rules.pqc;

import java.util.List;
import java.util.Locale;
import java.util.Map;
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
  /**
   * The updates verified to register ML-KEM and ML-DSA by name below Java 24 (#149): a provider
   * listing and an ML-KEM and ML-DSA round trip run on Oracle 17.0.21.1 and 21.0.13.1; Temurin
   * 17.0.21.1+2 and 21.0.13.1+2 and Corretto 17.0.21_1 and 21.0.13_1 ship a byte-identical SunJCE
   * class and an equivalent SUN provider, which register both unconditionally (read from their
   * images, not run). {@code javax.crypto.KEM} is Java 17 API too since Java SE 17 Maintenance
   * Release 1, which 17.0.21.1 implements. Earlier updates were not checked, so none is named.
   */
  private static final String BACKPORT_UPDATES = "JDK 17.0.21.1 and 21.0.13.1";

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
    @Nullable String noDropIn = withoutDropIn(names, Role.KEY_ESTABLISHMENT, switch (type) {
      case KEY_AGREEMENT, AGREEMENT_CLASS -> " key agreement is";
      case KEM, KEM_CLASS -> " key encapsulation is";
      case CIPHER, CIPHER_CLASS -> " encryption is";
      default -> " key establishment is";
    });
    if (noDropIn != null) {
      return noDropIn;
    }
    String mlKem = "ML-KEM (FIPS 203)" + builtInCalls(builtIn, KEM_CALL);
    String kemNote = backportNote(builtIn, "ML-KEM", KEM_CALL);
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
      case TINK_HYBRID -> written + " hybrid encryption is quantum-vulnerable: data encrypted today "
          + "can be decrypted later. Tink 1.24's HPKE offers X-Wing, a KEM combining ML-KEM-768 and "
          + "X25519: use PredefinedHybridParameters.HPKE_XWING_HKDF_SHA256_CHACHA20_POLY1305, or "
          + "HpkeParameters with KemId.X_WING. Tink runs X-Wing through Conscrypt, which must be on the "
          + "classpath.";
      case SSH_KEX -> written + " SSH key exchange is quantum-vulnerable: recorded sessions can be "
          + "decrypted later. Apache SSHD 2.20.1 offers the hybrids mlkem768x25519 (ML-KEM-768 with "
          + "X25519) and sntrup761x25519: put BuiltinDHFactories.mlkem768x25519 first and keep " + written
          + " as fallback, or keep BaseBuilder.DEFAULT_KEX_PREFERENCE, which leads with both. SSHD runs "
          + "both through Bouncy Castle, which must be on the classpath (1.84 or later for ML-KEM): "
          + "without it SSHD drops them from its defaults without a word.";
      case OPENPGP -> openPgp(names, Role.KEY_ESTABLISHMENT);
      case SSH_KEX_LIST -> jschKex(names, true);
      case KEM, KEM_CLASS -> written + " key encapsulation is quantum-vulnerable: traffic recorded "
          + "today can be decrypted later. Switch to " + mlKem + "; the KEM API stays the same." + kemNote;
      case CIPHER, CIPHER_CLASS -> family == Family.HPKE
          ? written + " encryption is quantum-vulnerable: every KEM the JDK's HPKE offers is a classical "
              + "DHKEM, so data encrypted today can be decrypted later. Encapsulate an AES key with "
              + mlKem + ", and encrypt with AES/GCM under that key." + kemNote
          : written + " encryption is quantum-vulnerable: data encrypted today can be decrypted later. "
              + "ML-KEM is not a cipher (there is no Cipher.getInstance(\"ML-KEM\")): encapsulate an "
              + "AES key with " + mlKem + ", and encrypt with AES/GCM under that key." + kemNote;
      default -> written + " key agreement is quantum-vulnerable: traffic recorded today can be "
          + "decrypted later. Add " + mlKem + ", and derive the key from both shared secrets (hybrid) "
          + "until every peer supports ML-KEM." + kemNote;
    };
  }

  /**
   * Advice for {@code new SSLParameters(suites, protocols)} whose protocol list leaves out TLSv1.3,
   * naming the TLS 1.2 suites passed with it. JSSE drops an enabled protocol that no enabled suite
   * can run (HandshakeContext.getActiveProtocols, JDK 25), so a suite list without a TLS 1.3 suite
   * keeps TLS 1.3 off even once TLSv1.3 is added. {@code complete}: every suite is a constant, so a
   * missing TLS 1.3 suite is really missing. TLS 1.3 suites are the five TLS_AES_* and
   * TLS_CHACHA20_* names; the catalog classifies them as not asymmetric, like the SCSV and PSK ones,
   * so it cannot tell them apart.
   */
  static String tlsProtocolsWithSuites(List<String> protocols, List<String> suites, boolean complete) {
    List<String> classical = suites.stream()
        .filter(suite -> PqcCatalog.classify(RequestType.TLS_CIPHER_SUITE, suite)
            .filter(Classification.Vulnerable.class::isInstance).isPresent())
        .toList();
    boolean needsTls13Suite = complete && !suites.isEmpty() && suites.stream()
        .noneMatch(suite -> suite.startsWith("TLS_AES_") || suite.startsWith("TLS_CHACHA20_"));
    String written = String.join(", ", protocols);
    StringBuilder message = new StringBuilder("The protocol list ").append(written)
        .append(" leaves out TLSv1.3, and every post-quantum TLS group, ").append(HYBRID_GROUP)
        .append(" included, needs TLS 1.3: the key exchange stays classical and recorded traffic can be "
            + "decrypted later.");
    if (!classical.isEmpty()) {
      message.append(" The suite").append(classical.size() == 1 ? " " : "s ")
          .append(String.join(", ", classical)).append(" passed with it ")
          .append(classical.size() == 1 ? "is" : "are").append(" TLS 1.2 only, with classical key exchange.");
    }
    message.append(" Add TLSv1.3 to the protocol list");
    if (needsTls13Suite) {
      message.append(", and add a TLS 1.3 suite (TLS_AES_256_GCM_SHA384, TLS_AES_128_GCM_SHA256) to the "
          + "suite list, since JSSE turns off a protocol that no enabled suite can run");
    }
    return message.append(": ").append(HYBRID_JDKS).append(" then negotiate ").append(HYBRID_GROUP)
        .append(" by default, and a named-group list set elsewhere must lead with it.").toString();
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

  /**
   * Advice for SSH key exchange listed ahead of a post-quantum one. The client's first algorithm
   * that the server also supports is chosen (RFC 4253, section 7.1), so the earlier entries win.
   */
  static String sshKexOrder(List<String> ahead, String postQuantum) {
    String written = String.join(", ", ahead);
    return written + " " + (ahead.size() == 1 ? "is" : "are") + " listed before the post-quantum key "
        + "exchange " + postQuantum + ": an SSH client takes the first entry of its list that the server "
        + "also supports, so the key exchange stays classical and recorded sessions can be decrypted "
        + "later. Move " + postQuantum + " to the front and keep " + written + " as fallback.";
  }

  /** Advice for a quantum-vulnerable OpenPGP algorithm choice, by its role. */
  static String openPgp(List<String> names, Role role) {
    String written = String.join(", ", names);
    String pgpainless = names.stream().anyMatch(name -> name.startsWith(PqcSites.PGPAINLESS))
        ? " PGPainless 2.0.5 has no post-quantum KeyType or key ring template: build such a key with "
            + "PGPainless._buildKey(), which returns Bouncy Castle's OpenPGPKeyGenerator."
        : "";
    String support = pgpainless + " Bouncy Castle generates the post-quantum algorithms only for version 6 keys (it "
        + "cites RFC 9980, 3.5); only generateMLKEM768X25519KeyPair() may also add a subkey to a version 4 "
        + "key. Correspondents' OpenPGP software must support these algorithms before they can read or "
        + "verify what you produce.";
    return switch (role) {
      case KEY_ESTABLISHMENT -> written + " OpenPGP encryption is quantum-vulnerable: messages encrypted "
          + "today can be decrypted later. Bouncy Castle 1.87 offers ML-KEM-768 with X25519 "
          + "(PublicKeyAlgorithmTags.MLKEM768_X25519): generate a key with "
          + "OpenPGPKeyGenerator.mlDsa65Ed25519MlKem768X25519Key(...), or an encryption subkey with "
          + "PGPKeyPairGenerator.generateMLKEM768X25519KeyPair()." + support;
      case SIGNATURE -> written + " OpenPGP signatures are quantum-vulnerable: a future quantum computer "
          + "can forge them. Bouncy Castle 1.87 signs with ML-DSA-65 and Ed25519 together "
          + "(PublicKeyAlgorithmTags.MLDSA65_Ed25519, PGPKeyPairGenerator.generateMLDSA65Ed25519KeyPair()) "
          + "and with SLH-DSA." + support;
      default -> written + " OpenPGP keys are quantum-vulnerable (used for signatures and encryption). "
          + "Plan their replacement: Bouncy Castle 1.87 generates an ML-DSA-65 and Ed25519 signing key "
          + "with an ML-KEM-768 and X25519 encryption subkey through "
          + "OpenPGPKeyGenerator.mlDsa65Ed25519MlKem768X25519Key(...)." + support;
    };
  }

  /**
   * What JSch needs at run time. Read from JSch 2.28.9: from Java 24 it registers its JDK-backed
   * ML-KEM, below that the Bouncy Castle one, whose classes 1.84 is the first local bcprov-jdk18on to
   * have (1.81 to 1.83 lack them); Session.checkKex drops an entry it cannot load, logging at INFO.
   */
  private static final String JSCH_RUNTIME = " Below Java 24 JSch runs ML-KEM through Bouncy Castle "
      + "1.84 or later (1.83 lacks the classes it loads), and it drops an entry it cannot run without an "
      + "error, so check the negotiated algorithm.";

  /**
   * Advice for a JSch "kex" list without a post-quantum entry. {@code hasMlKem}: the JSch on the
   * classpath has its ML-KEM key exchange class; without it, dropping the setting keeps a classical
   * default.
   */
  static String jschKex(List<String> names, boolean hasMlKem) {
    String written = String.join(", ", names);
    String threat = written + " SSH key exchange is quantum-vulnerable: recorded sessions can be "
        + "decrypted later. ";
    return (hasMlKem
        ? threat + "The JSch on this classpath offers mlkem768x25519-sha256 (ML-KEM-768 with X25519) and "
            + "leads its default kex list with it: drop the kex setting to keep that default, or put "
            + "mlkem768x25519-sha256 first and keep " + written + " as fallback."
        : threat + "The JSch on this classpath predates ML-KEM key exchange: upgrade to a current "
            + "com.github.mwiede:jsch (2.28.9 has it, first in its default kex list), then remove the "
            + "kex setting or put mlkem768x25519-sha256 first.") + JSCH_RUNTIME;
  }

  /** Advice for a JSch "kex" list with classical entries ahead of a post-quantum one. */
  static String jschKexOrder(List<String> ahead, String postQuantum) {
    return sshKexOrder(ahead, postQuantum) + JSCH_RUNTIME;
  }

  /**
   * SSHD 2.20.1 runs both post-quantum hybrids through Bouncy Castle on every Java version; ML-KEM
   * needs 1.84 or later (MLKEMParameters is absent from 1.81 to 1.83, read with javap).
   */
  private static final String SSHD_NEEDS_BC = " SSHD runs mlkem768x25519-sha256 and sntrup761x25519-sha512 "
      + "through Bouncy Castle, which must be on the classpath (1.84 or later for ML-KEM): without it they "
      + "are unsupported, and ";

  /** What drops an unsupported entry: the caller's own setUpTransformedFactories, or the call's flag. */
  private static String sshdRuntime(boolean configured) {
    return SSHD_NEEDS_BC + (configured
        ? "configureKeyExchanges drops them when ignoreUnsupported is true, leaving the classical entries."
        : "NamedFactory.setUpTransformedFactories(true, ...) drops them, leaving the classical entries.");
  }

  /**
   * Advice for an SSHD key exchange list parsed from wire names, without a post-quantum entry.
   * {@code configured}: the list was given to configureKeyExchanges, which replaces the manager's
   * list; without the call the manager keeps SSHD's defaults.
   */
  static String sshdKexList(List<String> names, boolean configured) {
    String written = String.join(", ", names);
    return written + " SSH key exchange is quantum-vulnerable: recorded sessions can be decrypted later. "
        + "Apache SSHD 2.20.1 offers mlkem768x25519-sha256 (ML-KEM-768 with X25519) and "
        + "sntrup761x25519-sha512: put one first in the list and keep " + written + " as fallback, or "
        + (configured
            ? "remove the configureKeyExchanges call, or the KexAlgorithms property it reads, to keep SSHD's "
                + "defaults, which lead with both."
            : "keep BaseBuilder.DEFAULT_KEX_PREFERENCE, which leads with both.")
        + sshdRuntime(configured);
  }

  /**
   * Advice for {@code BuiltinDHFactories.VALUES}, {@code values()} or {@code EnumSet.allOf} handed on as
   * a list, written as {@code label}: its order is the enum's, so it cannot be reordered, only replaced.
   */
  static String sshdValuesOrder(String label, List<String> ahead, String postQuantum) {
    String written = String.join(", ", ahead);
    return label + " lists every key exchange in declaration order, so " + written
        + (ahead.size() == 1 ? " comes" : " come") + " before the post-quantum key exchange " + postQuantum
        + ": an SSH client takes the first entry of its list that the server also supports, so the key "
        + "exchange stays classical and recorded sessions can be decrypted later. Use "
        + "BaseBuilder.DEFAULT_KEX_PREFERENCE, which leads with mlkem768x25519 and sntrup761x25519, or a "
        + "list that starts with " + postQuantum + "." + sshdRuntime(false);
  }

  /** Advice for an SSHD key exchange list with classical entries ahead of a post-quantum one. */
  static String sshdKexListOrder(List<String> ahead, String postQuantum, boolean configured) {
    return sshKexOrder(ahead, postQuantum) + sshdRuntime(configured);
  }

  /** Advice for a quantum-vulnerable signature requested through {@code type}. */
  static String signature(RequestType type, List<String> names, boolean builtIn) {
    String written = String.join(", ", names);
    @Nullable String noDropIn = withoutDropIn(names, Role.SIGNATURE, " signatures are");
    if (noDropIn != null) {
      return noDropIn;
    }
    String threat = " are quantum-vulnerable: a future quantum computer can forge them. ";
    return switch (type) {
      case TLS_SIGNATURE_SCHEME -> written + " TLS signatures" + threat
          + "The migration happens in certificates and peers: plan ML-DSA certificates with your CA, "
          + "and add ML-DSA schemes here once your JDK's TLS stack offers them.";
      case XML_SIGNATURE_METHOD -> written + " XML signatures" + threat
          + "Sign with ML-DSA once your XML Signature stack defines an ML-DSA SignatureMethod (the "
          + "JDK's has none up to JDK 27), and list long-lived signed documents now: they will need "
          + "re-signing.";
      case TINK_SIGNATURE -> written + " signatures" + threat + "Tink 1.24 signs with ML-DSA: use "
          + "PredefinedSignatureParameters.ML_DSA_65 (MlDsaParameters), or CompositeMlDsaParameters to "
          + "sign with ML-DSA and a classical algorithm together while verifiers migrate. Tink runs "
          + "both through Conscrypt, which must be on the classpath, and registers them in "
          + "SignatureConfig2026.get() (ML-DSA alone also through MlDsaSignKeyManager.registerPair()).";
      case TINK_JWT_SIGNATURE -> written + " JWT signatures" + threat + "Tink 1.24 has "
          + "JwtMlDsaParameters (ML-DSA-65 per RFC 9964; KeyTemplates.get(\"JWT_ML_DSA_65\") once "
          + "JwtSignatureConfig.register() has run): move to it once every verifier supports it, and keep "
          + "tokens short-lived meanwhile.";
      case SSH_SIGNATURE -> written + " SSH signatures" + threat + "Apache SSHD 2.20.1 has no "
          + "post-quantum signature algorithm, so nothing can replace " + written + " yet: list the "
          + "host and user keys it signs with, which will need ML-DSA replacements once SSH defines "
          + "them.";
      case OPENPGP -> openPgp(names, Role.SIGNATURE);
      case SSH_SIGNATURE_LIST -> written + " SSH signatures" + threat + "JSch 2.28.9 has no post-quantum "
          + "signature algorithm, so nothing can replace " + written + " yet: list the host keys it accepts "
          + "and the user keys it offers, which will need ML-DSA replacements once SSH defines them.";
      case JSCH_KEY_TYPE -> written + " SSH user key signatures" + threat + "JSch 2.28.9 has no post-quantum key "
          + "type, so nothing can replace " + written + " yet: list the keys it generates, which will need "
          + "replacing once SSH defines ML-DSA keys.";
      case JOSE_SIGNATURE, JOSE_SIGNER_CLASS -> written + " JWS signatures"
          + threat + "Move to ML-DSA-65 (RFC 9964) once your JWT library "
          + "and every verifier support it, and keep tokens short-lived meanwhile.";
      default -> written + " signatures" + threat + "Replace with ML-DSA (FIPS 204)"
          + builtInCalls(builtIn, DSA_CALL) + "; sign with both while verifiers migrate."
          + backportNote(builtIn, "ML-DSA", DSA_CALL);
    };
  }

  /** Bouncy Castle schemes without a drop-in post-quantum replacement (#150). */
  private enum NoDropIn { IDENTITY_BASED, BLS, BIP340, BLIND_RSA, NACCACHE_STERN }

  private static final Map<String, NoDropIn> NO_DROP_IN = Map.ofEntries(
      Map.entry("SM9Signer", NoDropIn.IDENTITY_BASED),
      Map.entry("SM9KeyExchange", NoDropIn.IDENTITY_BASED),
      Map.entry("SM9KEMGenerator", NoDropIn.IDENTITY_BASED),
      Map.entry("SM9KEMExtractor", NoDropIn.IDENTITY_BASED),
      Map.entry("SM9Engine", NoDropIn.IDENTITY_BASED),
      Map.entry("SM9SigMasterKeyPairGenerator", NoDropIn.IDENTITY_BASED),
      Map.entry("SM9EncMasterKeyPairGenerator", NoDropIn.IDENTITY_BASED),
      Map.entry("SAKKEKEMSGenerator", NoDropIn.IDENTITY_BASED),
      Map.entry("SAKKEKEMExtractor", NoDropIn.IDENTITY_BASED),
      Map.entry("ECCSISigner", NoDropIn.IDENTITY_BASED),
      Map.entry("ECCSIKeyPairGenerator", NoDropIn.IDENTITY_BASED),
      Map.entry("BLSSigner", NoDropIn.BLS),
      Map.entry("BLSKeyPairGenerator", NoDropIn.BLS),
      Map.entry("BLS12_381BasicScheme", NoDropIn.BLS),
      Map.entry("BLS12_381MessageAugmentation", NoDropIn.BLS),
      Map.entry("BLS12_381ProofOfPossession", NoDropIn.BLS),
      Map.entry("BLS12_381Aggregation", NoDropIn.BLS),
      Map.entry("BLS12_381G2HashToCurve", NoDropIn.BLS),
      Map.entry("BIP340Signer", NoDropIn.BIP340),
      Map.entry("RSABlindSignatureClient", NoDropIn.BLIND_RSA),
      Map.entry("RSABlindSignatureServer", NoDropIn.BLIND_RSA),
      Map.entry("RSABlindingEngine", NoDropIn.BLIND_RSA),
      Map.entry("NaccacheSternEngine", NoDropIn.NACCACHE_STERN),
      Map.entry("NaccacheSternKeyPairGenerator", NoDropIn.NACCACHE_STERN));

  /** The library classes with advice of their own, for the test that keeps them catalog rows. */
  static Set<String> classesWithOwnAdvice() {
    return NO_DROP_IN.keySet();
  }

  /**
   * Advice for a single name whose scheme has no drop-in post-quantum replacement, or null for any
   * other site: a Bouncy Castle class, or one of Bouncy Castle's SM9 JCA names (SM9, SM9-KEM,
   * SM9-SIGN, SM9-ENC). {@code subject} says what the site does: " signatures are", " keys are",
   * " key agreement is".
   */
  static @Nullable String withoutDropIn(List<String> names, Role role, String subject) {
    if (names.size() != 1) {
      return null;
    }
    String written = names.get(0);
    @Nullable NoDropIn scheme = NO_DROP_IN.get(written);
    if (scheme == null && written.toUpperCase(Locale.ROOT).startsWith("SM9")) {
      scheme = NoDropIn.IDENTITY_BASED;
    }
    return scheme == null ? null : noDropIn(written, scheme, role, subject);
  }

  /** Advice for a library signer built on a cipher engine that blinds (new PSSSigner(new RSABlindingEngine(), ...)). */
  static String blindRsa(List<String> names) {
    return noDropIn(String.join(", ", names), NoDropIn.BLIND_RSA, Role.SIGNATURE, " signatures are");
  }

  private static String noDropIn(String written, NoDropIn scheme, Role role, String subject) {
    boolean keys = " keys are".equals(subject);
    String threat;
    if (role == Role.SIGNATURE) {
      threat = keys ? "a future quantum computer can forge signatures made with them."
          : "a future quantum computer can forge them.";
    } else if (role == Role.KEY_ESTABLISHMENT) {
      threat = keys ? "data encrypted to them today can be decrypted later."
          : "data it protects today can be decrypted later.";
    } else {
      threat = "a future quantum computer can derive the private keys from the public ones.";
    }
    String replacement = switch (role) {
      case SIGNATURE -> "ML-DSA (FIPS 204)";
      case KEY_ESTABLISHMENT -> "ML-KEM (FIPS 203)";
      default -> "ML-KEM (FIPS 203) or ML-DSA (FIPS 204)";
    };
    return written + subject + " quantum-vulnerable: " + threat + " " + switch (scheme) {
      case IDENTITY_BASED -> identityBased(written) + ", and no post-quantum identity-based scheme is "
          + "standardized: move to " + replacement + ", which means distributing public keys or "
          + "certificates instead of deriving keys from identities.";
      case BLS -> "No standardized post-quantum signature aggregates like BLS: ML-DSA (FIPS 204) "
          + "replaces it with one signature per signer, 3,309 bytes each for ML-DSA-65 instead of one "
          + "aggregate of 96 bytes, so plan for the size where signatures are aggregated.";
      case BIP340 -> "BIP 340 Schnorr signatures are fixed by the protocol that verifies them (Bitcoin's "
          + "Taproot, Nostr): replace them only once that protocol defines a post-quantum signature, "
          + "and list the keys and what they control meanwhile.";
      case BLIND_RSA -> "No post-quantum blind signature is standardized (RFC 9474 specifies RSA "
          + "only): list where blind signatures are issued and verified, and plan the protocol change "
          + "with the parties that rely on them.";
      case NACCACHE_STERN -> "Naccache-Stern encryption is additively homomorphic and ML-KEM is not: "
          + "where ciphertexts are combined (addCryptedBlocks), plan a lattice-based homomorphic "
          + "scheme, none of which NIST has standardized; elsewhere, encapsulate an AES key with "
          + "ML-KEM (FIPS 203) and encrypt with AES/GCM under it.";
    };
  }

  /** "SM9 is identity-based (pairing-based)": ECCSI is identity-based without pairings. */
  private static String identityBased(String written) {
    String upper = written.toUpperCase(Locale.ROOT);
    if (upper.startsWith("ECCSI")) {
      return "ECCSI is identity-based";
    }
    return (upper.startsWith("SAKKE") ? "SAKKE" : "SM9") + " is identity-based (pairing-based)";
  }

  static String keyMaterial(List<String> names, Role role, boolean builtIn) {
    @Nullable String noDropIn = withoutDropIn(names, role, " keys are");
    if (noDropIn != null) {
      return noDropIn;
    }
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
        + "Plan its replacement with " + replacement + builtInCalls(builtIn, calls) + "."
        + backportNote(builtIn, replacement.replace(" or ", " and "), calls);
  }

  /** The calls to use, inline after the algorithm's name, when the target release has them. */
  private static String builtInCalls(boolean builtIn, String calls) {
    return builtIn ? ", built into this project's Java platform (" + calls + ")" : "";
  }

  /**
   * A sentence of its own for a release below 24: the API there has no ML-KEM or ML-DSA constants,
   * but {@link #BACKPORT_UPDATES} register both by name, so the advice names them before the
   * fallbacks.
   */
  private static String backportNote(boolean builtIn, String algorithms, String calls) {
    if (builtIn) {
      return "";
    }
    boolean plural = algorithms.contains(" and ");
    String pronoun = plural ? "them" : "it";
    return " " + algorithms + (plural ? " are" : " is") + " not in the Java API this project targets "
        + "(Java 24 added " + pronoun + "), but " + BACKPORT_UPDATES + " provide " + pronoun
        + " by name (" + calls + "); on other JDKs use Bouncy Castle PQC or target Java 24+.";
  }
}
