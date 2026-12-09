package io.codekoll.rules.pqc;

import com.sun.source.tree.AnnotatedTypeTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BindingPatternTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ConstantCaseLabelTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.InstanceOfTree;
import com.sun.source.tree.IntersectionTypeTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import io.codekoll.rules.pqc.Classification.PostQuantum;
import io.codekoll.rules.pqc.Classification.Vulnerable;
import io.codekoll.rules.support.RuleContext;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.Name;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import org.jspecify.annotations.Nullable;

/**
 * Recognises places where code selects an algorithm: JCA/JCE factory calls, parameter
 * specifications, algorithm-specific key specifications and key types, TLS configuration, XML
 * signature methods, JOSE constants, library classes that name their algorithm, and Google Tink's
 * parameters classes, key managers, constants and key template names, and Apache SSHD's key exchange and signature
 * enums, Bouncy Castle OpenPGP's algorithm ids, key pair generators and key generators, and JSch's
 * "kex" setting and key type ids (matched only when their owner type resolves into the library's
 * package, except a "kex" list put into Properties or a Hashtable, or the jsch.kex system property). Only names that
 * are compile-time constants, or effectively final locals initialised with one, are considered; a
 * name computed at runtime is not guessed at.
 */
final class PqcSites {

  /** One algorithm name as written at a site, with its verdict. */
  record Named(String written, Classification classification) {}

  /** A matched site and every classified name it selects. */
  record Request(Tree tree, RequestType type, List<Named> names) {
    Request {
      names = List.copyOf(names);
    }

    List<Named> vulnerable() {
      return names.stream().filter(named -> named.classification() instanceof Vulnerable).toList();
    }

    List<String> vulnerableNames() {
      return vulnerable().stream().map(Named::written).toList();
    }

    /** Family of the first vulnerable name, which picks the advice; RSA when there is none. */
    Family family() {
      return vulnerable().stream()
          .map(named -> ((Vulnerable) named.classification()).family())
          .findFirst()
          .orElse(Family.RSA);
    }

    /** Role of the first vulnerable name; sites mixing roles do not exist in the site table. */
    Role role() {
      return vulnerable().stream()
          .map(named -> ((Vulnerable) named.classification()).role())
          .findFirst()
          .orElse(Role.KEY_MATERIAL);
    }

    /** Whether every name is post-quantum, of any family. */
    boolean allPostQuantum() {
      return !names.isEmpty()
          && names.stream().allMatch(named -> named.classification() instanceof Classification.PostQuantum);
    }

    boolean selectsPostQuantum(Family family) {
      return firstPostQuantum(family).isPresent();
    }

    /** The first name of post-quantum {@code family} as written, in site order. */
    Optional<String> firstPostQuantum(Family family) {
      return names.stream()
          .filter(named -> isPostQuantum(named, family))
          .map(Named::written)
          .findFirst();
    }

    /**
     * Vulnerable names written before the first name of post-quantum {@code family}: the ones an
     * ordered list such as TLS named groups prefers to it. Every vulnerable name when the site has
     * no such post-quantum name.
     */
    List<String> vulnerableNamesAheadOf(Family family) {
      List<String> ahead = new ArrayList<>();
      for (Named named : names) {
        if (isPostQuantum(named, family)) {
          break;
        }
        if (named.classification() instanceof Vulnerable) {
          ahead.add(named.written());
        }
      }
      return ahead;
    }

    /**
     * Families of the vulnerable names as key families: an RSASSA-PSS key is an RSA key, so both
     * count as RSA.
     */
    Set<Family> keyFamilies() {
      Set<Family> families = EnumSet.noneOf(Family.class);
      for (Named named : vulnerable()) {
        Family family = ((Vulnerable) named.classification()).family();
        families.add(family == Family.RSASSA_PSS ? Family.RSA : family);
      }
      return families;
    }

    private static boolean isPostQuantum(Named named, Family family) {
      return named.classification() instanceof Classification.PostQuantum pq && pq.family() == family;
    }
  }

  private static final Map<String, RequestType> FACTORIES = Map.of(
      "java.security.Signature", RequestType.SIGNATURE,
      "javax.crypto.KeyAgreement", RequestType.KEY_AGREEMENT,
      "javax.crypto.KEM", RequestType.KEM,
      "javax.crypto.Cipher", RequestType.CIPHER,
      "java.security.KeyPairGenerator", RequestType.KEY_PAIR_GENERATOR,
      "java.security.KeyFactory", RequestType.KEY_FACTORY,
      "java.security.AlgorithmParameters", RequestType.ALGORITHM_PARAMETERS,
      "java.security.AlgorithmParameterGenerator", RequestType.ALGORITHM_PARAMETER_GENERATOR);

  /** Names verified against the JDK 26 implementation classes, not documentation. */
  private static final Map<String, RequestType> TLS_PROPERTIES = Map.of(
      "jdk.tls.namedGroups", RequestType.TLS_NAMED_GROUP,
      "jdk.tls.client.SignatureSchemes", RequestType.TLS_SIGNATURE_SCHEME,
      "jdk.tls.server.SignatureSchemes", RequestType.TLS_SIGNATURE_SCHEME,
      "jdk.tls.client.cipherSuites", RequestType.TLS_CIPHER_SUITE,
      "jdk.tls.server.cipherSuites", RequestType.TLS_CIPHER_SUITE,
      "https.cipherSuites", RequestType.TLS_CIPHER_SUITE);

  /**
   * System properties holding a protocol list, read by the JDK with System.getProperty: a
   * Security.setProperty of the same key changes nothing (verified on Oracle 27.0.1.1).
   * {@code https.protocols} applies to HttpsURLConnection only.
   */
  private static final Set<String> PROTOCOL_PROPERTIES =
      Set.of("jdk.tls.client.protocols", "jdk.tls.server.protocols", "https.protocols");

  private static final String SSL_PARAMETERS = "javax.net.ssl.SSLParameters";
  private static final List<String> SSL_ENDPOINTS =
      List.of("javax.net.ssl.SSLSocket", "javax.net.ssl.SSLServerSocket", "javax.net.ssl.SSLEngine");
  private static final String XML_SIGNATURE_FACTORY = "javax.xml.crypto.dsig.XMLSignatureFactory";
  private static final String NAMED_PARAMETER_SPEC = "java.security.spec.NamedParameterSpec";

  private static final List<String> NAMED_SPEC_FIELDS = List.of("X25519", "X448", "ED25519", "ED448");

  /**
   * Types whose constants name a JOSE algorithm, matched by simple name the way the frameworks pack
   * matches annotations: the analyzed project has the library on its classpath, codekoll does not.
   * {@code SIG} is JJWT's nested registry ({@code Jwts.SIG.RS256}); the {@code JW*Algorithm} names
   * are Nimbus'.
   */
  private static final List<String> JOSE_TYPES =
      List.of("SignatureAlgorithm", "JWSAlgorithm", "JWEAlgorithm", "SIG", "KEY");

  /**
   * Apache SSHD's {@code SecurityUtils} wrappers of the asymmetric JCA factories (2.20.1, read with
   * javap): {@code getKeyPairGenerator("RSA")} is {@code KeyPairGenerator.getInstance("RSA")} through
   * SSHD's provider registrar, so each is the request its factory's {@code getInstance} is.
   * {@code getMac} and {@code getMessageDigest} pick no asymmetric algorithm.
   */
  private static final Map<String, RequestType> SSHD_SECURITY_FACTORIES = Map.of(
      "getKeyPairGenerator", RequestType.KEY_PAIR_GENERATOR, "getSignature", RequestType.SIGNATURE,
      "getKeyAgreement", RequestType.KEY_AGREEMENT, "getCipher", RequestType.CIPHER,
      "getKeyFactory", RequestType.KEY_FACTORY, "getAlgorithmParameters", RequestType.ALGORITHM_PARAMETERS);
  private static final List<String> SSHD_SECURITY_METHODS = List.copyOf(SSHD_SECURITY_FACTORIES.keySet());

  /**
   * {@code resolveSecurityEntityFactory(KeyPairGenerator.class, "RSA", registrar)}, which each wrapper
   * above calls before {@code getInstance(algorithm)} (2.20.1, javap -c): the engine class literal
   * picks the request type, as the wrapper's name does.
   */
  private static final String SSHD_ENTITY_FACTORY = "resolveSecurityEntityFactory";
  private static final Map<String, RequestType> SSHD_ENTITY_TYPES = Map.of(
      "java.security.KeyPairGenerator", RequestType.KEY_PAIR_GENERATOR,
      "java.security.Signature", RequestType.SIGNATURE,
      "javax.crypto.KeyAgreement", RequestType.KEY_AGREEMENT,
      "javax.crypto.Cipher", RequestType.CIPHER,
      "java.security.KeyFactory", RequestType.KEY_FACTORY,
      "java.security.AlgorithmParameters", RequestType.ALGORITHM_PARAMETERS);

  /**
   * Google Tink's subtle key generation and raw agreement helpers (1.24.0, read with javap), by owner
   * and method, with the JCA request each stands for: they choose a classical algorithm without any
   * Tink parameters class, and the JCA request's classification and advice fit them.
   * {@code Ed25519Sign.KeyPair.newKeyPairFromSeed} loads a key from its seed, the private key, and
   * {@code EllipticCurves.getEcPublicKey}/{@code getEcPrivateKey} load an EC key from its encoding, so
   * they are key factory requests; {@code getNistP256Params()} and {@code getCurveSpec(curve)} return an
   * {@code ECParameterSpec}, so they are the parameter specification it is, exempt beside a generation of
   * the same family; {@code X25519.publicFromPrivate} only derives the public half of a key already
   * reported, and {@code pointDecode}/{@code pointEncode} only convert a point of a curve already chosen,
   * so they are not listed. {@code SubtleUtil.toEcdsaAlgo(hash)} and {@code toRsaSsaPkcs1Algo(hash)} build
   * the JCA signature name ({@code SHA256withECDSA}) a later {@code getInstance} is given, where the name
   * is no longer a constant, so the builder is the signature request.
   */
  private static final Map<String, Map.Entry<RequestType, String>> TINK_KEY_HELPERS = Map.ofEntries(
      Map.entry("EllipticCurves.generateKeyPair", Map.entry(RequestType.KEY_PAIR_GENERATOR, "EC")),
      Map.entry("EllipticCurves.computeSharedSecret", Map.entry(RequestType.KEY_AGREEMENT, "ECDH")),
      Map.entry("EllipticCurves.getEcPublicKey", Map.entry(RequestType.KEY_FACTORY, "EC")),
      Map.entry("EllipticCurves.getEcPrivateKey", Map.entry(RequestType.KEY_FACTORY, "EC")),
      Map.entry("EllipticCurves.getNistP256Params", Map.entry(RequestType.PARAMETER_SPEC, "EC")),
      Map.entry("EllipticCurves.getNistP384Params", Map.entry(RequestType.PARAMETER_SPEC, "EC")),
      Map.entry("EllipticCurves.getNistP521Params", Map.entry(RequestType.PARAMETER_SPEC, "EC")),
      Map.entry("EllipticCurves.getCurveSpec", Map.entry(RequestType.PARAMETER_SPEC, "EC")),
      Map.entry("X25519.generatePrivateKey", Map.entry(RequestType.KEY_PAIR_GENERATOR, "X25519")),
      Map.entry("X25519.computeSharedSecret", Map.entry(RequestType.KEY_AGREEMENT, "X25519")),
      Map.entry("Ed25519Sign.KeyPair.newKeyPair", Map.entry(RequestType.KEY_PAIR_GENERATOR, "Ed25519")),
      Map.entry("Ed25519Sign.KeyPair.newKeyPairFromSeed", Map.entry(RequestType.KEY_FACTORY, "Ed25519")),
      Map.entry("SubtleUtil.toEcdsaAlgo", Map.entry(RequestType.SIGNATURE, "ECDSA")),
      Map.entry("SubtleUtil.toRsaSsaPkcs1Algo", Map.entry(RequestType.SIGNATURE, "RSA")));
  /** Tink's {@code EllipticCurvesUtil} curve parameter constants; see {@link #tinkCurveParams}. */
  private static final List<String> TINK_CURVE_PARAMS =
      List.of("NIST_P256_PARAMS", "NIST_P384_PARAMS", "NIST_P521_PARAMS");
  /** Methods whose arguments are compared, not used: {@code equals}, Tink's spec comparisons. */
  private static final List<String> SPEC_COMPARISONS =
      List.of("equals", "contains", "isSameEcParameterSpec", "isNistEcParameterSpec");
  /** Methods that compare their receiver with the argument. */
  private static final List<String> SPEC_RECEIVER_COMPARISONS = List.of("equals");
  /** {@code ECParameterSpec}'s getters, whose results are compared the way the spec is. */
  private static final List<String> SPEC_GETTERS = List.of("getCurve", "getOrder", "getGenerator", "getCofactor");
  private static final List<String> TINK_KEY_HELPER_METHODS = TINK_KEY_HELPERS.keySet().stream()
      .map(helper -> helper.substring(helper.lastIndexOf('.') + 1)).distinct().toList();

  /**
   * Google Tink's {@code PemKeyType} constants (1.24.0, both the deprecated {@code subtle} enum and
   * {@code com.google.crypto.tink.PemKeyType}; read with javap), by the prefix of the constant's name,
   * with the JCA key factory {@code readKey} loads the key through: its {@code keyType}, "RSA" for every
   * RSA constant, PSS included, and "EC". {@code ED25519.readKey} throws and the {@code ML_DSA_*} keys
   * are post-quantum, so neither is listed.
   */
  private static final List<Map.Entry<String, String>> TINK_PEM_KEY_FACTORIES = List.of(
      Map.entry("RSA_", "RSA"), Map.entry("ECDSA_", "EC"));

  /**
   * The same constants given to {@code SignaturePemKeysetReader.Builder.addPem(pem, type)}, with the
   * signature algorithm of the Tink verification key it builds from the PEM key (the reader converts
   * to RSASSA-PSS, RSASSA-PKCS1, ECDSA or Ed25519 parameters; {@code ML_DSA_*} to ML-DSA, not listed).
   */
  private static final List<Map.Entry<String, String>> TINK_PEM_SIGNATURES = List.of(
      Map.entry("RSA_PSS_", "RSASSA-PSS"), Map.entry("RSA_SIGN_PKCS1_", "RSA"), Map.entry("ECDSA_", "ECDSA"),
      Map.entry("ED25519", "Ed25519"));

  /** Method names a site can have; checked on the javac {@code Name} so non-matches allocate nothing. */
  private static final List<String> SITE_METHODS = List.of("getInstance", "setNamedGroups",
      "setSignatureSchemes", "setCipherSuites", "setEnabledCipherSuites", "setProperty",
      "newSignatureMethod", "setProtocols", "setEnabledProtocols");

  private static final List<String> SPEC_SIMPLE_NAMES = List.of("NamedParameterSpec",
      "ECGenParameterSpec", "ECParameterSpec", "RSAKeyGenParameterSpec", "DSAParameterSpec",
      "DHParameterSpec", "DHGenParameterSpec", "RSAPublicKeySpec", "RSAPrivateKeySpec",
      "RSAPrivateCrtKeySpec", "RSAMultiPrimePrivateCrtKeySpec", "ECPublicKeySpec", "ECPrivateKeySpec",
      "XECPublicKeySpec", "XECPrivateKeySpec", "EdECPublicKeySpec", "EdECPrivateKeySpec",
      "DSAPublicKeySpec", "DSAPrivateKeySpec", "DHPublicKeySpec", "DHPrivateKeySpec");

  /**
   * BC PKIX's JCA signer builder takes a JCA name as its first argument:
   * {@code new JcaContentSignerBuilder("SHA256withRSA")}. Four of its five constructors (bcpkix 1.87)
   * take more, for example the {@code PSSParameterSpec} of an RSASSA-PSS request.
   */
  private static final String JCA_CONTENT_SIGNER_BUILDER = "JcaContentSignerBuilder";

  /** Library signers; an engine passed to one of their constructors signs, it does not encrypt. */
  private static final Set<RequestType> SIGNER_TYPES =
      EnumSet.of(RequestType.SIGNER_CLASS, RequestType.JOSE_SIGNER_CLASS);

  /**
   * Google Tink: its parameters classes and constants are matched only when the owner type is in
   * this package. A file that does not compile is never analyzed, so in analyzed code the type
   * always resolves; the package check costs nothing and excludes a project's own class of the
   * same name.
   */
  private static final String TINK_PACKAGE = "com.google.crypto.tink.";
  /** Tink's protobuf messages, where the legacy key formats live. */
  private static final String TINK_PROTO_PACKAGE = "com.google.crypto.tink.proto.";
  /**
   * The only Tink 1.24.0 proto setters taking an EllipticCurveType (javap over every proto builder),
   * by message and setter: the message gives the role.
   */
  private static final Map<String, RequestType> TINK_PROTO_CURVE_SETTERS = Map.of(
      "EcdsaParams.setCurve", RequestType.TINK_SIGNATURE,
      "EciesHkdfKemParams.setCurveType", RequestType.TINK_HYBRID);
  /** The catalog name a curve stands for in an ECDSA key; CURVE25519 is no ECDSA curve. */
  private static final Map<String, String> TINK_PROTO_ECDSA_CURVES = Map.of(
      "NIST_P256", "EcdsaParameters", "NIST_P384", "EcdsaParameters", "NIST_P521", "EcdsaParameters");
  /** The catalog name a curve stands for in an ECIES KEM. */
  private static final Map<String, String> TINK_PROTO_ECIES_CURVES = Map.of(
      "NIST_P256", "EciesParameters", "NIST_P384", "EciesParameters", "NIST_P521", "EciesParameters",
      "CURVE25519", "DHKEM_X25519_HKDF_SHA256");
  private static final List<String> TINK_FACTORIES = List.of("builder", "create");
  /** Classes whose builder() or create() picks the algorithm the class is named for. */
  private static final List<String> TINK_PARAMETER_CLASSES = List.of("EcdsaParameters",
      "Ed25519Parameters", "RsaSsaPkcs1Parameters", "RsaSsaPssParameters", "JwtEcdsaParameters",
      "JwtRsaSsaPkcs1Parameters", "JwtRsaSsaPssParameters", "EciesParameters", "MlDsaParameters",
      "CompositeMlDsaParameters", "JwtMlDsaParameters");
  /** Key managers whose *Template() methods return a template of the manager's algorithm. */
  private static final List<String> TINK_KEY_MANAGERS = List.of("EcdsaSignKeyManager",
      "Ed25519PrivateKeyManager", "RsaSsaPkcs1SignKeyManager", "RsaSsaPssSignKeyManager",
      "EciesAeadHkdfPrivateKeyManager");
  /** Classes whose create*KeyTemplate factories are listed by method name. */
  private static final List<String> TINK_TEMPLATE_CLASSES =
      List.of("SignatureKeyTemplates", "HybridKeyTemplates");
  /**
   * Tink's subtle primitives (com.google.crypto.tink.subtle and hybrid.subtle; three also exist under
   * signature.internal, as classical as these), constructed directly or through their static create:
   * each names its algorithm.
   */
  private static final List<String> TINK_SUBTLE_CLASSES = List.of("EcdsaSignJce", "EcdsaVerifyJce",
      "Ed25519Sign", "Ed25519Verify", "RsaSsaPkcs1SignJce", "RsaSsaPkcs1VerifyJce", "RsaSsaPssSignJce",
      "RsaSsaPssVerifyJce", "EciesAeadHkdfHybridEncrypt", "EciesAeadHkdfHybridDecrypt", "EciesHkdfSenderKem",
      "EciesHkdfRecipientKem", "RsaKemHybridEncrypt", "RsaKemHybridDecrypt");
  /**
   * Tink 1.24's create-only primitives of signature.subtle, hybrid.subtle and jwt.subtle:
   * {@code EcdsaSigner.create(key)}. Kept out of TINK_SUBTLE_CLASSES, which is also matched at
   * {@code new}, because Bouncy Castle and Nimbus have classes named Ed25519Signer and Ed25519Verifier.
   * HpkeEncrypt and HpkeDecrypt are left out: their key may be X-Wing.
   */
  private static final List<String> TINK_SUBTLE_FACTORIES = List.of("EcdsaSigner", "EcdsaVerifier",
      "Ed25519Signer", "Ed25519Verifier", "RsaSsaPkcs1Signer", "RsaSsaPkcs1Verifier", "RsaSsaPssSigner",
      "RsaSsaPssVerifier", "EciesEncrypt", "EciesDecrypt", "JwtEcdsaPublicKeySign", "JwtEcdsaPublicKeyVerify",
      "JwtRsaSsaPkcs1PublicKeySign", "JwtRsaSsaPkcs1PublicKeyVerify", "JwtRsaSsaPssPublicKeySign",
      "JwtRsaSsaPssPublicKeyVerify");
  /** Tink's subtle ECIES KEMs: beside ML-KEM in one method they are the hybrid's classical half. */
  private static final List<String> TINK_SUBTLE_KEMS = List.of("EciesHkdfSenderKem", "EciesHkdfRecipientKem");
  /**
   * Classes whose constants name a Tink algorithm. {@code HpkeKem} and the {@code Jwt*Algorithm} enums are
   * Tink's protos (1.24, javap); {@code Algorithm} is nested in each {@code Jwt*Parameters}. A constant
   * counts only when the field resolves into Tink's packages.
   */
  private static final List<String> TINK_CONSTANT_OWNERS = List.of("PredefinedSignatureParameters",
      "SignatureKeyTemplates", "PredefinedHybridParameters", "HybridKeyTemplates", "KemId", "HpkeKem",
      "JwtEcdsaAlgorithm", "JwtRsaSsaPkcs1Algorithm", "JwtRsaSsaPssAlgorithm", "Algorithm");
  private static final List<RequestType> TINK_TYPES = List.of(RequestType.TINK_SIGNATURE,
      RequestType.TINK_JWT_SIGNATURE, RequestType.TINK_HYBRID);

  /** Apache SSHD: its algorithm enums are matched only when their owner type is in this package. */
  private static final String SSHD_PACKAGE = "org.apache.sshd.";
  private static final String SSHD_KEX_OWNER = "BuiltinDHFactories";
  private static final String SSHD_PARSE_LIST = "parseDHFactoriesList";
  private static final String SSHD_CONFIG_READER = "SshConfigFileReader";
  private static final String SSHD_CONFIGURE_KEX = "configureKeyExchanges";
  private static final String SSHD_SIGNATURE_OWNER = "BuiltinSignatures";
  /** PropertyResolverUtils.updateProperty(target, "KexAlgorithms", list), read by configureKeyExchanges. */
  private static final String SSHD_PROPERTY_UTILS = "PropertyResolverUtils";
  private static final String SSHD_UPDATE_PROPERTY = "updateProperty";
  private static final String SSHD_KEX_PROPERTY = "KexAlgorithms";
  private static final String SSHD_PARSE_SIGNATURES = "parseSignatureList";
  private static final String SSHD_CONFIGURE_SIGNATURES = "configureSignatures";
  private static final String SSHD_SIGNATURE_MANAGER = "SignatureFactoriesManager";
  /**
   * The SSH key types {@code KeyUtils.generateKeyPair} has a generating decoder for (read with javap
   * from 2.20.1), folded as {@link PqcCatalog#folded} folds, since its decoder map ignores case:
   * certificate and security key types throw there.
   */
  private static final Set<String> SSHD_KEY_TYPES = Set.of("SSH-RSA", "RSA-SHA2-256", "RSA-SHA2-512", "SSH-DSS",
      "ECDSA-SHA2-NISTP256", "ECDSA-SHA2-NISTP384", "ECDSA-SHA2-NISTP521", "SSH-ED25519");
  /** Families a host key provider's generator can sign with; DH or XDH there is no SSH key at all. */
  private static final Set<Family> SSHD_KEY_FAMILIES = EnumSet.of(Family.RSA, Family.RSASSA_PSS, Family.DSA,
      Family.EC, Family.EDDSA);
  /** Static methods of BuiltinDHFactories and BuiltinSignatures that pick one factory by wire name. */
  private static final List<String> SSHD_LOOKUPS = List.of("fromFactoryName", "resolveFactory");
  /** SSHD key decoders by simple name, and the JCA generator their getKeyPairGenerator() requests. */
  private static final Map<String, String> SSHD_DECODER_ALGORITHMS = Map.of(
      "RSAPublicKeyDecoder", "RSA", "OpenSSHRSAPrivateKeyDecoder", "RSA",
      "DSSPublicKeyEntryDecoder", "DSA", "OpenSSHDSSPrivateKeyEntryDecoder", "DSA",
      "ECDSAPublicKeyEntryDecoder", "EC", "OpenSSHECDSAPrivateKeyEntryDecoder", "EC",
      "GenericEd25519PublicKeyDecoder", "EdDSA", "GenericOpenSSHEd25519PrivateKeyEntryDecoder", "EdDSA");
  /** Lookups by the constant's Java name: {@code fromString} ignores case, {@code valueOf} does not. */
  private static final List<String> SSHD_NAME_LOOKUPS = List.of("fromString", "valueOf");
  private static final List<String> SSHD_CONSTANT_OWNERS = List.of(SSHD_KEX_OWNER, "BuiltinSignatures");
  /** Calls on an algorithm constant that read it instead of choosing it. */
  private static final List<String> SSHD_QUERIES = List.of("getName", "isSupported", "equals", "name",
      "toString", "ordinal", "compareTo");
  /** Calls that test or drop the algorithm passed to them: hardening, not a choice. */
  /** BuiltinDHFactories' set of every constant, in declaration order. */
  private static final String SSHD_VALUES = "VALUES";
  /** Calls that only test or subtract VALUES, choosing nothing. */
  private static final List<String> SSHD_VALUES_READS =
      List.of("contains", "containsAll", "removeAll", "retainAll", "equals");
  private static final List<String> SSHD_REMOVALS = List.of("remove", "contains", "equals", "indexOf");
  /** Copies that keep the order of the collection they are given (#150); Set.of does not. */
  private static final List<String> ORDERED_WRAPPERS = List.of("asList", "of", "copyOf", "unmodifiableList",
      "unmodifiableCollection", "unmodifiableSet");
  private static final List<String> ORDERED_WRAPPER_OWNERS = List.of("Arrays", "List", "EnumSet", "Collections",
      "ImmutableList");
  /** Calls whose result keeps the written order; EnumSet.of and Set.of do not. */
  private static final List<String> ORDERED_LIST_OWNERS = List.of("Arrays", "List", "Stream", "ImmutableList");
  private static final List<String> ORDERED_LIST_FACTORIES = List.of("asList", "of");
  /** SSHD's own defaults, which lead with post-quantum key exchange since 2.20. */
  private static final List<String> SSHD_DEFAULTS = List.of("getKeyExchangeFactories",
      "setUpDefaultKeyExchanges", "DEFAULT_KEX_PREFERENCE");

  /**
   * Bouncy Castle OpenPGP: constructors and generators are matched only when their type is in the
   * OpenPGP package, and an algorithm id only when it is a PublicKeyAlgorithmTags field from Bouncy
   * Castle (also reached through an implementing class: {@code PGPPublicKey.RSA_GENERAL}).
   */
  private static final String BC_OPENPGP_PACKAGE = "org.bouncycastle.openpgp.";
  /** Where the key packets live: {@code new PublicKeyPacket(version?, algorithm, date, key)} builds a key. */
  private static final String BC_PACKET_PACKAGE = "org.bouncycastle.bcpg.";
  private static final List<String> PGP_KEY_PACKETS = List.of("PublicKeyPacket", "PublicSubkeyPacket");
  /** PGPContentVerifierBuilderProvider and its Jca and Bc implementations: {@code get(keyAlgorithm, hash)}. */
  private static final String PGP_VERIFIER_PROVIDER = "PGPContentVerifierBuilderProvider";
  /**
   * The key a builder method generates when no callback is given, by declaring class and method
   * (1.87, javap -c): KeyPairGeneratorCallback.Util's callbacks call PGPKeyPairGenerator's
   * generatePrimaryKey and generateSigningSubkey (generateEd25519KeyPair) and generateEncryptionSubkey
   * (generateX25519KeyPair); no Bc or Jca generator overrides them.
   */
  private static final Map<String, String> PGP_DEFAULT_KEYS = Map.of(
      "OpenPGPKeyGenerator.withPrimaryKey", "Ed25519", "WithPrimaryKey.addSigningSubkey", "Ed25519",
      "WithPrimaryKey.addEncryptionSubkey", "X25519",
      "Util.primaryKey", "Ed25519", "Util.signingKey", "Ed25519", "Util.encryptionKey", "X25519",
      "PGPKeyPairGenerator.generatePrimaryKey", "Ed25519", "PGPKeyPairGenerator.generateSigningSubkey", "Ed25519",
      "PGPKeyPairGenerator.generateEncryptionSubkey", "X25519");
  /** Where PGPainless declares KeyType and KeyRingTemplates (1.7.8 and 2.0.5, javap). */
  private static final String PGPAINLESS_PACKAGE = "org.pgpainless.key.generation.";
  /** Prefix of a PGPainless site's written name, which PqcGuidance reads to add PGPainless's options. */
  static final String PGPAINLESS = "PGPainless ";
  /**
   * The OpenPGP catalog name each PGPainless key factory generates, by declaring class and method
   * (javap, pgpainless-core 2.0.5 and 1.7.8; javap -c for the templates). Every key PGPainless can
   * generate is classical. The ring templates generate a signing primary key and an encryption subkey,
   * read like Bouncy Castle's whole-key templates: rsaKeyRing and simpleRsaKeyRing as compositeRSAKey,
   * simpleEcKeyRing and modernKeyRing (Ed25519 with X25519) as ed25519x25519Key.
   */
  private static final Map<String, String> PGPAINLESS_KEYS = Map.ofEntries(
      Map.entry("KeyType.RSA", "RSA_GENERAL"), Map.entry("KeyType.ECDH", "ECDH"),
      Map.entry("KeyType.ECDSA", "ECDSA"), Map.entry("KeyType.EDDSA_LEGACY", "EDDSA_LEGACY"),
      Map.entry("KeyType.XDH_LEGACY", "X25519"), Map.entry("KeyType.X25519", "X25519"),
      Map.entry("KeyType.X448", "X448"), Map.entry("KeyType.Ed25519", "Ed25519"),
      Map.entry("KeyType.Ed448", "Ed448"),
      Map.entry("KeyRingTemplates.rsaKeyRing", "compositeRSAKey"),
      Map.entry("KeyRingTemplates.simpleRsaKeyRing", "compositeRSAKey"),
      Map.entry("KeyRingTemplates.simpleEcKeyRing", "ed25519x25519Key"),
      Map.entry("KeyRingTemplates.modernKeyRing", "ed25519x25519Key"));
  /** Jca/BcPGPKeyConverter: the only bcpg 1.87 classes declaring getPGPPublicKey(int, ...) (javap). */
  private static final String PGP_KEY_CONVERTER = "PGPKeyConverter";
  private static final String BC_PACKAGE = "org.bouncycastle.";
  private static final String PGP_ALGORITHM_TAGS = "PublicKeyAlgorithmTags";
  /** PublicKeyAlgorithmTags values (Bouncy Castle 1.87, javap -constants), by the tag name the catalog lists. */
  private static final Map<Integer, String> PGP_ALGORITHM_IDS = Map.ofEntries(
      Map.entry(1, "RSA_GENERAL"), Map.entry(2, "RSA_ENCRYPT"), Map.entry(3, "RSA_SIGN"),
      Map.entry(16, "ELGAMAL_ENCRYPT"), Map.entry(17, "DSA"), Map.entry(18, "ECDH"), Map.entry(19, "ECDSA"),
      Map.entry(20, "ELGAMAL_GENERAL"), Map.entry(21, "DIFFIE_HELLMAN"), Map.entry(22, "EDDSA_LEGACY"),
      Map.entry(25, "X25519"), Map.entry(26, "X448"), Map.entry(27, "Ed25519"), Map.entry(28, "Ed448"),
      Map.entry(30, "MLDSA65_Ed25519"), Map.entry(31, "MLDSA87_Ed448"), Map.entry(32, "SLHDSA_SHAKE_128s"),
      Map.entry(33, "SLHDSA_SHAKE_128f"), Map.entry(34, "SLHDSA_SHAKE_256s"), Map.entry(35, "MLKEM768_X25519"),
      Map.entry(36, "MLKEM1024_X448"));
  /** Signer builders: their first algorithm id is the signing key's, so the use is a signature. */
  private static final List<String> PGP_SIGNER_BUILDERS =
      List.of("JcaPGPContentSignerBuilder", "BcPGPContentSignerBuilder");
  /** Key pairs wrapped for OpenPGP: their algorithm id says what the key is for. */
  private static final List<String> PGP_KEY_PAIRS = List.of("JcaPGPKeyPair", "BcPGPKeyPair");

  /**
   * JSch: {@code setConfig("kex", ...)} and {@code KeyPair.genKeyPair(jsch, KeyPair.RSA)} are matched
   * only for owners in this package. The same "kex" key in a {@link java.util.Properties} or
   * {@link java.util.Hashtable} is JSch's way to pass settings to {@code Session.setConfig}, and the
   * SSH wire names in its value are specific enough to match there too.
   */
  private static final String JSCH_PACKAGE = "com.jcraft.jsch.";
  private static final String KEX_SETTING = "kex";
  private static final List<String> KEX_SETTERS = List.of("setConfig", "put", "setProperty");
  private static final List<String> SETTING_MAPS = List.of("java.util.Properties", "java.util.Hashtable");
  /** The system property JSch reads its default "kex" list from. */
  private static final String JSCH_KEX_PROPERTY = "jsch.kex";
  /**
   * JSch settings that take SSH signature algorithm names: the host key algorithms it accepts, the user
   * key algorithms it offers (with the older name, which JSch 2.28.9 still reads), and the algorithms
   * it accepts for a certificate authority's signature.
   */
  private static final List<String> JSCH_SIGNATURE_SETTINGS = List.of("server_host_key", "PubkeyAcceptedAlgorithms",
      "PubkeyAcceptedKeyTypes", "ca_signature_algorithms");
  /** The system properties JSch 2.28.9 reads the signature lists' defaults from. */
  private static final List<String> JSCH_SIGNATURE_PROPERTIES =
      List.of("jsch.server_host_key", "jsch.client_pubkey", "jsch.ca_signature_algorithms");
  /** Entries of a kex list that signal extensions and choose no key exchange. */
  private static final List<String> KEX_MARKERS = List.of("ext-info-c", "ext-info-s",
      "kex-strict-c-v00@openssh.com", "kex-strict-s-v00@openssh.com");

  /** Package of Nimbus JOSE, whose ECDSASigner and Ed25519Signer share their simple name with BC's. */
  private static final String NIMBUS_PACKAGE = "com.nimbusds.";

  /** Package of Bouncy Castle's static BLS12_381 scheme classes (#162). */
  private static final String BLS_PACKAGE = "org.bouncycastle.crypto.bls.";

  /** Simple-name prefix of those classes: BLS12_381BasicScheme, BLS12_381Aggregation, ... */
  private static final String BLS_SCHEME_PREFIX = "BLS12_381";

  /** The BLS12_381 primitives BLS is assembled from (#167), read with javap from Bouncy Castle 1.87. */
  private static final String BLS_HASH_TO_G2 = "BLS12_381G2HashToCurve";

  private static final String BLS_G2_POINT = "BLS12_381G2Point";

  private static final String BLS_PAIRING = "BLS12_381Pairing";

  private static final Set<String> BLS_G2_MULTIPLY = Set.of("multiply", "constantTimeMultiply");

  private static final Set<String> BLS_PAIRINGS = Set.of("pair", "multiPair");

  /** The BLS12_381 scheme methods that sign or check a signature; {@code keyGen} makes a key. */
  private static final List<String> BLS_SIGNATURE_CALLS = List.of("sign", "verify", "aggregateVerify",
      "fastAggregateVerify", "popProve", "popVerify", "aggregate");

  private static final Vulnerable EC_PARAMETERS = new Vulnerable(Family.EC, Role.KEY_MATERIAL, "EC");
  private static final Vulnerable DH_PARAMETERS =
      new Vulnerable(Family.DH, Role.KEY_ESTABLISHMENT, "DiffieHellman");

  private static final Vulnerable RSA_KEY = new Vulnerable(Family.RSA, Role.KEY_MATERIAL, "RSA");
  private static final Vulnerable DSA_KEY = new Vulnerable(Family.DSA, Role.SIGNATURE, "DSA");
  private static final Vulnerable XDH_KEY = new Vulnerable(Family.XDH, Role.KEY_ESTABLISHMENT, "XDH");
  private static final Vulnerable EDDSA_KEY = new Vulnerable(Family.EDDSA, Role.SIGNATURE, "EdDSA");

  /** Parameter and key specifications; each can only describe a key of its own family. */
  private static final Map<String, Vulnerable> PARAMETER_SPECS = Map.ofEntries(
      Map.entry("java.security.spec.ECGenParameterSpec", EC_PARAMETERS),
      Map.entry("java.security.spec.ECParameterSpec", EC_PARAMETERS),
      Map.entry("java.security.spec.RSAKeyGenParameterSpec", RSA_KEY),
      Map.entry("java.security.spec.DSAParameterSpec", DSA_KEY),
      Map.entry("javax.crypto.spec.DHParameterSpec", DH_PARAMETERS),
      Map.entry("javax.crypto.spec.DHGenParameterSpec", DH_PARAMETERS),
      Map.entry("java.security.spec.RSAPublicKeySpec", RSA_KEY),
      Map.entry("java.security.spec.RSAPrivateKeySpec", RSA_KEY),
      Map.entry("java.security.spec.RSAPrivateCrtKeySpec", RSA_KEY),
      Map.entry("java.security.spec.RSAMultiPrimePrivateCrtKeySpec", RSA_KEY),
      Map.entry("java.security.spec.ECPublicKeySpec", EC_PARAMETERS),
      Map.entry("java.security.spec.ECPrivateKeySpec", EC_PARAMETERS),
      Map.entry("java.security.spec.XECPublicKeySpec", XDH_KEY),
      Map.entry("java.security.spec.XECPrivateKeySpec", XDH_KEY),
      Map.entry("java.security.spec.EdECPublicKeySpec", EDDSA_KEY),
      Map.entry("java.security.spec.EdECPrivateKeySpec", EDDSA_KEY),
      Map.entry("java.security.spec.DSAPublicKeySpec", DSA_KEY),
      Map.entry("java.security.spec.DSAPrivateKeySpec", DSA_KEY),
      Map.entry("javax.crypto.spec.DHPublicKeySpec", DH_PARAMETERS),
      Map.entry("javax.crypto.spec.DHPrivateKeySpec", DH_PARAMETERS));

  /** Algorithm-specific key interfaces: a cast, type test or type pattern to one ties the code to its family. */
  private static final Map<String, Vulnerable> KEY_TYPES = Map.ofEntries(
      Map.entry("java.security.interfaces.RSAKey", RSA_KEY),
      Map.entry("java.security.interfaces.RSAPublicKey", RSA_KEY),
      Map.entry("java.security.interfaces.RSAPrivateKey", RSA_KEY),
      Map.entry("java.security.interfaces.RSAPrivateCrtKey", RSA_KEY),
      Map.entry("java.security.interfaces.RSAMultiPrimePrivateCrtKey", RSA_KEY),
      Map.entry("java.security.interfaces.ECKey", EC_PARAMETERS),
      Map.entry("java.security.interfaces.ECPublicKey", EC_PARAMETERS),
      Map.entry("java.security.interfaces.ECPrivateKey", EC_PARAMETERS),
      Map.entry("java.security.interfaces.XECKey", XDH_KEY),
      Map.entry("java.security.interfaces.XECPublicKey", XDH_KEY),
      Map.entry("java.security.interfaces.XECPrivateKey", XDH_KEY),
      Map.entry("java.security.interfaces.EdECKey", EDDSA_KEY),
      Map.entry("java.security.interfaces.EdECPublicKey", EDDSA_KEY),
      Map.entry("java.security.interfaces.EdECPrivateKey", EDDSA_KEY),
      Map.entry("java.security.interfaces.DSAKey", DSA_KEY),
      Map.entry("java.security.interfaces.DSAPublicKey", DSA_KEY),
      Map.entry("java.security.interfaces.DSAPrivateKey", DSA_KEY),
      Map.entry("javax.crypto.interfaces.DHKey", DH_PARAMETERS),
      Map.entry("javax.crypto.interfaces.DHPublicKey", DH_PARAMETERS),
      Map.entry("javax.crypto.interfaces.DHPrivateKey", DH_PARAMETERS));

  /** Simple names of {@link #KEY_TYPES}, checked before any type is resolved. */
  private static final List<String> KEY_TYPE_SIMPLE_NAMES = KEY_TYPES.keySet().stream()
      .map(fqn -> fqn.substring(fqn.lastIndexOf('.') + 1))
      .toList();

  /**
   * How many effectively final locals deep a value is followed: a name back to its constant
   * ({@code a = b; b = "RSA"}), and an engine forward to the signer it reaches ({@link
   * #onlyReachesSigners}).
   */
  private static final int MAX_LOCAL_DEPTH = 4;

  private PqcSites() {}

  /** The request selected at {@code path}'s leaf, if it selects at least one classified name. */
  static Optional<Request> match(TreePath path, RuleContext ctx) {
    Tree leaf = path.getLeaf();
    if (leaf instanceof MethodInvocationTree call) {
      return matchCall(path, call, ctx);
    }
    if (leaf instanceof MemberReferenceTree reference) {
      return matchMemberReference(path, reference, ctx);
    }
    if (leaf instanceof NewClassTree creation) {
      return matchCreation(path, creation, ctx);
    }
    if (leaf instanceof MemberSelectTree select) {
      return matchConstant(path, select, ctx);
    }
    if (leaf instanceof IdentifierTree identifier) {
      return matchBareConstant(path, identifier, ctx);
    }
    if (leaf instanceof TypeCastTree cast) {
      return matchKeyType(path, cast, cast.getType(), ctx);
    }
    if (leaf instanceof InstanceOfTree test) {
      // The tested type, also for a binding pattern; null for a record pattern, which names no key.
      Tree type = test.getType();
      return type == null ? Optional.empty() : matchKeyType(path, test, type, ctx);
    }
    if (leaf instanceof BindingPatternTree binding) {
      // A switch label or a record pattern's component; the pattern of an instanceof is reported
      // as the test itself, so that one site is not reported twice.
      TreePath parent = path.getParentPath();
      Tree type = binding.getVariable().getType();
      // A `var` component carries the inferred type as a synthesized tree with no end position on
      // some JDKs (25), and as a tree simpleNameOf rejects on others (27): it is never written.
      boolean written = type != null
          && ctx.trees().getSourcePositions().getEndPosition(ctx.unit(), type) >= 0;
      return !written || parent != null && parent.getLeaf() instanceof InstanceOfTree
          ? Optional.empty()
          : matchKeyType(path, binding, type, ctx);
    }
    return Optional.empty();
  }

  /**
   * A key type written in a declaration (#151): the type of a field, parameter, local or record
   * component, a return type, a type argument or bound, an {@code extends}/{@code implements}
   * clause. Not a cast, a type test or a pattern, which {@link #match} reports as sites of their
   * own; not an import, an annotation or a class literal, which declare nothing.
   */
  static Optional<Request> matchKeyTypeDeclaration(TreePath path, RuleContext ctx) {
    Tree leaf = path.getLeaf();
    TreePath parent = path.getParentPath();
    if (!(leaf instanceof IdentifierTree || leaf instanceof MemberSelectTree) || parent == null
        // RSAPublicKey.class, or a static member of the type: an expression, not a declaration.
        || parent.getLeaf() instanceof MemberSelectTree) {
      return Optional.empty();
    }
    @Nullable Name name = simpleNameOf(leaf);
    if (name == null || !isOneOf(name, KEY_TYPE_SIMPLE_NAMES)) {
      return Optional.empty();
    }
    for (TreePath up = parent; up != null; up = up.getParentPath()) {
      Tree tree = up.getLeaf();
      if (tree instanceof ImportTree || tree instanceof TypeCastTree || tree instanceof InstanceOfTree
          || tree instanceof com.sun.source.tree.AnnotationTree) {
        return Optional.empty();
      }
      if (tree instanceof VariableTree) {
        // A pattern's variable is the pattern itself, reported by match.
        TreePath holder = up.getParentPath();
        if (holder != null && holder.getLeaf() instanceof BindingPatternTree) {
          return Optional.empty();
        }
        break;
      }
      if (tree instanceof com.sun.source.tree.StatementTree || tree instanceof ClassTree
          || tree instanceof MethodTree) {
        break;
      }
    }
    return matchKeyType(parent, leaf, leaf, ctx);
  }

  /**
   * Whether an earlier key type declaration of a family {@code request} shares sits in the same
   * top-level class: one finding per family per class, at the first declaration.
   */
  static boolean earlierKeyTypeDeclaration(TreePath path, Request request, RuleContext ctx) {
    long start = ctx.trees().getSourcePositions().getStartPosition(path.getCompilationUnit(),
        path.getLeaf());
    return anyInTopLevelClass(path, site -> (site.getLeaf() instanceof IdentifierTree
            || site.getLeaf() instanceof MemberSelectTree)
        && ctx.trees().getSourcePositions().getStartPosition(site.getCompilationUnit(), site.getLeaf())
            < start
        && matchKeyTypeDeclaration(site, ctx)
            .filter(other -> !java.util.Collections.disjoint(other.keyFamilies(), request.keyFamilies()))
            .isPresent());
  }

  /**
   * Whether the top-level class around {@code path} holds a vulnerable request satisfying
   * {@code test}: a factory, constant, cast or pattern of any of the three pqc rules.
   */
  static boolean topLevelClassContains(TreePath path, RuleContext ctx, Predicate<Request> test) {
    return anyInTopLevelClass(path, site -> match(site, ctx)
        .filter(request -> !request.vulnerable().isEmpty())
        .filter(test)
        .isPresent());
  }

  private static boolean anyInTopLevelClass(TreePath path, Predicate<TreePath> test) {
    TreePath top = null;
    for (TreePath up = path; up != null; up = up.getParentPath()) {
      if (up.getLeaf() instanceof ClassTree) {
        top = up;
      }
    }
    if (top == null) {
      return false;
    }
    AtomicBoolean found = new AtomicBoolean();
    new TreePathScanner<Void, Void>() {
      @Override
      public Void scan(Tree tree, Void unused) {
        if (found.get() || tree == null) {
          return null;
        }
        if (tree instanceof MethodInvocationTree || tree instanceof NewClassTree
            || tree instanceof MemberSelectTree || tree instanceof IdentifierTree
            || tree instanceof MemberReferenceTree || tree instanceof TypeCastTree
            || tree instanceof InstanceOfTree || tree instanceof BindingPatternTree) {
          if (test.test(new TreePath(getCurrentPath(), tree))) {
            found.set(true);
            return null;
          }
        }
        return super.scan(tree, unused);
      }
    }.scan(top, null);
    return found.get();
  }

  /** Whether the method enclosing {@code path} contains a factory call satisfying {@code test}. */
  static boolean enclosingMethodContains(TreePath path, RuleContext ctx, Predicate<Request> test) {
    return anyInEnclosingMethod(path, site -> !isConstantSite(site.getLeaf())
        && match(site, ctx).filter(test).isPresent());
  }

  /**
   * Whether the method enclosing {@code path} names a post-quantum SSHD key exchange: a constant
   * ({@code BuiltinDHFactories.mlkem768x25519}) or a list parsed from wire names that holds one. The
   * method's key exchange list is then built some other way than the site shows. Kept apart from
   * {@link #enclosingMethodContains} so that SSHD never counts as a JCA exchange's hybrid partner.
   */
  static boolean enclosingMethodNamesSshdPostQuantum(TreePath path, RuleContext ctx) {
    return anyInEnclosingMethod(path, site -> {
      Tree leaf = site.getLeaf();
      if (isConstantSite(leaf) || isSshdLookup(leaf)) {
        return match(site, ctx)
            .filter(request -> request.type() == RequestType.SSH_KEX && request.allPostQuantum())
            .isPresent();
      }
      return isSshdKexList(leaf) && match(site, ctx)
          .filter(request -> request.type() == RequestType.SSH_KEX_LIST && request.names().stream()
              .anyMatch(named -> named.classification() instanceof PostQuantum))
          .isPresent();
    });
  }

  /**
   * Whether the method enclosing {@code path} starts from SSHD's default key exchange list
   * ({@code getKeyExchangeFactories()}, {@code setUpDefaultKeyExchanges(...)},
   * {@code DEFAULT_KEX_PREFERENCE}), which leads with post-quantum entries.
   */
  static boolean enclosingMethodUsesSshdDefaults(TreePath path) {
    return anyInEnclosingMethod(path, site -> site.getLeaf() instanceof MemberSelectTree select
        ? isOneOf(select.getIdentifier(), SSHD_DEFAULTS)
        : site.getLeaf() instanceof IdentifierTree identifier
            ? isOneOf(identifier.getName(), SSHD_DEFAULTS)
            : site.getLeaf() instanceof MethodInvocationTree call
                && isOneOfNullable(methodName(call), SSHD_DEFAULTS));
  }

  /** A field access, qualified or bare: where constants are written. */
  private static boolean isConstantSite(Tree leaf) {
    return leaf instanceof MemberSelectTree || leaf instanceof IdentifierTree;
  }

  /** Visits the calls, creations and field accesses of the enclosing method until one passes. */
  private static boolean anyInEnclosingMethod(TreePath path, Predicate<TreePath> test) {
    TreePath method = path;
    while (method != null && !(method.getLeaf() instanceof MethodTree)) {
      method = method.getParentPath();
    }
    if (method == null) {
      return false;
    }
    AtomicBoolean found = new AtomicBoolean();
    new TreePathScanner<Void, Void>() {
      @Override
      public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
        check();
        return super.visitMethodInvocation(node, unused);
      }

      @Override
      public Void visitNewClass(NewClassTree node, Void unused) {
        check();
        return super.visitNewClass(node, unused);
      }

      @Override
      public Void visitMemberSelect(MemberSelectTree node, Void unused) {
        check();
        return super.visitMemberSelect(node, unused);
      }

      @Override
      public Void visitIdentifier(IdentifierTree node, Void unused) {
        check();
        return super.visitIdentifier(node, unused);
      }

      @Override
      public Void visitTypeCast(TypeCastTree node, Void unused) {
        check();
        return super.visitTypeCast(node, unused);
      }

      @Override
      public Void visitInstanceOf(InstanceOfTree node, Void unused) {
        check();
        return super.visitInstanceOf(node, unused);
      }

      @Override
      public Void visitBindingPattern(BindingPatternTree node, Void unused) {
        check();
        return super.visitBindingPattern(node, unused);
      }

      @Override
      public Void visitMemberReference(MemberReferenceTree node, Void unused) {
        check();
        return super.visitMemberReference(node, unused);
      }

      private void check() {
        if (!found.get() && test.test(getCurrentPath())) {
          found.set(true);
        }
      }
    }.scan(method, null);
    return found.get();
  }

  /**
   * Whether the creation at {@code path} only ever reaches library signers, so the engine it creates
   * is a signer's primitive and encrypts nothing. It does when it is a constructor argument of a
   * signer ({@link #isSignerArgument}), or when it initialises an effectively final local, directly
   * or wrapped in constructors, and every use of that local does the same:
   * {@code RSAEngine engine = new RSAEngine(); return new PSSSigner(engine, 32);}. Locals are followed
   * {@link #MAX_LOCAL_DEPTH} deep; a field, a reassigned or unused local, or any other use (a method
   * argument, a return, a wrapper that is not a signer) does not count.
   */
  static boolean onlyReachesSigners(TreePath path, RuleContext ctx) {
    return onlyReachesSigners(path, ctx, 0);
  }

  private static boolean onlyReachesSigners(TreePath path, RuleContext ctx, int depth) {
    if (isSignerArgument(path, ctx)) {
      return true;
    }
    if (depth >= MAX_LOCAL_DEPTH) {
      return false;
    }
    TreePath outer = path;
    for (TreePath parent = path.getParentPath(); parent != null
        && parent.getLeaf() instanceof NewClassTree wrapper
        && wrapper.getArguments().contains(outer.getLeaf()); parent = parent.getParentPath()) {
      outer = parent;
    }
    @Nullable TreePath declaration = outer.getParentPath();
    if (declaration == null || !(declaration.getLeaf() instanceof VariableTree variable)
        || !outer.getLeaf().equals(variable.getInitializer())
        || !(ctx.trees().getElement(declaration) instanceof VariableElement local)
        || local.getKind() != ElementKind.LOCAL_VARIABLE) {
      return false;
    }
    // A local's scope ends with the block, case, loop or try that declares it, also in an
    // initializer block or a lambda outside any method.
    @Nullable TreePath scope = declaration.getParentPath();
    if (scope == null) {
      return false;
    }
    LocalScan scan = LocalScan.within(scope, local, ctx);
    if (scan.reassigned() || scan.reads().isEmpty()) {
      return false;
    }
    for (TreePath read : scan.reads()) {
      if (!onlyReachesSigners(read, ctx, depth + 1)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether the library signer created at {@code path} takes a cipher engine that signs
   * ({@code RSABlindingEngine}, a CIPHER_CLASS row with role SIGNATURE) as a constructor argument,
   * created there or in an effectively final local: {@code new PSSSigner(new RSABlindingEngine(), ...)}
   * makes RSA blind signatures, not ordinary ones.
   */
  static boolean wrapsSigningCipher(TreePath path, RuleContext ctx) {
    if (!(path.getLeaf() instanceof NewClassTree creation)) {
      return false;
    }
    for (ExpressionTree argument : creation.getArguments()) {
      TreePath argumentPath = new TreePath(path, argument);
      if (argument instanceof IdentifierTree
          && ctx.trees().getElement(argumentPath) instanceof VariableElement local
          && local.getKind() == ElementKind.LOCAL_VARIABLE) {
        @Nullable TreePath initializer = effectivelyFinalInitializer(argumentPath, local, ctx);
        if (initializer == null) {
          continue;
        }
        argumentPath = initializer;
      }
      if (argumentPath.getLeaf() instanceof NewClassTree inner && signsAsCipher(argumentPath, inner, ctx)) {
        return true;
      }
    }
    return false;
  }

  private static boolean signsAsCipher(TreePath path, NewClassTree creation, RuleContext ctx) {
    return libraryClass(path, creation, ctx)
        .filter(entry -> entry.type() == RequestType.CIPHER_CLASS
            && entry.classification() instanceof Vulnerable vulnerable
            && vulnerable.role() == Role.SIGNATURE)
        .isPresent();
  }

  /**
   * Whether the expression at {@code path} is a constructor argument of a library signer, directly
   * or through wrapping constructors: {@code new PSSSigner(new RSAEngine(), digest, 32)},
   * {@code new GenericSigner(new PKCS1Encoding(new RSAEngine()), digest)}.
   */
  private static boolean isSignerArgument(TreePath path, RuleContext ctx) {
    Tree argument = path.getLeaf();
    for (TreePath parent = path.getParentPath(); parent != null
        && parent.getLeaf() instanceof NewClassTree creation
        && creation.getArguments().contains(argument); parent = parent.getParentPath()) {
      if (libraryClass(parent, creation, ctx).filter(entry -> SIGNER_TYPES.contains(entry.type())).isPresent()) {
        return true;
      }
      argument = creation;
    }
    return false;
  }

  /** The simple name a type is written with ({@code RSAEngine}, {@code engines.RSAEngine}). */
  private static @Nullable Name simpleNameOf(Tree type) {
    return type instanceof MemberSelectTree qualified ? qualified.getIdentifier()
        : type instanceof IdentifierTree plain ? plain.getName() : null;
  }

  private static Optional<Request> matchCall(TreePath path, MethodInvocationTree call, RuleContext ctx) {
    Optional<Request> bls = matchBlsScheme(path, call, ctx);
    if (bls.isPresent()) {
      return bls;
    }
    Optional<Request> blsPrimitive = matchBlsPrimitive(path, call, ctx);
    if (blsPrimitive.isPresent()) {
      return blsPrimitive;
    }
    Optional<Request> sshdFactory = matchSshdSecurityFactory(path, call, ctx);
    if (sshdFactory.isPresent()) {
      return sshdFactory;
    }
    Optional<Request> sshdAll = matchSshdAllConstants(path, call, ctx);
    if (sshdAll.isPresent()) {
      return sshdAll;
    }
    Optional<Request> tinkHelper = matchTinkKeyHelper(path, call, ctx);
    if (tinkHelper.isPresent()) {
      return tinkHelper;
    }
    Optional<Request> tinkPem = matchTinkPemKey(path, call, ctx);
    if (tinkPem.isPresent()) {
      return tinkPem;
    }
    if (call.getMethodSelect() instanceof IdentifierTree bare) {
      Optional<Request> tink = matchTinkStaticCall(path, call, bare, ctx);
      if (tink.isPresent()) {
        return tink;
      }
    }
    if (call.getMethodSelect() instanceof MemberSelectTree factory) {
      Optional<Request> library = matchTinkCall(path, call, factory, ctx);
      if (library.isEmpty()) {
        library = matchOpenPgpCall(path, call, factory, ctx);
      }
      if (library.isEmpty()) {
        library = matchPgpainlessCall(path, call, factory, ctx);
      }
      if (library.isEmpty()) {
        library = matchTinkProtoCurve(path, call, factory, ctx);
      }
      if (library.isEmpty()) {
        library = matchKexSetting(path, call, factory, ctx);
      }
      if (library.isEmpty()) {
        library = matchJschKeyType(path, call, factory, ctx);
      }
      if (library.isPresent()) {
        return library;
      }
    }
    // SSHD's and OpenPGP's methods qualified or bare: statically imported, or inherited by a subclass.
    ExpressionTree methodSelect = call.getMethodSelect();
    if (methodSelect instanceof MemberSelectTree || methodSelect instanceof IdentifierTree) {
      Optional<Request> sshd = matchOpenPgpIdCall(path, call, methodSelect, ctx);
      if (sshd.isEmpty()) {
        sshd = matchOpenPgpDefault(path, call, methodSelect, ctx);
      }
      if (sshd.isEmpty()) {
        sshd = matchSshdKexList(path, call, methodSelect, ctx);
      }
      if (sshd.isEmpty()) {
        sshd = matchSshdSignatureList(path, call, methodSelect, ctx);
      }
      if (sshd.isEmpty()) {
        sshd = matchSshdLookup(path, call, methodSelect, ctx);
      }
      if (sshd.isEmpty()) {
        sshd = matchSshdKeyGeneration(path, call, methodSelect, ctx);
      }
      if (sshd.isPresent()) {
        return sshd;
      }
    }
    if (!(call.getMethodSelect() instanceof MemberSelectTree select) || call.getArguments().isEmpty()
        || !isOneOf(select.getIdentifier(), SITE_METHODS)) {
      return Optional.empty();
    }
    List<? extends ExpressionTree> args = call.getArguments();
    TreePath receiver = new TreePath(path, select.getExpression());
    TreePath first = new TreePath(path, args.get(0));
    switch (select.getIdentifier().toString()) {
      case "getInstance" -> {
        @Nullable RequestType type = FACTORIES.get(staticOwner(receiver, ctx));
        if (type == null) {
          type = tinkEngineFactory(receiver, ctx);
        }
        return type == null ? Optional.empty() : request(call, type, single(first, ctx));
      }
      case "setNamedGroups" -> {
        return receiverIs(receiver, ctx, List.of(SSL_PARAMETERS))
            ? request(call, RequestType.TLS_NAMED_GROUP, stringArray(first, ctx))
            : Optional.empty();
      }
      case "setSignatureSchemes" -> {
        return receiverIs(receiver, ctx, List.of(SSL_PARAMETERS))
            ? request(call, RequestType.TLS_SIGNATURE_SCHEME, stringArray(first, ctx))
            : Optional.empty();
      }
      case "setCipherSuites" -> {
        return receiverIs(receiver, ctx, List.of(SSL_PARAMETERS))
            ? request(call, RequestType.TLS_CIPHER_SUITE, stringArray(first, ctx))
            : Optional.empty();
      }
      case "setEnabledCipherSuites" -> {
        return receiverIs(receiver, ctx, SSL_ENDPOINTS)
            ? request(call, RequestType.TLS_CIPHER_SUITE, stringArray(first, ctx))
            : Optional.empty();
      }
      case "setProtocols" -> {
        return receiverIs(receiver, ctx, List.of(SSL_PARAMETERS))
            ? protocols(call, constantArray(first, ctx))
            : Optional.empty();
      }
      case "setEnabledProtocols" -> {
        return receiverIs(receiver, ctx, SSL_ENDPOINTS)
            ? protocols(call, constantArray(first, ctx))
            : Optional.empty();
      }
      case "setProperty" -> {
        return matchProperty(path, call, receiver, first, ctx);
      }
      case "newSignatureMethod" -> {
        return receiverIs(receiver, ctx, List.of(XML_SIGNATURE_FACTORY))
            ? request(call, RequestType.XML_SIGNATURE_METHOD, single(first, ctx))
            : Optional.empty();
      }
      default -> {
        return Optional.empty();
      }
    }
  }

  /**
   * {@code BLS12_381BasicScheme.sign(sk, message)}, {@code BLS12_381Aggregation.aggregate(signatures)}:
   * Bouncy Castle's static BLS12_381 scheme API (#162), qualified or statically imported. Its classes
   * have private constructors, so these calls are where BLS keys and signatures are made. {@code keyGen}
   * is key material; signing, verifying, proving possession and aggregating are signatures. The method
   * is resolved, so only a method of a {@code BLS12_381*} class in {@code org.bouncycastle.crypto.bls}
   * counts.
   */
  private static Optional<Request> matchBlsScheme(TreePath path, MethodInvocationTree call, RuleContext ctx) {
    ExpressionTree select = call.getMethodSelect();
    @Nullable Name method = select instanceof MemberSelectTree member ? member.getIdentifier()
        : select instanceof IdentifierTree identifier ? identifier.getName() : null;
    if (method == null || !isBlsMethod(method)) {
      return Optional.empty();
    }
    @Nullable Element element = ctx.trees().getElement(new TreePath(path, select));
    return element == null || element.getKind() != ElementKind.METHOD
        || !(element.getEnclosingElement() instanceof TypeElement owner)
        ? Optional.empty()
        : blsRequest(call, method, owner);
  }

  private static boolean isBlsMethod(Name method) {
    return method.contentEquals("keyGen") || isOneOf(method, BLS_SIGNATURE_CALLS);
  }

  /** The request for BLS method {@code method} of {@code owner}, if {@code owner} is a scheme class. */
  private static Optional<Request> blsRequest(Tree site, Name method, TypeElement owner) {
    String name = owner.getSimpleName().toString();
    return owner.getQualifiedName().toString().startsWith(BLS_PACKAGE) && name.startsWith(BLS_SCHEME_PREFIX)
        ? PqcCatalog.classifyClass(name).map(entry -> new Request(site,
            method.contentEquals("keyGen") ? RequestType.KEY_PAIR_CLASS : RequestType.SIGNER_CLASS,
            List.of(new Named(name, entry.classification()))))
        : Optional.empty();
  }

  /**
   * {@code new BLS12_381G2HashToCurve(dst).hashToCurve(m)}: BLS assembled from Bouncy Castle's pairing
   * primitives (#167), reported when the same method also multiplies a G2 point by a scalar (signing,
   * H(m)·sk) or pairs (verifying). A pairing or a G2 multiply without the hash (a KZG commitment) and
   * the hash alone are not signatures, so neither reports. Each method is resolved to its class in
   * {@code org.bouncycastle.crypto.bls}.
   */
  private static Optional<Request> matchBlsPrimitive(TreePath path, MethodInvocationTree call, RuleContext ctx) {
    if (!(call.getMethodSelect() instanceof MemberSelectTree select)
        || !select.getIdentifier().contentEquals("hashToCurve")
        || !isBlsMethodOf(ctx.trees().getElement(new TreePath(path, select)), BLS_HASH_TO_G2)
        || !anyInEnclosingMethod(path, site -> site.getLeaf() instanceof MethodInvocationTree other
            && other.getMethodSelect() instanceof MemberSelectTree used
            && (BLS_G2_MULTIPLY.contains(used.getIdentifier().toString())
                    && isBlsMethodOf(ctx.trees().getElement(new TreePath(site, used)), BLS_G2_POINT)
                || BLS_PAIRINGS.contains(used.getIdentifier().toString())
                    && isBlsMethodOf(ctx.trees().getElement(new TreePath(site, used)), BLS_PAIRING)))) {
      return Optional.empty();
    }
    return PqcCatalog.classifyClass(BLS_HASH_TO_G2).map(entry -> new Request(call, RequestType.SIGNER_CLASS,
        List.of(new Named(BLS_HASH_TO_G2, entry.classification()))));
  }

  /** Whether {@code element} is a method of a class named {@code owner} in Bouncy Castle's BLS package. */
  private static boolean isBlsMethodOf(@Nullable Element element, String owner) {
    return element instanceof ExecutableElement
        && element.getEnclosingElement() instanceof TypeElement type
        && type.getSimpleName().contentEquals(owner)
        && type.getQualifiedName().toString().startsWith(BLS_PACKAGE);
  }

  /**
   * {@code BLS12_381BasicScheme::sign}, {@code EcdsaSignKeyManager::ecdsaP256Template}: a reference to
   * a library method that chooses an algorithm without reading an argument (#166), reported as the
   * call would be. The reference is resolved, so only a static method declared by a BLS12_381 scheme
   * class or by one of Tink's classes counts. {@code KeyTemplates::get} is not: the name it chooses
   * is an argument the reference does not have.
   */
  private static Optional<Request> matchMemberReference(TreePath path, MemberReferenceTree reference,
      RuleContext ctx) {
    if (reference.getMode() != MemberReferenceTree.ReferenceMode.INVOKE) {
      return Optional.empty();
    }
    Name method = reference.getName();
    boolean bls = isBlsMethod(method);
    @Nullable Name written = simpleNameOf(reference.getQualifierExpression());
    boolean tink = isOneOf(method, TINK_FACTORIES) || method.toString().endsWith("Template")
        || written != null && isOneOf(written, TINK_TEMPLATE_CLASSES);
    if (!bls && !tink
        || !(ctx.trees().getElement(path) instanceof ExecutableElement element)
        || !element.getModifiers().contains(Modifier.STATIC)
        || !(element.getEnclosingElement() instanceof TypeElement owner)) {
      return Optional.empty();
    }
    Optional<Request> request = bls ? blsRequest(reference, method, owner) : Optional.empty();
    return request.isPresent() || !tink || !inTink(owner)
        ? request
        : tinkCall(path, reference, owner.getSimpleName(), method, ctx);
  }

  /**
   * The catalog row of a class matched where it is constructed, by simple name. The BLS12_381 scheme
   * classes are never constructed (their constructors are private), so a project class named like
   * one is not Bouncy Castle's.
   */
  private static Optional<PqcCatalog.ClassEntry> constructedClass(String simpleName) {
    return simpleName.startsWith(BLS_SCHEME_PREFIX) ? Optional.empty() : PqcCatalog.classifyClass(simpleName);
  }

  private static Optional<Request> matchProperty(TreePath path, MethodInvocationTree call,
      TreePath receiver, TreePath key, RuleContext ctx) {
    String owner = staticOwner(receiver, ctx);
    if (call.getArguments().size() != 2
        || !("java.lang.System".equals(owner) || "java.security.Security".equals(owner))) {
      return Optional.empty();
    }
    @Nullable String property = constantString(key, ctx);
    @Nullable String value = constantString(new TreePath(path, call.getArguments().get(1)), ctx);
    if (property == null || value == null) {
      return Optional.empty();
    }
    if (JSCH_KEX_PROPERTY.equals(property)) {
      return "java.lang.System".equals(owner) ? kexList(call, value) : Optional.empty();
    }
    if (JSCH_SIGNATURE_PROPERTIES.contains(property)) {
      return "java.lang.System".equals(owner) ? signatureList(call, value) : Optional.empty();
    }
    if (PROTOCOL_PROPERTIES.contains(property)) {
      return "java.lang.System".equals(owner)
          ? protocols(call, PqcCatalog.splitList(value))
          : Optional.empty();
    }
    RequestType type = TLS_PROPERTIES.get(property);
    return type == null ? Optional.empty() : request(call, type, PqcCatalog.splitList(value));
  }

  private static Optional<Request> matchCreation(TreePath path, NewClassTree creation, RuleContext ctx) {
    @Nullable Name simpleName = simpleNameOf(creation.getIdentifier());
    if (simpleName == null) {
      return Optional.empty();
    }
    if (isOneOf(simpleName, PGP_SIGNER_BUILDERS) || isOneOf(simpleName, PGP_KEY_PAIRS)) {
      return matchOpenPgpCreation(path, creation, isOneOf(simpleName, PGP_SIGNER_BUILDERS), BC_OPENPGP_PACKAGE, ctx);
    }
    if (isOneOf(simpleName, PGP_KEY_PACKETS)) {
      return matchOpenPgpCreation(path, creation, false, BC_PACKET_PACKAGE, ctx);
    }
    if (simpleName.contentEquals("SSLParameters")) {
      return matchSslParameters(path, creation, ctx);
    }
    if (isOneOf(simpleName, TINK_SUBTLE_CLASSES)) {
      // new EcdsaSignJce(key): only Tink's own class, resolved, names the algorithm.
      return ctx.typeOf(path) instanceof DeclaredType declared
              && declared.asElement() instanceof TypeElement type && inTink(type)
          ? tinkRequest(creation, simpleName.toString(), simpleName.toString())
          : Optional.empty();
    }
    if (!isOneOf(simpleName, SPEC_SIMPLE_NAMES)) {
      return matchLibraryClass(path, creation, simpleName, ctx);
    }
    String type = ctx.qualifiedNameOf(ctx.typeOf(path));
    if (NAMED_PARAMETER_SPEC.equals(type)) {
      return creation.getArguments().size() == 1
          ? request(creation, RequestType.PARAMETER_SPEC, RequestType.KEY_PAIR_GENERATOR,
              single(new TreePath(path, creation.getArguments().get(0)), ctx))
          : Optional.empty();
    }
    Vulnerable family = PARAMETER_SPECS.get(type);
    if (family == null) {
      return Optional.empty();
    }
    String written = family.canonicalName();
    if ("java.security.spec.ECGenParameterSpec".equals(type) && creation.getArguments().size() == 1) {
      @Nullable String curve = constantString(new TreePath(path, creation.getArguments().get(0)), ctx);
      written = curve == null ? written : curve;
    }
    return Optional.of(new Request(creation, RequestType.PARAMETER_SPEC,
        List.of(new Named(written, family))));
  }

  /**
   * {@code new SSLParameters(cipherSuites)} and {@code new SSLParameters(cipherSuites, protocols)}.
   * A site is one request, so the two-argument form reports its protocol list when that leaves out
   * TLSv1.3 (CK-PQC-KEY-EXCHANGE then names the suites in the same message, see
   * {@link #constructorSuites}), and its suites otherwise.
   */
  private static Optional<Request> matchSslParameters(TreePath path, NewClassTree creation,
      RuleContext ctx) {
    List<? extends ExpressionTree> arguments = creation.getArguments();
    if (arguments.isEmpty() || arguments.size() > 2
        || !SSL_PARAMETERS.equals(ctx.qualifiedNameOf(ctx.typeOf(path)))) {
      return Optional.empty();
    }
    List<String> protocolNames = arguments.size() == 2
        ? constantArray(new TreePath(path, arguments.get(1)), ctx)
        : List.of();
    if (protocolNames.stream().anyMatch(name -> name.regionMatches(true, 0, "DTLS", 0, 4))) {
      // DTLS has no TLS 1.3 suites to move to (a DTLS engine with only TLS_AES_* fails to start).
      return Optional.empty();
    }
    Optional<Request> protocols = protocols(creation, protocolNames);
    return protocols.isPresent()
        ? protocols
        : request(creation, RequestType.TLS_CIPHER_SUITE, constructorSuites(path, ctx));
  }

  /**
   * The constant cipher suites of the {@code new SSLParameters(cipherSuites, ...)} at {@code path},
   * or an empty list for any other site.
   */
  static List<String> constructorSuites(TreePath path, RuleContext ctx) {
    return sslParametersSuites(path)
        .map(suites -> stringArray(suites, ctx))
        .orElse(List.of());
  }

  /**
   * Whether every suite of the {@code new SSLParameters(cipherSuites, ...)} at {@code path} is a
   * constant, so that a missing TLS 1.3 suite is really missing.
   */
  static boolean constructorSuitesComplete(TreePath path, RuleContext ctx) {
    return sslParametersSuites(path)
        .map(suites -> !constantArray(suites, ctx).isEmpty())
        .orElse(false);
  }

  private static Optional<TreePath> sslParametersSuites(TreePath path) {
    if (!(path.getLeaf() instanceof NewClassTree creation) || creation.getArguments().isEmpty()) {
      return Optional.empty();
    }
    @Nullable Name simpleName = simpleNameOf(creation.getIdentifier());
    return simpleName != null && simpleName.contentEquals("SSLParameters")
        ? Optional.of(new TreePath(path, creation.getArguments().get(0)))
        : Optional.empty();
  }

  /**
   * A library class that names its algorithm: matched by simple name, then required to resolve into
   * a Bouncy Castle or Nimbus package, so a project class of the same name is not reported (#73).
   */
  private static Optional<Request> matchLibraryClass(TreePath path, NewClassTree creation, Name simpleName,
      RuleContext ctx) {
    if (simpleName.contentEquals(JCA_CONTENT_SIGNER_BUILDER)) {
      return creation.getArguments().isEmpty() || !inLibraryPackage(path, creation, ctx)
          ? Optional.empty()
          : request(creation, RequestType.SIGNATURE,
              single(new TreePath(path, creation.getArguments().get(0)), ctx));
    }
    String name = simpleName.toString();
    return libraryClass(path, creation, ctx).map(entry -> {
      RequestType type = entry.type();
      if (type == RequestType.SIGNER_CLASS
          && ctx.qualifiedNameOf(ctx.typeOf(new TreePath(path, creation.getIdentifier()))).startsWith(NIMBUS_PACKAGE)) {
        type = RequestType.JOSE_SIGNER_CLASS;
      }
      return new Request(creation, type, List.of(new Named(name, entry.classification())));
    });
  }

  /**
   * The catalog row of the library class constructed at {@code creationPath}: its simple name is
   * listed and the class named resolves into a Bouncy Castle or Nimbus package. The identifier is
   * resolved, not the expression, so an anonymous subclass ({@code new ECDSASigner() {}}) counts.
   * A file whose library import does not resolve is never analyzed, so in analyzed code the type
   * always resolves. A project class that merely shares the name, or extends the library class
   * under its own name, is not matched; neither is a relocated copy ({@code shaded.org.bouncycastle}).
   */
  private static Optional<PqcCatalog.ClassEntry> libraryClass(TreePath creationPath, NewClassTree creation,
      RuleContext ctx) {
    @Nullable Name simpleName = simpleNameOf(creation.getIdentifier());
    return simpleName == null ? Optional.empty()
        : constructedClass(simpleName.toString()).filter(entry -> inLibraryPackage(creationPath, creation, ctx));
  }

  private static boolean inLibraryPackage(TreePath creationPath, NewClassTree creation, RuleContext ctx) {
    String qualified = ctx.qualifiedNameOf(ctx.typeOf(new TreePath(creationPath, creation.getIdentifier())));
    return qualified.startsWith(NIMBUS_PACKAGE) || qualified.startsWith(BC_PACKAGE);
  }

  /**
   * {@code (RSAPublicKey) key}, {@code key instanceof ECPublicKey ec}, {@code case RSAPublicKey rsa ->},
   * {@code o instanceof Holder(RSAPublicKey rsa)}, also through a type annotation or an intersection
   * cast.
   */
  private static Optional<Request> matchKeyType(TreePath path, Tree site, Tree typeTree, RuleContext ctx) {
    // (@NonNull RSAPublicKey) key names the annotated type; (Serializable & ECPublicKey) key names
    // each bound, and the first key type among them is the one reported.
    if (typeTree instanceof AnnotatedTypeTree annotated) {
      return matchKeyType(path, site, annotated.getUnderlyingType(), ctx);
    }
    if (typeTree instanceof IntersectionTypeTree intersection) {
      return intersection.getBounds().stream()
          .map(bound -> matchKeyType(path, site, bound, ctx))
          .flatMap(Optional::stream)
          .findFirst();
    }
    @Nullable Name simpleName = simpleNameOf(typeTree);
    if (simpleName == null || !isOneOf(simpleName, KEY_TYPE_SIMPLE_NAMES)) {
      return Optional.empty();
    }
    Vulnerable family = KEY_TYPES.get(ctx.qualifiedNameOf(ctx.typeOf(new TreePath(path, typeTree))));
    return family == null
        ? Optional.empty()
        : Optional.of(new Request(site, RequestType.KEY_TYPE,
            List.of(new Named(family.canonicalName(), family))));
  }

  /**
   * {@code EcdsaParameters.builder()}, {@code EcdsaSignKeyManager.ecdsaP256Template()},
   * {@code SignatureKeyTemplates.createEcdsaKeyTemplate(...)},
   * {@code KeyTemplates.get("ECDSA_P256")}. Names are compared before anything is
   * allocated or resolved: almost every call in a codebase fails the first check.
   */
  private static Optional<Request> matchTinkCall(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    @Nullable Name owner = simpleNameOf(select.getExpression());
    if (owner == null) {
      return Optional.empty();
    }
    Optional<Request> request = tinkCall(path, call, owner, select.getIdentifier(), ctx);
    return request.isPresent() && ctx.trees().getElement(new TreePath(path, select.getExpression()))
            instanceof TypeElement type && inTink(type)
        ? request
        : Optional.empty();
  }

  /**
   * The same calls statically imported and written bare: {@code ecdsaP256Template()},
   * {@code get("ECDSA_P256")}. The call is resolved to the method it names, and the class declaring
   * it stands in for the owner, so a project's own {@code builder()} or {@code get(...)} never
   * matches.
   */
  private static Optional<Request> matchTinkStaticCall(TreePath path, MethodInvocationTree call,
      IdentifierTree bare, RuleContext ctx) {
    Name name = bare.getName();
    if (!endsWith(name, "Template") && !isOneOf(name, TINK_FACTORIES) && !name.contentEquals("get")
        && !name.contentEquals("generateEntryFromParametersName")) {
      return Optional.empty();
    }
    @Nullable Element method = ctx.trees().getElement(new TreePath(path, bare));
    return method instanceof ExecutableElement executable && executable.getModifiers().contains(Modifier.STATIC)
            && executable.getEnclosingElement() instanceof TypeElement owner && inTink(owner)
        ? tinkCall(path, call, owner.getSimpleName(), bare.getName(), ctx)
        : Optional.empty();
  }

  /** Whether {@code name} ends with {@code suffix}, read in place: most calls fail this check. */
  private static boolean endsWith(Name name, String suffix) {
    int offset = name.length() - suffix.length();
    if (offset < 0) {
      return false;
    }
    for (int i = 0; i < suffix.length(); i++) {
      if (name.charAt(offset + i) != suffix.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The Tink request for {@code owner.method(...)} by name alone; the caller checks that the owner is
   * Tink's.
   */
  private static Optional<Request> tinkCall(TreePath path, Tree call, Name owner, Name method,
      RuleContext ctx) {
    Optional<Request> request;
    if (isOneOf(method, TINK_FACTORIES) && (isOneOf(owner, TINK_PARAMETER_CLASSES)
        || isOneOf(owner, TINK_SUBTLE_CLASSES) || isOneOf(owner, TINK_SUBTLE_FACTORIES))) {
      request = tinkRequest(call, owner.toString(), owner.toString());
    } else if (isOneOf(owner, TINK_KEY_MANAGERS) && method.toString().endsWith("Template")) {
      // Listed by manager, reported by the template it returns: ecdsaP256Template.
      request = tinkRequest(call, owner.toString(), method.toString());
    } else if (isOneOf(owner, TINK_TEMPLATE_CLASSES)) {
      request = tinkRequest(call, method.toString(), method.toString());
    } else if ((owner.contentEquals("KeyTemplates") && method.contentEquals("get")
        || owner.contentEquals("KeysetHandle") && method.contentEquals("generateEntryFromParametersName"))
        && call instanceof MethodInvocationTree invocation && invocation.getArguments().size() == 1) {
      request = tinkTemplateName(invocation,
          constantString(new TreePath(path, invocation.getArguments().get(0)), ctx));
    } else {
      request = Optional.empty();
    }
    return request;
  }

  /** {@code PredefinedSignatureParameters.ECDSA_P256}, {@code HpkeParameters.KemId.X_WING}. */
  private static Optional<Request> matchTinkConstant(TreePath path, MemberSelectTree select,
      Name owner, RuleContext ctx) {
    return tinkConstant(path, select, owner, select.getIdentifier(), ctx);
  }

  /** The Tink constant {@code constant} of {@code owner}, written at {@code site}. */
  private static Optional<Request> tinkConstant(TreePath path, Tree site, Name owner, Name name,
      RuleContext ctx) {
    if (!isOneOf(owner, TINK_CONSTANT_OWNERS)) {
      return Optional.empty();
    }
    String constant = name.toString();
    Optional<Request> request = tinkRequest(site, constant, constant);
    return request.isPresent() && ctx.trees().getElement(path) instanceof VariableElement field
            && field.getEnclosingElement() instanceof TypeElement type && inTink(type)
        ? request
        : Optional.empty();
  }

  /**
   * {@code KeyTemplates.get("ECDSA_P256")}, {@code KeysetHandle.generateEntryFromParametersName(...)}:
   * a registered template name, reported under the Tink type of its use: a JWT signature by its
   * {@code JWT_} prefix, hybrid encryption by its key-establishment role or ML-KEM family. A name that
   * is not constant is not followed.
   */
  private static Optional<Request> tinkTemplateName(MethodInvocationTree call, @Nullable String name) {
    if (name == null) {
      return Optional.empty();
    }
    return PqcCatalog.classify(RequestType.TINK_TEMPLATE_NAME, name).map(classification -> {
      RequestType type;
      if (name.startsWith("JWT_")) {
        type = RequestType.TINK_JWT_SIGNATURE;
      } else if (classification instanceof Vulnerable vulnerable && vulnerable.role() == Role.KEY_ESTABLISHMENT
          || classification instanceof PostQuantum postQuantum && postQuantum.family() == Family.ML_KEM) {
        type = RequestType.TINK_HYBRID;
      } else {
        type = RequestType.TINK_SIGNATURE;
      }
      return new Request(call, type, List.of(new Named(name, classification)));
    });
  }

  /** The request for the catalog entry of {@code lookup}, reported under the name {@code written}. */
  private static Optional<Request> tinkRequest(Tree tree, String lookup, String written) {
    for (RequestType type : TINK_TYPES) {
      Optional<Classification> classification = PqcCatalog.classify(type, lookup);
      if (classification.isPresent()) {
        return Optional.of(new Request(tree, type, List.of(new Named(written, classification.get()))));
      }
    }
    return Optional.empty();
  }

  /** {@code BuiltinDHFactories.curve25519}, {@code BuiltinSignatures.ed25519}. */
  private static Optional<Request> matchSshdConstant(TreePath path, MemberSelectTree select,
      Name owner, RuleContext ctx) {
    return sshdConstant(path, select, owner, select.getIdentifier(), ctx);
  }

  /** The SSHD constant {@code name} of {@code owner}, written at {@code site}. */
  private static Optional<Request> sshdConstant(TreePath path, Tree site, Name owner, Name name,
      RuleContext ctx) {
    if (owner.contentEquals(SSHD_KEX_OWNER) && name.contentEquals(SSHD_VALUES)) {
      return sshdValues(path, site, ctx);
    }
    if (!isOneOf(owner, SSHD_CONSTANT_OWNERS) || readsConstant(path)) {
      return Optional.empty();
    }
    RequestType type = owner.contentEquals(SSHD_KEX_OWNER) ? RequestType.SSH_KEX : RequestType.SSH_SIGNATURE;
    String constant = name.toString();
    Optional<Classification> classification = PqcCatalog.classify(type, constant);
    return classification.isPresent() && ctx.trees().getElement(path) instanceof VariableElement field
            && field.getEnclosingElement() instanceof TypeElement enumType
            && enumType.getQualifiedName().toString().startsWith(SSHD_PACKAGE)
        ? Optional.of(new Request(site, type, List.of(new Named(constant, classification.get()))))
        : Optional.empty();
  }

  /**
   * {@code BuiltinDHFactories.VALUES} handed on as a list: an argument of a call or a creation
   * ({@code setUpTransformedFactories(false, VALUES, DH2KEX)}, {@code new ArrayList<>(VALUES)}). It is
   * an EnumSet in declaration order (2.20.1, javap -c), classical dhg1 first, so it is judged as the
   * ordered list of the enum's constants as compiled against. Iterated, streamed or queried
   * ({@code contains}, {@code containsAll}, ...) it chooses nothing.
   */
  private static Optional<Request> sshdValues(TreePath path, Tree site, RuleContext ctx) {
    if (!isHandedOn(path) || !(ctx.trees().getElement(path) instanceof VariableElement field)
        || !(field.getEnclosingElement() instanceof TypeElement enumType)
        || enumType.getKind() != ElementKind.ENUM
        || !enumType.getQualifiedName().toString().startsWith(SSHD_PACKAGE)) {
      return Optional.empty();
    }
    List<String> constants = enumType.getEnclosedElements().stream()
        .filter(element -> element.getKind() == ElementKind.ENUM_CONSTANT)
        .map(element -> element.getSimpleName().toString())
        .toList();
    return kexList(site, constants, RequestType.SSH_KEX);
  }

  /**
   * {@code BuiltinDHFactories.values()} or {@code EnumSet.allOf(BuiltinDHFactories.class)} handed on as
   * a list (#150): the same constants as VALUES in the same order (declaration order for values(),
   * JLS 8.9.3; ordinal order for an EnumSet), built at run time. Judged like VALUES when handed on
   * directly or through order-keeping wrappers ({@code Arrays.asList}, {@code List.of},
   * {@code List.copyOf}, {@code EnumSet.copyOf}, {@code Collections.unmodifiable*}); a stream, a
   * {@code Set.of} copy, a loop or a query chooses nothing this rule can see.
   */
  private static Optional<Request> matchSshdAllConstants(TreePath path, MethodInvocationTree call,
      RuleContext ctx) {
    if (!isSshdAllConstantsCall(call) || !(call.getMethodSelect() instanceof MemberSelectTree select)) {
      return Optional.empty();
    }
    ExpressionTree typeTree = call.getArguments().isEmpty()
        ? select.getExpression()
        : ((MemberSelectTree) call.getArguments().get(0)).getExpression();
    TreePath typePath = call.getArguments().isEmpty()
        ? new TreePath(new TreePath(path, select), typeTree)
        : new TreePath(new TreePath(path, call.getArguments().get(0)), typeTree);
    if (!call.getArguments().isEmpty()
        && !(ctx.trees().getElement(new TreePath(path, select)) instanceof ExecutableElement allOf
            && allOf.getEnclosingElement() instanceof TypeElement enumSet
            && enumSet.getQualifiedName().contentEquals("java.util.EnumSet"))) {
      return Optional.empty();
    }
    if (!(ctx.trees().getElement(typePath) instanceof TypeElement enumType)
        || enumType.getKind() != ElementKind.ENUM
        || !enumType.getSimpleName().contentEquals(SSHD_KEX_OWNER)
        || !enumType.getQualifiedName().toString().startsWith(SSHD_PACKAGE)) {
      return Optional.empty();
    }
    TreePath outer = path;
    for (TreePath next = orderedWrapper(outer); next != null; next = orderedWrapper(outer)) {
      outer = next;
    }
    if (!isHandedOn(outer) || isStreamFactory(outer)) {
      return Optional.empty();
    }
    List<String> constants = enumType.getEnclosedElements().stream()
        .filter(element -> element.getKind() == ElementKind.ENUM_CONSTANT)
        .map(element -> element.getSimpleName().toString())
        .toList();
    return kexList(call, constants, RequestType.SSH_KEX);
  }

  /** {@code X.values()}, or {@code EnumSet.allOf(X.class)} written with a class literal. */
  private static boolean isSshdAllConstantsCall(MethodInvocationTree call) {
    if (!(call.getMethodSelect() instanceof MemberSelectTree select)) {
      return false;
    }
    if (call.getArguments().isEmpty()) {
      return select.getIdentifier().contentEquals("values");
    }
    return call.getArguments().size() == 1 && select.getIdentifier().contentEquals("allOf")
        && call.getArguments().get(0) instanceof MemberSelectTree literal
        && literal.getIdentifier().contentEquals("class");
  }

  /** The call that wraps the expression at {@code path} in an order-keeping collection, or null. */
  private static @Nullable TreePath orderedWrapper(TreePath path) {
    TreePath parent = path.getParentPath();
    return parent != null && parent.getLeaf() instanceof MethodInvocationTree call
            && call.getArguments().size() == 1 && call.getArguments().get(0).equals(path.getLeaf())
            && call.getMethodSelect() instanceof MemberSelectTree select
            && isOneOf(select.getIdentifier(), ORDERED_WRAPPERS)
            && isOneOfNullable(simpleNameOf(select.getExpression()), ORDERED_WRAPPER_OWNERS)
        ? parent
        : null;
  }

  /** Whether the expression at {@code path} is the argument of {@code Arrays.stream} or {@code Stream.of}. */
  private static boolean isStreamFactory(TreePath path) {
    TreePath parent = path.getParentPath();
    return parent != null && parent.getLeaf() instanceof MethodInvocationTree call
        && call.getMethodSelect() instanceof MemberSelectTree select
        && (select.getIdentifier().contentEquals("stream")
            || select.getIdentifier().contentEquals("of") && "Stream".equals(nameOrNull(select.getExpression())));
  }

  private static @Nullable String nameOrNull(ExpressionTree tree) {
    @Nullable Name name = simpleNameOf(tree);
    return name == null ? null : name.toString();
  }

  /** Whether the expression at {@code path}, past parentheses, is an argument that hands it on. */
  private static boolean isHandedOn(TreePath path) {
    TreePath at = path;
    TreePath parentPath = at.getParentPath();
    while (parentPath != null && parentPath.getLeaf() instanceof ParenthesizedTree) {
      at = parentPath;
      parentPath = at.getParentPath();
    }
    if (parentPath == null) {
      return false;
    }
    Tree parent = parentPath.getLeaf();
    if (parent instanceof NewClassTree creation) {
      return creation.getArguments().contains(at.getLeaf());
    }
    return parent instanceof MethodInvocationTree call && call.getArguments().contains(at.getLeaf())
        && !isOneOfNullable(methodName(call), SSHD_VALUES_READS);
  }

  /**
   * A Tink, SSHD, JDK {@code NamedParameterSpec} or JOSE constant written without its owner, because it
   * is statically imported ({@code ECDSA_P256}, {@code curve25519}, {@code X25519}, {@code ES256}). An
   * identifier is resolved first: that is a lookup of the symbol javac already attached, and most
   * identifiers stop at it (a local, a method, a type). Only a field whose owner is
   * {@code NamedParameterSpec} itself, or one of Tink's or SSHD's constant types by simple name and
   * package, or has a JOSE type's simple name (as the qualified form is matched, so a project type of
   * that name can match; its own uses and case labels are not reported) goes on.
   */
  private static Optional<Request> matchBareConstant(TreePath path, IdentifierTree identifier,
      RuleContext ctx) {
    @Nullable Element element = ctx.trees().getElement(path);
    if (element == null
        || element.getKind() != ElementKind.FIELD && element.getKind() != ElementKind.ENUM_CONSTANT
        || !(element.getEnclosingElement() instanceof TypeElement owner)) {
      return Optional.empty();
    }
    Name ownerName = owner.getSimpleName();
    Name field = identifier.getName();
    if (owner.getQualifiedName().contentEquals(NAMED_PARAMETER_SPEC)) {
      return namedSpecConstant(identifier, field.toString());
    }
    if (isOneOf(ownerName, JOSE_TYPES)) {
      // Matched by simple name, so a project's own type of that name is possible: its own uses and
      // a case label (which compares, never chooses) are not the client choosing an algorithm.
      return isCaseLabel(path) || withinType(path, owner, ctx) ? Optional.empty()
          : joseConstant(identifier, field.toString());
    }
    Optional<Request> curve = tinkCurveParams(path, identifier, ownerName, field, ctx);
    if (curve.isPresent()) {
      return curve;
    }
    Optional<Request> tink = tinkConstant(path, identifier, ownerName, field, ctx);
    return tink.isPresent() ? tink : sshdConstant(path, identifier, ownerName, field, ctx);
  }

  /**
   * {@code EllipticCurvesUtil.NIST_P256_PARAMS} (and {@code P384}, {@code P521}): the
   * {@code ECParameterSpec} constants of Tink's {@code internal.EllipticCurvesUtil} (1.24.0, read with
   * javap), which {@code EllipticCurves.getNistP256Params()} returns, so they describe an EC key the
   * same way. Resolved to the field, so that only Tink's own class matches; compared ({@code ==},
   * {@code equals}, {@code isSameEcParameterSpec}), a spec already chosen is only tested.
   */
  private static Optional<Request> tinkCurveParams(TreePath path, Tree site, Name owner, Name field,
      RuleContext ctx) {
    if (!owner.contentEquals("EllipticCurvesUtil") || !isOneOf(field, TINK_CURVE_PARAMS)
        || !(ctx.trees().getElement(path) instanceof VariableElement variable
            && variable.getEnclosingElement() instanceof TypeElement type && inTink(type))
        || comparesSpec(path)) {
      return Optional.empty();
    }
    return PqcCatalog.classify(RequestType.ALGORITHM_PARAMETERS, "EC")
        .map(found -> new Request(site, RequestType.PARAMETER_SPEC, List.of(new Named("EC", found))));
  }

  /**
   * Whether the curve parameters at {@code path} are compared rather than used: {@code ==},
   * {@code equals}, {@code contains} or Tink's spec comparisons, also through the spec's curve
   * ({@code s.getCurve().equals(NIST_P256_PARAMS.getCurve())}).
   */
  private static boolean comparesSpec(TreePath path) {
    TreePath at = path;
    // Past a getter of the spec to the value it yields: NIST_P256_PARAMS.getCurve().
    while (true) {
      @Nullable TreePath select = at.getParentPath();
      @Nullable TreePath call = select == null ? null : select.getParentPath();
      if (select == null || call == null || !(select.getLeaf() instanceof MemberSelectTree member)
          || !isOneOf(member.getIdentifier(), SPEC_GETTERS) || !(call.getLeaf() instanceof MethodInvocationTree)) {
        return isRead(at, SPEC_RECEIVER_COMPARISONS, SPEC_COMPARISONS);
      }
      at = call;
    }
  }

  /** Whether {@code path} is the name an import declaration imports. */
  private static boolean inImport(TreePath path) {
    TreePath parent = path.getParentPath();
    return parent != null && parent.getLeaf() instanceof ImportTree;
  }

  /** Whether {@code path} is a {@code case} label, which compares a constant rather than choosing it. */
  private static boolean isCaseLabel(TreePath path) {
    TreePath parent = path.getParentPath();
    return parent != null
        && (parent.getLeaf() instanceof ConstantCaseLabelTree || parent.getLeaf() instanceof CaseTree);
  }

  /** Whether {@code path} lies in {@code owner} or a type that extends or implements it. */
  private static boolean withinType(TreePath path, TypeElement owner, RuleContext ctx) {
    var ownerType = ctx.types().erasure(owner.asType());
    for (TreePath at = path; at != null; at = at.getParentPath()) {
      if (at.getLeaf() instanceof ClassTree && ctx.trees().getElement(at) instanceof TypeElement type
          && ctx.types().isSubtype(ctx.types().erasure(type.asType()), ownerType)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the constant at {@code path} is compared, tested, dropped or read rather than chosen:
   * {@code f == BuiltinDHFactories.dhg1}, {@code case BuiltinDHFactories.dhg1 ->},
   * {@code kex.remove(BuiltinDHFactories.dhg1)}, {@code BuiltinDHFactories.dhg1.getName()}.
   */
  private static boolean readsConstant(TreePath path) {
    return isRead(path, SSHD_QUERIES, SSHD_REMOVALS);
  }

  /**
   * Whether the expression at {@code path}, past any parentheses, is compared ({@code ==}, {@code !=},
   * a {@code case} label), the receiver of one of {@code receiverMethods}, or an argument of one of
   * {@code argumentMethods}: a value tested or read rather than chosen.
   */
  private static boolean isRead(TreePath path, List<String> receiverMethods, List<String> argumentMethods) {
    TreePath at = path;
    TreePath parentPath = at.getParentPath();
    while (parentPath != null && parentPath.getLeaf() instanceof ParenthesizedTree) {
      at = parentPath;
      parentPath = at.getParentPath();
    }
    if (parentPath == null) {
      return false;
    }
    Tree parent = parentPath.getLeaf();
    if (parent.getKind() == Tree.Kind.EQUAL_TO || parent.getKind() == Tree.Kind.NOT_EQUAL_TO
        || parent instanceof ConstantCaseLabelTree || parent instanceof CaseTree) {
      return true;
    }
    if (parent instanceof MemberSelectTree receiver) {
      return isOneOf(receiver.getIdentifier(), receiverMethods);
    }
    return parent instanceof MethodInvocationTree call && call.getArguments().contains(at.getLeaf())
        && isOneOfNullable(methodName(call), argumentMethods);
  }

  private static @Nullable Name methodName(MethodInvocationTree call) {
    if (call.getMethodSelect() instanceof MemberSelectTree select) {
      return select.getIdentifier();
    }
    return call.getMethodSelect() instanceof IdentifierTree plain ? plain.getName() : null;
  }

  /**
   * The requests of {@code type} in the argument list or array initializer that holds the site at
   * {@code path}, in written order and including the site's own; empty when the site is in
   * neither. An ordered algorithm list such as SSH key exchange is usually written this way:
   * {@code Arrays.asList(BuiltinDHFactories.mlkem768x25519, BuiltinDHFactories.curve25519)}. Only
   * calls that keep the written order count: {@code Arrays.asList}, {@code List.of},
   * {@code Stream.of}, {@code ImmutableList.of}; {@code EnumSet.of} iterates by ordinal.
   */
  static List<Request> listedWith(TreePath path, RuleContext ctx, RequestType type) {
    TreePath parent = path.getParentPath();
    if (parent == null) {
      return List.of();
    }
    List<? extends ExpressionTree> elements;
    if (parent.getLeaf() instanceof MethodInvocationTree call && isOrderedListFactory(call)) {
      elements = call.getArguments();
    } else if (parent.getLeaf() instanceof NewArrayTree array && array.getInitializers() != null) {
      elements = array.getInitializers();
    } else {
      Optional<List<TreePath>> added = addedInOrder(path, ctx);
      if (added.isEmpty()) {
        return List.of();
      }
      List<Request> listed = new ArrayList<>();
      for (TreePath element : added.get()) {
        match(element, ctx).filter(request -> request.type() == type).ifPresent(listed::add);
      }
      return listed.size() == added.get().size() ? listed : List.of();
    }
    if (!elements.contains(path.getLeaf())) {
      return List.of();
    }
    List<Request> listed = new ArrayList<>();
    for (ExpressionTree element : elements) {
      match(new TreePath(parent, element), ctx)
          .filter(request -> request.type() == type)
          .ifPresent(listed::add);
    }
    return listed;
  }

  /**
   * The entries of a local list built with {@code kex.add(C)} or {@code kex.add(DH2KEX.apply(C))},
   * in source order, when {@code path} is one of them (#150); empty unless every entry is in view:
   * the list is a local started empty ({@code new ArrayList<>()}, or with a capacity), and every
   * other use passes it to a setter. An {@code addAll}, an insert at an index, a use as anything
   * else, or a declaration outside the method could put another entry first.
   */
  private static Optional<List<TreePath>> addedInOrder(TreePath path, RuleContext ctx) {
    @Nullable TreePath addCall = path.getParentPath();
    if (addCall != null && addCall.getLeaf() instanceof MethodInvocationTree wrapper
        && !isSingleAdd(wrapper) && wrapper.getArguments().size() == 1
        && wrapper.getArguments().get(0).equals(path.getLeaf())) {
      addCall = addCall.getParentPath();
    }
    if (addCall == null || !(addCall.getLeaf() instanceof MethodInvocationTree add) || !isSingleAdd(add)
        || !(add.getMethodSelect() instanceof MemberSelectTree select)
        || !(select.getExpression() instanceof IdentifierTree)
        || !(ctx.trees().getElement(new TreePath(new TreePath(addCall, select), select.getExpression()))
            instanceof VariableElement list)
        || list.getKind() != ElementKind.LOCAL_VARIABLE) {
      return Optional.empty();
    }
    TreePath method = addCall;
    while (method != null && !(method.getLeaf() instanceof MethodTree)) {
      method = method.getParentPath();
    }
    if (method == null) {
      return Optional.empty();
    }
    List<TreePath> entries = new ArrayList<>();
    boolean[] inView = {true, false};
    new TreePathScanner<Void, Void>() {
      @Override
      public Void visitVariable(VariableTree node, Void unused) {
        if (list.equals(ctx.trees().getElement(getCurrentPath()))) {
          inView[1] = node.getInitializer() instanceof NewClassTree created
              && (created.getArguments().isEmpty() || created.getArguments().size() == 1
                  && created.getArguments().get(0) instanceof LiteralTree);
        }
        return super.visitVariable(node, unused);
      }

      @Override
      public Void visitIdentifier(IdentifierTree node, Void unused) {
        TreePath use = getCurrentPath();
        if (inView[0] && list.equals(ctx.trees().getElement(use))) {
          inView[0] = listUse(use, entries);
        }
        return super.visitIdentifier(node, unused);
      }
    }.scan(method, null);
    return inView[0] && inView[1] ? Optional.of(entries) : Optional.empty();
  }

  /**
   * One use of an {@code add()}-built list: {@code list.add(entry)}, whose entry (or the single
   * argument of the call wrapping it) is collected; or an argument of a {@code set...} call.
   */
  private static boolean listUse(TreePath use, List<TreePath> entries) {
    TreePath parent = use.getParentPath();
    if (parent.getLeaf() instanceof MemberSelectTree member
        && parent.getParentPath().getLeaf() instanceof MethodInvocationTree call
        && call.getMethodSelect().equals(member) && isSingleAdd(call)) {
      TreePath entry = new TreePath(parent.getParentPath(), call.getArguments().get(0));
      if (entry.getLeaf() instanceof MethodInvocationTree wrapper && wrapper.getArguments().size() == 1) {
        entry = new TreePath(entry, wrapper.getArguments().get(0));
      }
      entries.add(entry);
      return true;
    }
    if (!(parent.getLeaf() instanceof MethodInvocationTree call) || !call.getArguments().contains(use.getLeaf())) {
      return false;
    }
    @Nullable Name name = methodName(call);
    return name != null && name.toString().startsWith("set");
  }

  private static boolean isSingleAdd(MethodInvocationTree call) {
    return call.getArguments().size() == 1 && call.getMethodSelect() instanceof MemberSelectTree select
        && select.getIdentifier().contentEquals("add");
  }

  /** The tree of the first entry with a vulnerable name; the list is non-empty and has one. */
  static Tree firstVulnerable(List<Request> listed) {
    return listed.stream()
        .filter(entry -> !entry.vulnerable().isEmpty())
        .findFirst()
        .orElseThrow()
        .tree();
  }

  private static boolean isOrderedListFactory(MethodInvocationTree call) {
    return call.getMethodSelect() instanceof MemberSelectTree select
        && isOneOf(select.getIdentifier(), ORDERED_LIST_FACTORIES)
        && isOneOfNullable(simpleNameOf(select.getExpression()), ORDERED_LIST_OWNERS);
  }

  /**
   * {@code new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, hash)},
   * {@code new BcPGPKeyPair(PublicKeyAlgorithmTags.X25519, pair, date)}: the first argument that is
   * a Bouncy Castle algorithm id. An id read at run time ({@code key.getAlgorithm()}) is not followed.
   */
  private static Optional<Request> matchOpenPgpCreation(TreePath path, NewClassTree creation,
      boolean signer, String bcPackage, RuleContext ctx) {
    @Nullable Element constructor = ctx.trees().getElement(path);
    if (constructor == null || !(constructor.getEnclosingElement() instanceof TypeElement type)
        || !type.getQualifiedName().toString().startsWith(bcPackage)) {
      return Optional.empty();
    }
    return openPgpId(path, creation, creation.getArguments(), signer, ctx);
  }

  /**
   * {@code converter.getPGPPublicKey(PublicKeyAlgorithmTags.ECDH, key, date)} (or with the key version
   * first), which wraps a key as the JcaPGPKeyPair constructor does, and
   * {@code implementation.pgpContentSignerBuilder(PublicKeyAlgorithmTags.ECDSA, hash)}, a signer
   * builder: Bouncy Castle OpenPGP methods that take an algorithm id, matched like the constructors.
   */
  /**
   * {@code generator.withPrimaryKey()}, {@code key.addEncryptionSubkey()}: a key builder method without
   * a callback generates the algorithm its default callback names (see {@link #PGP_DEFAULT_KEYS}). The
   * owner must be the declaring Bouncy Castle class, so a same-named method elsewhere is no site.
   */
  private static Optional<Request> matchOpenPgpDefault(TreePath path, MethodInvocationTree call,
      ExpressionTree select, RuleContext ctx) {
    if (!call.getArguments().isEmpty()
        || !(ctx.trees().getElement(new TreePath(path, select)) instanceof ExecutableElement method)
        || !(method.getEnclosingElement() instanceof TypeElement owner)
        || !owner.getQualifiedName().toString().startsWith(BC_OPENPGP_PACKAGE)) {
      return Optional.empty();
    }
    @Nullable String algorithm = PGP_DEFAULT_KEYS.get(owner.getSimpleName() + "." + method.getSimpleName());
    if (algorithm == null) {
      return Optional.empty();
    }
    return PqcCatalog.classify(RequestType.OPENPGP, algorithm)
        .map(found -> new Request(call, RequestType.OPENPGP, List.of(new Named(algorithm, found))));
  }

  private static Optional<Request> matchOpenPgpIdCall(TreePath path, MethodInvocationTree call,
      ExpressionTree select, RuleContext ctx) {
    Name method = selectedName(select);
    boolean verifier = method.contentEquals("get") && call.getArguments().size() == 2;
    boolean signer = verifier || method.contentEquals("pgpContentSignerBuilder");
    if (!signer && !method.contentEquals("getPGPPublicKey") || call.getArguments().isEmpty()) {
      return Optional.empty();
    }
    @Nullable Element element = ctx.trees().getElement(new TreePath(path, select));
    return element != null && element.getEnclosingElement() instanceof TypeElement owner
            && owner.getQualifiedName().toString().startsWith(BC_OPENPGP_PACKAGE)
            && (!verifier || owner.getSimpleName().toString().endsWith(PGP_VERIFIER_PROVIDER))
            && (signer || owner.getSimpleName().toString().endsWith(PGP_KEY_CONVERTER))
        ? openPgpId(path, call, call.getArguments(), signer, ctx)
        : Optional.empty();
  }

  /**
   * The first PublicKeyAlgorithmTags id among {@code arguments}, classified for the site: any
   * argument, since a version may come first. A signer signs, so a dual-use id there is a signature.
   */
  private static Optional<Request> openPgpId(TreePath path, Tree site, List<? extends ExpressionTree> arguments,
      boolean signer, RuleContext ctx) {
    for (ExpressionTree argument : arguments) {
      @Nullable TreePath idPath = pgpIdPath(new TreePath(path, argument), ctx);
      if (idPath == null) {
        continue;
      }
      String id = fieldName(idPath.getLeaf());
      if (PqcCatalog.classify(RequestType.OPENPGP, id).isPresent() && isPgpAlgorithmId(idPath, ctx)) {
        return openPgpId(site, id, signer);
      }
    }
    @Nullable String literal = pgpLiteralId(path, arguments, signer, ctx);
    return literal == null ? Optional.empty() : openPgpId(site, literal, signer);
  }

  /** An OpenPGP id the site names by its tag name, classified as {@link #openPgpId} does a field. */
  private static Optional<Request> openPgpId(Tree site, String id, boolean signer) {
    Optional<Classification> classification = PqcCatalog.classify(RequestType.OPENPGP, id);
    if (classification.isEmpty()) {
      return Optional.empty();
    }
    Classification verdict = classification.get();
    if (signer && verdict instanceof Vulnerable v) {
      // A signer signs: a dual-use id is a signature here, an encryption-only id a mistake that
      // fails at run time, not this rule's business.
      if (v.role() == Role.KEY_ESTABLISHMENT) {
        return Optional.empty();
      }
      verdict = new Vulnerable(v.family(), Role.SIGNATURE, v.canonicalName());
    }
    return Optional.of(new Request(site, RequestType.OPENPGP, List.of(new Named(id, verdict))));
  }

  /**
   * The tag name of an integer constant (see {@link #intConstant}) in the algorithm position: the first
   * argument of a signer builder ({@code (keyAlgorithm, hashAlgorithm)}), otherwise the last of the leading
   * int arguments, since the key pair constructors and converters take an optional key version first (1.87,
   * javap).
   */
  private static @Nullable String pgpLiteralId(TreePath path, List<? extends ExpressionTree> arguments,
      boolean signer, RuleContext ctx) {
    int position = -1;
    for (int i = 0; i < arguments.size() && (position < 0 || !signer); i++) {
      if (ctx.trees().getTypeMirror(new TreePath(path, arguments.get(i))).getKind() != TypeKind.INT) {
        break;
      }
      position = i;
    }
    @Nullable Integer value = position < 0
        ? null
        : intConstant(new TreePath(path, arguments.get(position)), ctx);
    return value == null ? null : PGP_ALGORITHM_IDS.get(value);
  }

  /**
   * An int the expression always holds: a literal, a compile-time constant variable (a project's
   * {@code static final int}, a {@code final} local), or an effectively final local initialised with
   * a literal. Null for anything read at run time.
   */
  private static @Nullable Integer intConstant(TreePath expression, RuleContext ctx) {
    return intConstant(expression, ctx, 0);
  }

  /** Follows effectively final locals and unchanged fields (#150) up to {@code MAX_LOCAL_DEPTH} deep. */
  private static @Nullable Integer intConstant(TreePath expression, RuleContext ctx, int depth) {
    if (expression.getLeaf() instanceof LiteralTree literal) {
      return literal.getValue() instanceof Integer value ? value : null;
    }
    if (!(ctx.trees().getElement(expression) instanceof VariableElement variable)) {
      return null;
    }
    if (variable.getConstantValue() instanceof Integer value) {
      return value;
    }
    if (depth >= MAX_LOCAL_DEPTH) {
      return null;
    }
    @Nullable TreePath initializer = switch (variable.getKind()) {
      case LOCAL_VARIABLE -> expression.getLeaf() instanceof IdentifierTree
          ? effectivelyFinalInitializer(expression, variable, ctx)
          : null;
      case FIELD -> unchangedFieldInitializer(variable, ctx);
      default -> null;
    };
    return initializer == null ? null : intConstant(initializer, ctx, depth + 1);
  }

  /**
   * Where an OpenPGP algorithm id argument names its field: the argument itself when it is a field
   * access, qualified or bare (statically imported, or inherited from PublicKeyAlgorithmTags), or
   * the initializer of the effectively final local it reads ({@code int algorithm =
   * PublicKeyAlgorithmTags.ECDH}). Null for anything else, a literal or a method call included.
   */
  private static @Nullable TreePath pgpIdPath(TreePath argument, RuleContext ctx) {
    return pgpIdPath(argument, ctx, 0);
  }

  /**
   * Follows an effectively final local to its initializer, also through further locals, and a
   * field that is not itself an algorithm id to its initializer when nothing can change it: final,
   * or private and assigned nowhere in the compilation unit (#150).
   */
  private static @Nullable TreePath pgpIdPath(TreePath argument, RuleContext ctx, int depth) {
    Tree leaf = argument.getLeaf();
    if (!(leaf instanceof MemberSelectTree) && !(leaf instanceof IdentifierTree)) {
      return null;
    }
    @Nullable Element element = ctx.trees().getElement(argument);
    if (element instanceof VariableElement local && local.getKind() == ElementKind.LOCAL_VARIABLE) {
      @Nullable TreePath initializer = depth < MAX_LOCAL_DEPTH && leaf instanceof IdentifierTree
          ? effectivelyFinalInitializer(argument, local, ctx)
          : null;
      return initializer == null ? null : pgpIdPath(initializer, ctx, depth + 1);
    }
    if (element instanceof VariableElement field && field.getKind() == ElementKind.FIELD
        && depth < MAX_LOCAL_DEPTH && !isPgpAlgorithmId(argument, ctx)) {
      @Nullable TreePath initializer = unchangedFieldInitializer(field, ctx);
      if (initializer != null) {
        return pgpIdPath(initializer, ctx, depth + 1);
      }
    }
    return leaf instanceof MemberSelectTree || element != null && element.getKind() == ElementKind.FIELD
        ? argument
        : null;
  }

  /**
   * The initializer of a field declared in this compilation unit that nothing can change: final, or
   * private and never assigned, incremented or compound-assigned in the unit (only the unit can
   * reach a private field). Null otherwise.
   */
  private static @Nullable TreePath unchangedFieldInitializer(VariableElement field, RuleContext ctx) {
    boolean isFinal = field.getModifiers().contains(Modifier.FINAL);
    if (!isFinal && !field.getModifiers().contains(Modifier.PRIVATE)) {
      return null;
    }
    @Nullable TreePath declaration = ctx.trees().getPath(field);
    if (declaration == null || !declaration.getCompilationUnit().equals(ctx.unit())
        || !(declaration.getLeaf() instanceof VariableTree variable) || variable.getInitializer() == null) {
      return null;
    }
    if (!isFinal) {
      AtomicBoolean assigned = new AtomicBoolean();
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitAssignment(AssignmentTree node, Void unused) {
          target(node.getVariable());
          return super.visitAssignment(node, unused);
        }

        @Override
        public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) {
          target(node.getVariable());
          return super.visitCompoundAssignment(node, unused);
        }

        @Override
        public Void visitUnary(UnaryTree node, Void unused) {
          Tree.Kind kind = node.getKind();
          if (kind == Tree.Kind.POSTFIX_INCREMENT || kind == Tree.Kind.PREFIX_INCREMENT
              || kind == Tree.Kind.POSTFIX_DECREMENT || kind == Tree.Kind.PREFIX_DECREMENT) {
            target(node.getExpression());
          }
          return super.visitUnary(node, unused);
        }

        private void target(ExpressionTree target) {
          if (field.equals(ctx.trees().getElement(new TreePath(getCurrentPath(), target)))) {
            assigned.set(true);
          }
        }
      }.scan(new TreePath(declaration.getCompilationUnit()), null);
      if (assigned.get()) {
        return null;
      }
    }
    return new TreePath(declaration, variable.getInitializer());
  }

  /** The field name a qualified or bare field access is written with. */
  private static String fieldName(Tree access) {
    return access instanceof MemberSelectTree select
        ? select.getIdentifier().toString()
        : ((IdentifierTree) access).getName().toString();
  }

  private static boolean isPgpAlgorithmId(TreePath path, RuleContext ctx) {
    return ctx.trees().getElement(path) instanceof VariableElement field
        && field.getEnclosingElement() instanceof TypeElement tags
        && tags.getSimpleName().contentEquals(PGP_ALGORITHM_TAGS)
        && tags.getQualifiedName().toString().startsWith(BC_PACKAGE);
  }

  /**
   * {@code generator.generateX25519KeyPair()}, {@code keyGenerator.classicKey("alice")}: methods of
   * PGPKeyPairGenerator and OpenPGPKeyGenerator name the algorithm they generate. Only names ending
   * in {@code Key} or {@code KeyPair} are looked up in the catalog, and only a catalogued name is
   * resolved.
   */
  private static Optional<Request> matchOpenPgpCall(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    String name = select.getIdentifier().toString();
    if (!name.endsWith("Key") && !name.endsWith("KeyPair")) {
      return Optional.empty();
    }
    Optional<Classification> classification = PqcCatalog.classify(RequestType.OPENPGP, name);
    if (classification.isEmpty()) {
      return Optional.empty();
    }
    @Nullable Element element = ctx.trees().getElement(new TreePath(path, select));
    return element != null && element.getEnclosingElement() instanceof TypeElement owner
            && owner.getQualifiedName().toString().startsWith(BC_OPENPGP_PACKAGE)
        ? Optional.of(new Request(call, RequestType.OPENPGP, List.of(new Named(name, classification.get()))))
        : Optional.empty();
  }

  /**
   * {@code EcdsaParams.newBuilder().setCurve(EllipticCurveType.NIST_P256)} or
   * {@code EciesHkdfKemParams.newBuilder().setCurveType(EllipticCurveType.CURVE25519)}: a Tink proto
   * curve, whose role the message it is set on gives. The argument must resolve to the constant of
   * Tink's own EllipticCurveType; a variable or the int {@code setCurveValue} is not guessed at.
   */
  private static Optional<Request> matchTinkProtoCurve(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    if (call.getArguments().size() != 1
        || !(ctx.trees().getElement(new TreePath(path, select)) instanceof ExecutableElement method)
        || !(method.getEnclosingElement() instanceof TypeElement builder)
        || !builder.getSimpleName().contentEquals("Builder")
        || !(builder.getEnclosingElement() instanceof TypeElement message)
        || !message.getQualifiedName().toString().startsWith(TINK_PROTO_PACKAGE)) {
      return Optional.empty();
    }
    @Nullable RequestType type = TINK_PROTO_CURVE_SETTERS.get(message.getSimpleName() + "." + method.getSimpleName());
    ExpressionTree argument = call.getArguments().get(0);
    if (type == null
        || !(ctx.trees().getElement(new TreePath(path, argument)) instanceof VariableElement curve)
        || curve.getKind() != ElementKind.ENUM_CONSTANT
        || !(curve.getEnclosingElement() instanceof TypeElement curveType)
        || !curveType.getSimpleName().contentEquals("EllipticCurveType")
        || !curveType.getQualifiedName().toString().startsWith(TINK_PROTO_PACKAGE)) {
      return Optional.empty();
    }
    String constant = curve.getSimpleName().toString();
    @Nullable String name = (type == RequestType.TINK_SIGNATURE ? TINK_PROTO_ECDSA_CURVES : TINK_PROTO_ECIES_CURVES)
        .get(constant);
    return name == null ? Optional.empty() : PqcCatalog.classify(type, name)
        .map(found -> new Request(call, type, List.of(new Named("EllipticCurveType." + constant, found))));
  }

  /**
   * {@code KeyType.ECDSA(curve)}, {@code templates.modernKeyRing("alice")}: a PGPainless key factory,
   * owned by PGPainless's KeyType (or the Kotlin Companion that mirrors it) or KeyRingTemplates. The
   * site keeps PGPainless's spelling; the catalog sees the OpenPGP name it generates.
   */
  private static Optional<Request> matchPgpainlessCall(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    if (!(ctx.trees().getElement(new TreePath(path, select)) instanceof ExecutableElement method)
        || !(method.getEnclosingElement() instanceof TypeElement owner)
        || !owner.getQualifiedName().toString().startsWith(PGPAINLESS_PACKAGE)) {
      return Optional.empty();
    }
    TypeElement declaring = owner.getSimpleName().contentEquals("Companion")
        && owner.getEnclosingElement() instanceof TypeElement outer ? outer : owner;
    String site = declaring.getSimpleName() + "." + method.getSimpleName();
    @Nullable String generated = PGPAINLESS_KEYS.get(site);
    if (generated == null) {
      return Optional.empty();
    }
    return PqcCatalog.classify(RequestType.OPENPGP, generated)
        .map(found -> new Request(call, RequestType.OPENPGP, List.of(new Named(PGPAINLESS + site, found))));
  }

  /**
   * {@code session.setConfig("kex", "curve25519-sha256,ecdh-sha2-nistp256")}, and the same key put
   * into the Properties handed to it: the classified names of a constant list, in written order. The
   * signature settings ("server_host_key", "PubkeyAcceptedAlgorithms", "PubkeyAcceptedKeyTypes",
   * "ca_signature_algorithms") are read the same way. A list built at run time
   * ({@code getConfig("kex") + ",..."}) is not followed.
   */
  private static Optional<Request> matchKexSetting(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    if (!isOneOf(select.getIdentifier(), KEX_SETTERS) || call.getArguments().size() != 2) {
      return Optional.empty();
    }
    @Nullable String setting = settingKey(new TreePath(path, call.getArguments().get(0)), ctx);
    if (setting == null
        || !KEX_SETTING.equals(setting) && !JSCH_SIGNATURE_SETTINGS.contains(setting)) {
      return Optional.empty();
    }
    @Nullable String value = constantString(new TreePath(path, call.getArguments().get(1)), ctx);
    @Nullable Element method = ctx.trees().getElement(new TreePath(path, select));
    if (value == null || method == null || !(method.getEnclosingElement() instanceof TypeElement owner)) {
      return Optional.empty();
    }
    String ownerName = owner.getQualifiedName().toString();
    if (!ownerName.startsWith(JSCH_PACKAGE) && !SETTING_MAPS.contains(ownerName)) {
      return Optional.empty();
    }
    return KEX_SETTING.equals(setting) ? kexList(call, value) : signatureList(call, value);
  }

  /**
   * The key of a setting call when written as a literal or a constant field: a literal costs nothing
   * to read, and a key held in a local is not followed.
   */
  private static @Nullable String settingKey(TreePath key, RuleContext ctx) {
    Tree leaf = key.getLeaf();
    if (leaf instanceof LiteralTree literal) {
      return literal.getValue() instanceof String text ? text : null;
    }
    return (leaf instanceof IdentifierTree || leaf instanceof MemberSelectTree)
        && ctx.trees().getElement(key) instanceof VariableElement field
        && field.getConstantValue() instanceof String text ? text : null;
  }

  /**
   * A JSch signature algorithm list in written order. JSch 2.28.9 splits it on ',' without trimming
   * and compares each entry exactly, so an entry with spaces around it, or an empty one, names nothing
   * it negotiates and is skipped. An entry the catalog does not know may be a signature the project
   * registered ({@code JSch.setConfig(name, class)}), so it leaves the whole list alone.
   */
  private static Optional<Request> signatureList(Tree site, String value) {
    List<Named> names = new ArrayList<>();
    for (String name : value.split(",", -1)) {
      if (name.isEmpty() || !name.equals(name.strip())) {
        continue;
      }
      Optional<Classification> classification = PqcCatalog.classify(RequestType.SSH_SIGNATURE_LIST, name);
      if (classification.isEmpty()) {
        return Optional.empty();
      }
      names.add(new Named(name, classification.get()));
    }
    return names.isEmpty()
        ? Optional.empty()
        : Optional.of(new Request(site, RequestType.SSH_SIGNATURE_LIST, names));
  }

  /**
   * A JSch kex list or an SSHD parsed list in written order. An entry the catalog does not know, other
   * than the extension markers, may be a key exchange registered by the project
   * (JSch.setConfig(name, class), BuiltinDHFactories.registerExtension), perhaps a post-quantum one,
   * so the whole list is left alone.
   */
  private static Optional<Request> kexList(Tree site, String value) {
    return kexList(site, PqcCatalog.splitList(value), RequestType.SSH_KEX_LIST);
  }

  /** The list's names classified by {@code section}: SSH_KEX_LIST for JSch, SSH_KEX for SSHD's names. */
  private static Optional<Request> kexList(Tree site, List<String> entries, RequestType section) {
    List<Named> names = new ArrayList<>();
    for (String name : entries) {
      Optional<Classification> classification = PqcCatalog.classify(section, name);
      if (classification.isPresent()) {
        names.add(new Named(name, classification.get()));
      } else if (!KEX_MARKERS.contains(name)) {
        return Optional.empty();
      }
    }
    return names.isEmpty() ? Optional.empty() : Optional.of(new Request(site, RequestType.SSH_KEX_LIST, names));
  }

  /**
   * {@code BuiltinDHFactories.parseDHFactoriesList("curve25519-sha256,ecdh-sha2-nistp256")}, the
   * names as separate constant arguments, or the same string given to
   * {@code SshConfigFileReader.configureKeyExchanges(manager, "...", ...)}: an SSHD key exchange list
   * in written order, judged like a JSch "kex" list. SSHD splits on ',' without trimming and resolves
   * each entry ignoring case, so an entry with spaces around it, or an empty one, names no factory: it
   * is skipped here too (configureKeyExchanges with lenient false throws on it instead). An unknown
   * name may be an extension the project registered, so it leaves the list alone.
   */
  private static Optional<Request> matchSshdKexList(TreePath path, MethodInvocationTree call,
      ExpressionTree select, RuleContext ctx) {
    Name method = selectedName(select);
    List<? extends ExpressionTree> arguments = call.getArguments();
    String owner;
    List<String> entries = new ArrayList<>();
    if (method.contentEquals(SSHD_PARSE_LIST) && !arguments.isEmpty()) {
      owner = SSHD_KEX_OWNER;
      for (ExpressionTree argument : arguments) {
        @Nullable String value = constantString(new TreePath(path, argument), ctx);
        if (value == null) {
          Optional<List<String>> listed = soleConstantList(path, arguments, ctx);
          if (listed.isEmpty()) {
            return Optional.empty();
          }
          entries.addAll(listed.get());
          break;
        }
        if (arguments.size() == 1) {
          entries.addAll(Arrays.asList(value.split(",", -1)));
        } else {
          entries.add(value);
        }
      }
    } else if (method.contentEquals(SSHD_UPDATE_PROPERTY) && arguments.size() == 3
        && SSHD_KEX_PROPERTY.equals(constantString(new TreePath(path, arguments.get(1)), ctx))) {
      // updateProperty(resolver or map, "KexAlgorithms", "..."): getKexFactories(resolver) reads the
      // property and parses it with parseDHFactoriesList(String), for configureKeyExchanges.
      owner = SSHD_PROPERTY_UTILS;
      @Nullable String value = constantString(new TreePath(path, arguments.get(2)), ctx);
      if (value == null) {
        return Optional.empty();
      }
      entries.addAll(Arrays.asList(value.split(",", -1)));
    } else if (method.contentEquals(SSHD_CONFIGURE_KEX) && arguments.size() == 5) {
      // configureKeyExchanges(manager, "...", lenient, transformer, ignoreUnsupported) parses its
      // second argument with parseDHFactoriesList(String); the PropertyResolver overload has no constant.
      owner = SSHD_CONFIG_READER;
      @Nullable String value = constantString(new TreePath(path, arguments.get(1)), ctx);
      if (value == null) {
        return Optional.empty();
      }
      entries.addAll(Arrays.asList(value.split(",", -1)));
    } else {
      return Optional.empty();
    }
    entries.removeIf(entry -> entry.isEmpty() || !entry.equals(entry.strip()));
    @Nullable Element element = ctx.trees().getElement(new TreePath(path, select));
    return element != null && element.getEnclosingElement() instanceof TypeElement type
            && type.getSimpleName().contentEquals(owner)
            && type.getQualifiedName().toString().startsWith(SSHD_PACKAGE)
        ? kexList(call, entries, RequestType.SSH_KEX)
        : Optional.empty();
  }

  /**
   * The elements of a call's only argument when it is {@code List.of(...)}, {@code Arrays.asList(...)} or
   * an array initializer ({@code new String[] {...}}) of constants, in order: the Collection and
   * {@code String...} overloads of SSHD's list methods, which resolve each element as one name without
   * splitting it on ','. Empty for anything else, a non-constant element included.
   */
  private static Optional<List<String>> soleConstantList(TreePath path,
      List<? extends ExpressionTree> arguments, RuleContext ctx) {
    if (arguments.size() != 1) {
      return Optional.empty();
    }
    ExpressionTree argument = arguments.get(0);
    TreePath argumentPath = new TreePath(path, argument);
    List<? extends ExpressionTree> elements;
    if (argument instanceof NewArrayTree array && array.getInitializers() != null) {
      elements = array.getInitializers();
    } else if (argument instanceof MethodInvocationTree factory) {
      @Nullable Element method = ctx.trees().getElement(argumentPath);
      if (method == null || !(method.getEnclosingElement() instanceof TypeElement owner)
          || !(owner.getQualifiedName().contentEquals("java.util.List") && method.getSimpleName().contentEquals("of")
              || owner.getQualifiedName().contentEquals("java.util.Arrays")
                  && method.getSimpleName().contentEquals("asList"))) {
        return Optional.empty();
      }
      elements = factory.getArguments();
    } else {
      return Optional.empty();
    }
    List<String> values = new ArrayList<>();
    for (ExpressionTree element : elements) {
      @Nullable String value = constantString(new TreePath(argumentPath, element), ctx);
      if (value == null) {
        return Optional.empty();
      }
      values.add(value);
    }
    return Optional.of(values);
  }

  /**
   * {@code BuiltinSignatures.parseSignatureList("ssh-ed25519,rsa-sha2-512")}, the names as separate
   * constant arguments, or the same string given to
   * {@code SshConfigFileReader.configureSignatures(manager, "...", lenient, ignoreUnsupported)} or a
   * manager's {@code setSignatureFactoriesNameList("...")} (names as arguments:
   * {@code setSignatureFactoriesNames}), which parse it so: an SSHD signature list. SSHD splits on ','
   * without trimming and resolves each entry
   * ignoring case, so an entry with spaces around it, or an empty one, is skipped. An unknown name may
   * be an extension the project registered, so it leaves the list alone.
   */
  private static Optional<Request> matchSshdSignatureList(TreePath path, MethodInvocationTree call,
      ExpressionTree select, RuleContext ctx) {
    Name method = selectedName(select);
    List<? extends ExpressionTree> arguments = call.getArguments();
    String owner;
    List<String> entries = new ArrayList<>();
    if (method.contentEquals(SSHD_PARSE_SIGNATURES) && !arguments.isEmpty()) {
      owner = SSHD_SIGNATURE_OWNER;
      for (ExpressionTree argument : arguments) {
        @Nullable String value = constantString(new TreePath(path, argument), ctx);
        if (value == null) {
          Optional<List<String>> listed = soleConstantList(path, arguments, ctx);
          if (listed.isEmpty()) {
            return Optional.empty();
          }
          entries.addAll(listed.get());
          break;
        }
        entries.addAll(arguments.size() == 1 ? Arrays.asList(value.split(",", -1)) : List.of(value));
      }
    } else if (method.contentEquals(SSHD_CONFIGURE_SIGNATURES) && arguments.size() == 4
        || method.contentEquals("setSignatureFactoriesNameList") && arguments.size() == 1) {
      owner = arguments.size() == 4 ? SSHD_CONFIG_READER : SSHD_SIGNATURE_MANAGER;
      ExpressionTree list = arguments.get(arguments.size() == 4 ? 1 : 0);
      @Nullable String value = constantString(new TreePath(path, list), ctx);
      if (value == null) {
        return Optional.empty();
      }
      entries.addAll(Arrays.asList(value.split(",", -1)));
    } else if (method.contentEquals("setSignatureFactoriesNames") && !arguments.isEmpty()) {
      // One name per argument, or per element of a constant Collection.
      owner = SSHD_SIGNATURE_MANAGER;
      for (ExpressionTree argument : arguments) {
        @Nullable String value = constantString(new TreePath(path, argument), ctx);
        if (value == null) {
          Optional<List<String>> listed = soleConstantList(path, arguments, ctx);
          if (listed.isEmpty()) {
            return Optional.empty();
          }
          entries.addAll(listed.get());
          break;
        }
        entries.add(value);
      }
    } else {
      return Optional.empty();
    }
    entries.removeIf(entry -> entry.isEmpty() || !entry.equals(entry.strip()));
    if (entries.isEmpty() || !isSshdMethod(path, select, owner, ctx)) {
      return Optional.empty();
    }
    List<Named> names = new ArrayList<>();
    for (String entry : entries) {
      Optional<Classification> classification = sshdSignatureName(entry);
      if (classification.isEmpty()) {
        return Optional.empty();
      }
      names.add(new Named(entry, classification.get()));
    }
    return Optional.of(new Request(call, RequestType.SSH_SIGNATURE, names));
  }

  /**
   * {@code BuiltinDHFactories.fromFactoryName("curve25519-sha256")} or {@code resolveFactory(...)}, and
   * the same on BuiltinSignatures: one factory picked by wire name, judged like the constant of that
   * name. A lookup that is only read ({@code fromFactoryName("ssh-rsa").isSupported()}) chooses
   * nothing, and an unknown name may be an extension the project registered.
   */
  private static Optional<Request> matchSshdLookup(TreePath path, MethodInvocationTree call,
      ExpressionTree select, RuleContext ctx) {
    boolean byJavaName = isOneOf(selectedName(select), SSHD_NAME_LOOKUPS);
    if (!byJavaName && !isOneOf(selectedName(select), SSHD_LOOKUPS) || call.getArguments().size() != 1
        || readsConstant(path)) {
      return Optional.empty();
    }
    @Nullable String name = constantString(new TreePath(path, call.getArguments().get(0)), ctx);
    if (name == null) {
      return Optional.empty();
    }
    if (byJavaName) {
      return sshdConstantByJavaName(path, select, name, ctx);
    }
    RequestType type;
    Optional<Classification> classification;
    if (isSshdMethod(path, select, SSHD_KEX_OWNER, ctx)) {
      type = RequestType.SSH_KEX;
      classification = PqcCatalog.classify(RequestType.SSH_KEX, name);
    } else if (isSshdMethod(path, select, SSHD_SIGNATURE_OWNER, ctx)) {
      type = RequestType.SSH_SIGNATURE;
      classification = sshdSignatureName(name);
    } else {
      return Optional.empty();
    }
    return classification.map(found -> new Request(call, type, List.of(new Named(name, found))));
  }

  /**
   * {@code KeyUtils.generateKeyPair(KeyPairProvider.SSH_RSA, 3072)}, an SSH key type resolved like a
   * signature wire name, and a host key provider's {@code setAlgorithm("RSA")}, a JCA algorithm its
   * key pair generator is created with: SSHD host and user keys, which only sign, so the request is a
   * signature. A provider left at its default algorithm (EC) chooses nothing in code.
   */
  private static Optional<Request> matchSshdKeyGeneration(TreePath path, MethodInvocationTree call,
      ExpressionTree select, RuleContext ctx) {
    Name method = selectedName(select);
    if (method.contentEquals("generateKeyPair") && call.getArguments().size() == 1
        && select instanceof MemberSelectTree member) {
      return sshdDecoderKeyPair(path, call, member, ctx);
    }
    boolean keyType = method.contentEquals("generateKeyPair") && call.getArguments().size() == 2;
    if (!keyType && !(method.contentEquals("setAlgorithm") && call.getArguments().size() == 1)) {
      return Optional.empty();
    }
    TreePath argument = new TreePath(path, call.getArguments().get(0));
    @Nullable String name = keyType ? sshdKeyType(argument, ctx) : constantString(argument, ctx);
    if (name == null
        || !isSshdMethod(path, select, keyType ? "KeyUtils" : "AbstractGeneratorHostKeyProvider", ctx)) {
      return Optional.empty();
    }
    String written = name;
    Optional<Classification> classification = keyType
        ? PqcCatalog.classify(RequestType.SSH_SIGNATURE, name)
        : PqcCatalog.classify(RequestType.KEY_PAIR_GENERATOR, name)
            .filter(found -> found instanceof Vulnerable vulnerable && SSHD_KEY_FAMILIES.contains(vulnerable.family()));
    return classification.map(found -> new Request(call, RequestType.SSH_SIGNATURE,
        List.of(new Named(written, found))));
  }

  /**
   * The key type at {@code argument} if {@code KeyUtils.generateKeyPair} generates it: a constant, or
   * one of KeyPairProvider's ECDSA_SHA2_NISTP* fields, which SSHD assigns in a static initializer
   * (from ECCurves) and so have no constant value.
   */
  private static @Nullable String sshdKeyType(TreePath argument, RuleContext ctx) {
    @Nullable String name = constantString(argument, ctx);
    if (name == null && (argument.getLeaf() instanceof MemberSelectTree || argument.getLeaf() instanceof IdentifierTree)
        && ctx.trees().getElement(argument) instanceof VariableElement field
        && field.getSimpleName().toString().startsWith("ECDSA_SHA2_NISTP")
        && field.getEnclosingElement() instanceof TypeElement owner
        && owner.getSimpleName().contentEquals("KeyPairProvider")
        && owner.getQualifiedName().toString().startsWith(SSHD_PACKAGE)) {
      name = "ecdsa-sha2-nistp" + field.getSimpleName().toString().substring("ECDSA_SHA2_NISTP".length());
    }
    return name != null && SSHD_KEY_TYPES.contains(PqcCatalog.folded(name)) ? name : null;
  }

  /**
   * {@code SecurityUtils.getKeyPairGenerator("RSA")} and the other {@link #SSHD_SECURITY_FACTORIES},
   * qualified or statically imported, with the method resolved to SSHD's own {@code SecurityUtils}.
   */
  private static Optional<Request> matchSshdSecurityFactory(TreePath path, MethodInvocationTree call,
      RuleContext ctx) {
    ExpressionTree select = call.getMethodSelect();
    @Nullable Name method = select instanceof MemberSelectTree member ? member.getIdentifier()
        : select instanceof IdentifierTree identifier ? identifier.getName() : null;
    if (method == null) {
      return Optional.empty();
    }
    @Nullable RequestType type;
    if (method.contentEquals(SSHD_ENTITY_FACTORY) && call.getArguments().size() == 3) {
      ExpressionTree engine = call.getArguments().get(0);
      type = engine instanceof MemberSelectTree literal && literal.getIdentifier().contentEquals("class")
          && ctx.trees().getElement(new TreePath(new TreePath(path, engine), literal.getExpression()))
              instanceof TypeElement engineType
          ? SSHD_ENTITY_TYPES.get(engineType.getQualifiedName().toString())
          : null;
    } else if (call.getArguments().size() == 1 && isOneOf(method, SSHD_SECURITY_METHODS)) {
      type = SSHD_SECURITY_FACTORIES.get(method.toString());
    } else {
      type = null;
    }
    if (type == null) {
      return Optional.empty();
    }
    int algorithm = method.contentEquals(SSHD_ENTITY_FACTORY) ? 1 : 0;
    @Nullable Element element = ctx.trees().getElement(new TreePath(path, select));
    if (!(element instanceof ExecutableElement executable && executable.getModifiers().contains(Modifier.STATIC)
        && executable.getEnclosingElement() instanceof TypeElement owner
        && owner.getSimpleName().contentEquals("SecurityUtils")
        && owner.getQualifiedName().toString().startsWith(SSHD_PACKAGE))) {
      return Optional.empty();
    }
    return request(call, type, single(new TreePath(path, call.getArguments().get(algorithm)), ctx));
  }

  /**
   * {@code EllipticCurves.generateKeyPair(CurveType.NIST_P256)}, {@code X25519.computeSharedSecret(...)}
   * and the other {@link #TINK_KEY_HELPERS}, qualified or statically imported, with the static method
   * resolved to Tink's own class: the JCA request each stands for, under the JCA name.
   */
  private static Optional<Request> matchTinkKeyHelper(TreePath path, MethodInvocationTree call, RuleContext ctx) {
    ExpressionTree select = call.getMethodSelect();
    @Nullable Name method = select instanceof MemberSelectTree member ? member.getIdentifier()
        : select instanceof IdentifierTree identifier ? identifier.getName() : null;
    if (method == null || !isOneOf(method, TINK_KEY_HELPER_METHODS)
        || !(ctx.trees().getElement(new TreePath(path, select)) instanceof ExecutableElement executable
            && executable.getModifiers().contains(Modifier.STATIC)
            && executable.getEnclosingElement() instanceof TypeElement owner && inTink(owner))) {
      return Optional.empty();
    }
    String helper = owner.getSimpleName() + "." + method;
    if (owner.getSimpleName().contentEquals("KeyPair") && owner.getEnclosingElement() instanceof TypeElement outer) {
      helper = outer.getSimpleName() + "." + helper;
    }
    Map.@Nullable Entry<RequestType, String> jca = TINK_KEY_HELPERS.get(helper);
    if (jca == null || jca.getKey() == RequestType.PARAMETER_SPEC && comparesSpec(path)) {
      return Optional.empty();
    }
    String name = jca.getValue();
    // A curve's parameters describe a key like new ECParameterSpec; the catalog lists EC parameters
    // under AlgorithmParameters.
    RequestType lookup = jca.getKey() == RequestType.PARAMETER_SPEC ? RequestType.ALGORITHM_PARAMETERS : jca.getKey();
    return PqcCatalog.classify(lookup, name)
        .map(found -> new Request(call, jca.getKey(), List.of(new Named(name, found))));
  }

  /**
   * {@code PemKeyType.ECDSA_P256_SHA256.readKey(reader)}, the constant qualified or statically imported
   * and resolved to one of Tink's {@code PemKeyType} enums: the key factory request {@code readKey}
   * makes; and {@code builder.addPem(pem, PemKeyType.ECDSA_P256_SHA256)} on Tink's
   * {@code SignaturePemKeysetReader.Builder}: the signature the verification key it builds checks. A
   * {@code PemKeyType} variable names no constant and is not matched.
   */
  private static Optional<Request> matchTinkPemKey(TreePath path, MethodInvocationTree call, RuleContext ctx) {
    if (!(call.getMethodSelect() instanceof MemberSelectTree select)) {
      return Optional.empty();
    }
    TreePath selectPath = new TreePath(path, select);
    @Nullable String constant;
    RequestType type;
    List<Map.Entry<String, String>> names;
    if (select.getIdentifier().contentEquals("readKey")) {
      constant = tinkPemConstant(new TreePath(selectPath, select.getExpression()), ctx);
      type = RequestType.KEY_FACTORY;
      names = TINK_PEM_KEY_FACTORIES;
    } else if (select.getIdentifier().contentEquals("addPem") && call.getArguments().size() == 2) {
      constant = tinkPemConstant(new TreePath(path, call.getArguments().get(1)), ctx);
      type = RequestType.SIGNATURE;
      names = TINK_PEM_SIGNATURES;
    } else {
      return Optional.empty();
    }
    if (constant == null) {
      return Optional.empty();
    }
    String field = constant;
    return names.stream().filter(name -> field.startsWith(name.getKey())).findFirst()
        .flatMap(name -> PqcCatalog.classify(type, name.getValue())
            .map(found -> new Request(call, type, List.of(new Named(name.getValue(), found)))));
  }

  /** The name of the constant {@code expression} reads, when it is a field of a Tink {@code PemKeyType}. */
  private static @Nullable String tinkPemConstant(TreePath expression, RuleContext ctx) {
    return ctx.trees().getElement(expression) instanceof VariableElement constant
        && constant.getEnclosingElement() instanceof TypeElement owner
        && owner.getSimpleName().contentEquals("PemKeyType") && inTink(owner)
        ? constant.getSimpleName().toString() : null;
  }

  /** Whether the method at {@code select} is declared by SSHD's type {@code owner}. */
  private static boolean isSshdMethod(TreePath path, ExpressionTree select, String owner, RuleContext ctx) {
    @Nullable Element element = ctx.trees().getElement(new TreePath(path, select));
    return element != null && element.getEnclosingElement() instanceof TypeElement type
        && type.getSimpleName().contentEquals(owner)
        && type.getQualifiedName().toString().startsWith(SSHD_PACKAGE);
  }

  /**
   * An SSH signature wire name as SSHD resolves it, ignoring case: the SSH_SIGNATURE section lists each
   * constant's wire name beside it, so a name only JSch knows names no SSHD factory.
   */
  private static Optional<Classification> sshdSignatureName(String name) {
    return PqcCatalog.classify(RequestType.SSH_SIGNATURE, name);
  }

  /**
   * Whether {@code tree} is {@code SshConfigFileReader.configureKeyExchanges(manager, "...", ...)}, which
   * replaces the manager's key exchange list with the one it parses.
   */
  /**
   * Whether {@code tree} configures the manager's list itself: configureKeyExchanges, or the
   * KexAlgorithms property it reads (only an SSHD list site reaches here).
   */
  static boolean isSshdConfigureKex(Tree tree) {
    return tree instanceof MethodInvocationTree call
        && (selectedName(call.getMethodSelect()).contentEquals(SSHD_CONFIGURE_KEX)
            || selectedName(call.getMethodSelect()).contentEquals(SSHD_UPDATE_PROPERTY));
  }

  /**
   * {@code BuiltinSignatures.fromString("rsa")} or {@code BuiltinDHFactories.valueOf("curve25519")}: the
   * enum constant with that Java name, matched ignoring case for {@code fromString} as SSHD 2.20.1 does
   * ({@code name().equalsIgnoreCase}) and exactly for {@code valueOf}. A wire name names no constant
   * here ({@code fromString("ssh-rsa")} returns null), so the name is looked up among the enum's own
   * constants before it is classified.
   */
  private static Optional<Request> sshdConstantByJavaName(TreePath path, ExpressionTree select, String name,
      RuleContext ctx) {
    @Nullable Element method = ctx.trees().getElement(new TreePath(path, select));
    if (method == null || !(method.getEnclosingElement() instanceof TypeElement owner)
        || !isOneOf(owner.getSimpleName(), SSHD_CONSTANT_OWNERS)
        || !owner.getQualifiedName().toString().startsWith(SSHD_PACKAGE)) {
      return Optional.empty();
    }
    boolean ignoreCase = selectedName(select).contentEquals("fromString");
    String wanted = ignoreCase ? PqcCatalog.folded(name) : name;
    RequestType type = owner.getSimpleName().contentEquals(SSHD_KEX_OWNER)
        ? RequestType.SSH_KEX : RequestType.SSH_SIGNATURE;
    for (Element constant : owner.getEnclosedElements()) {
      String constantName = constant.getSimpleName().toString();
      if (constant.getKind() == ElementKind.ENUM_CONSTANT
          && wanted.equals(ignoreCase ? PqcCatalog.folded(constantName) : constantName)) {
        return PqcCatalog.classify(type, constantName)
            .map(found -> new Request(path.getLeaf(), type, List.of(new Named(constantName, found))));
      }
    }
    return Optional.empty();
  }

  /**
   * {@code RSAPublicKeyDecoder.INSTANCE.generateKeyPair(2048)}: an SSHD key decoder generates a key pair
   * with the generator its {@code getKeyPairGenerator()} names (2.20.1, javap -c), found from the
   * receiver's static type up its superclasses. The security-key decoders throw instead, and a receiver
   * typed as the KeyEntryResolver interface names no algorithm.
   */
  private static Optional<Request> sshdDecoderKeyPair(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    @Nullable Element method = ctx.trees().getElement(new TreePath(path, select));
    if (method == null || !(method.getEnclosingElement() instanceof TypeElement declaring)
        || !declaring.getQualifiedName().toString().startsWith(SSHD_PACKAGE)) {
      return Optional.empty();
    }
    TypeMirror receiver = ctx.trees().getTypeMirror(
        new TreePath(new TreePath(path, select), select.getExpression()));
    @Nullable String algorithm = null;
    for (TypeMirror type = receiver; algorithm == null && type instanceof DeclaredType declared;
        type = ((TypeElement) declared.asElement()).getSuperclass()) {
      TypeElement element = (TypeElement) declared.asElement();
      if (element.getQualifiedName().toString().startsWith(SSHD_PACKAGE)) {
        algorithm = SSHD_DECODER_ALGORITHMS.get(element.getSimpleName().toString());
      }
    }
    if (algorithm == null) {
      return Optional.empty();
    }
    String written = algorithm;
    return PqcCatalog.classify(RequestType.KEY_PAIR_GENERATOR, algorithm)
        .filter(found -> found instanceof Vulnerable vulnerable && SSHD_KEY_FAMILIES.contains(vulnerable.family()))
        .map(found -> new Request(call, RequestType.SSH_SIGNATURE, List.of(new Named(written, found))));
  }

  /**
   * The method name of a call's select, qualified ({@code a.b}) or bare ({@code b}): javac gives a
   * method invocation no other kind of select.
   */
  private static Name selectedName(ExpressionTree select) {
    return select instanceof MemberSelectTree member ? member.getIdentifier() : ((IdentifierTree) select).getName();
  }

  /** Whether {@code tree} picks one SSHD factory by name ({@code fromFactoryName}, {@code valueOf}, ...). */
  private static boolean isSshdLookup(Tree tree) {
    return tree instanceof MethodInvocationTree call
        && (isOneOf(selectedName(call.getMethodSelect()), SSHD_LOOKUPS)
            || isOneOf(selectedName(call.getMethodSelect()), SSHD_NAME_LOOKUPS));
  }

  /**
   * Whether {@code tree} is an SSHD key exchange list parsed from wire names, not a JSch setting. The
   * method name suffices for a matched request: matchSshdKexList is the only matcher that makes an
   * SSH_KEX_LIST request at a parseDHFactoriesList or configureKeyExchanges call, and JSch's come
   * from setConfig, put and setProperty.
   */
  /** Whether {@code tree} is a {@code BuiltinDHFactories.VALUES} site, the only bare SSHD list site. */
  static boolean isSshdValues(Tree tree) {
    return (tree instanceof MemberSelectTree || tree instanceof IdentifierTree)
            && selectedName((ExpressionTree) tree).contentEquals(SSHD_VALUES)
        || tree instanceof MethodInvocationTree call && isSshdAllConstantsCall(call);
  }

  /** How an SSHD list of every constant was written, for its advice. */
  static String sshdAllConstantsLabel(Tree tree) {
    if (tree instanceof MethodInvocationTree call) {
      return call.getArguments().isEmpty()
          ? SSHD_KEX_OWNER + ".values()"
          : "EnumSet.allOf(" + SSHD_KEX_OWNER + ".class)";
    }
    return SSHD_KEX_OWNER + "." + SSHD_VALUES;
  }

  static boolean isSshdKexList(Tree tree) {
    if (isSshdValues(tree)) {
      return true;
    }
    return tree instanceof MethodInvocationTree call
        && (selectedName(call.getMethodSelect()).contentEquals(SSHD_PARSE_LIST)
            || selectedName(call.getMethodSelect()).contentEquals(SSHD_CONFIGURE_KEX)
            || selectedName(call.getMethodSelect()).contentEquals(SSHD_UPDATE_PROPERTY));
  }

  /** {@code KeyPair.genKeyPair(jsch, KeyPair.RSA, 3072)}: the user key type JSch generates. */
  private static Optional<Request> matchJschKeyType(TreePath path, MethodInvocationTree call,
      MemberSelectTree select, RuleContext ctx) {
    if (!select.getIdentifier().contentEquals("genKeyPair") || call.getArguments().size() < 2
        || !(call.getArguments().get(1) instanceof MemberSelectTree type)) {
      return Optional.empty();
    }
    String id = type.getIdentifier().toString();
    Optional<Classification> classification = PqcCatalog.classify(RequestType.JSCH_KEY_TYPE, id);
    if (classification.isEmpty()) {
      return Optional.empty();
    }
    @Nullable Element method = ctx.trees().getElement(new TreePath(path, select));
    @Nullable Element field = ctx.trees().getElement(new TreePath(path, type));
    return method != null && field instanceof VariableElement
            && inJsch(method.getEnclosingElement()) && inJsch(field.getEnclosingElement())
        ? Optional.of(new Request(call, RequestType.JSCH_KEY_TYPE, List.of(new Named(id, classification.get()))))
        : Optional.empty();
  }

  private static boolean inJsch(@Nullable Element owner) {
    return owner instanceof TypeElement type && type.getQualifiedName().toString().startsWith(JSCH_PACKAGE);
  }

  /** Whether {@code request} is a Tink subtle ECIES KEM, which joins ML-KEM as a hybrid's classical half. */
  static boolean isTinkSubtleKem(Request request) {
    return request.type() == RequestType.TINK_HYBRID && request.tree() instanceof NewClassTree
        && request.names().stream().anyMatch(named -> TINK_SUBTLE_KEMS.contains(named.written()));
  }

  private static boolean inTink(TypeElement type) {
    return type.getQualifiedName().toString().startsWith(TINK_PACKAGE);
  }

  private static Optional<Request> matchConstant(TreePath path, MemberSelectTree select, RuleContext ctx) {
    if (inImport(path)) {
      // import static com.nimbusds.jose.JWSAlgorithm.ES256: the import names the constant, the use
      // chooses it, and javac attaches no symbol to the import for the other matchers to resolve.
      return Optional.empty();
    }
    Optional<Request> jose = matchJoseConstant(select);
    if (jose.isPresent()) {
      return jose;
    }
    @Nullable Name ownerName = simpleNameOf(select.getExpression());
    if (ownerName != null) {
      Optional<Request> curve = tinkCurveParams(path, select, ownerName, select.getIdentifier(), ctx);
      if (curve.isPresent()) {
        return curve;
      }
      Optional<Request> tink = matchTinkConstant(path, select, ownerName, ctx);
      if (tink.isPresent()) {
        return tink;
      }
      Optional<Request> sshd = matchSshdConstant(path, select, ownerName, ctx);
      if (sshd.isPresent()) {
        return sshd;
      }
    }
    if (!isOneOf(select.getIdentifier(), NAMED_SPEC_FIELDS)) {
      return Optional.empty();
    }
    String field = select.getIdentifier().toString();
    Element element = ctx.trees().getElement(path);
    if (!(element instanceof VariableElement)
        || !(element.getEnclosingElement() instanceof TypeElement owner)
        || !owner.getQualifiedName().contentEquals(NAMED_PARAMETER_SPEC)) {
      return Optional.empty();
    }
    return namedSpecConstant(select, field);
  }

  /** {@code NamedParameterSpec.X25519} at {@code site}, qualified or statically imported. */
  private static Optional<Request> namedSpecConstant(Tree site, String field) {
    return PqcCatalog.classify(RequestType.KEY_PAIR_GENERATOR, field)
        .map(c -> new Request(site, RequestType.PARAMETER_SPEC, List.of(new Named(
            c instanceof Vulnerable v ? v.canonicalName() : field, c))));
  }

  private static boolean isOneOfNullable(@Nullable Name name, List<String> candidates) {
    return name != null && isOneOf(name, candidates);
  }

  private static boolean isOneOf(Name name, List<String> candidates) {
    for (String candidate : candidates) {
      if (name.contentEquals(candidate)) {
        return true;
      }
    }
    return false;
  }

  /** {@code SignatureAlgorithm.RS256}, {@code Jwts.SIG.RS256}, {@code JWEAlgorithm.RSA_OAEP_256}. */
  private static Optional<Request> matchJoseConstant(MemberSelectTree select) {
    Name owner;
    if (select.getExpression() instanceof MemberSelectTree qualified) {
      owner = qualified.getIdentifier();
    } else if (select.getExpression() instanceof IdentifierTree plain) {
      owner = plain.getName();
    } else {
      return Optional.empty();
    }
    if (!isOneOf(owner, JOSE_TYPES)) {
      return Optional.empty();
    }
    return joseConstant(select, select.getIdentifier().toString());
  }

  /** A JOSE algorithm constant at {@code site}, qualified or statically imported. */
  private static Optional<Request> joseConstant(Tree site, String constant) {
    return PqcCatalog.classify(RequestType.JOSE_SIGNATURE, constant)
        .map(c -> new Request(site, RequestType.JOSE_SIGNATURE, List.of(new Named(constant, c))))
        .or(() -> PqcCatalog.classify(RequestType.JOSE_KEY_MANAGEMENT, constant)
            .map(c -> new Request(site, RequestType.JOSE_KEY_MANAGEMENT,
                List.of(new Named(constant, c)))));
  }

  /**
   * A protocol list that rules out TLS 1.3, judged only whole: every name must be a version older
   * than TLSv1.3. A list with TLSv1.3 needs nothing, and yields no request at all, so that it never
   * counts as a post-quantum request elsewhere (the hybrid exemption). A DTLS version means a DTLS
   * engine, where TLSv1.3 is not the fix. An element that is not a constant (the caller passes an
   * empty list then) or a name the catalog does not know, a future version or a wrong case, could
   * be the TLSv1.3 the list seems to lack. An empty array enables nothing and an empty property
   * keeps the default, and neither is this rule's concern.
   */
  private static Optional<Request> protocols(Tree tree, List<String> written) {
    if (written.isEmpty()) {
      return Optional.empty();
    }
    List<Named> names = new ArrayList<>();
    for (String name : written) {
      Optional<Classification> classification = PqcCatalog.classify(RequestType.TLS_PROTOCOL, name);
      if (classification.filter(Vulnerable.class::isInstance).isEmpty()) {
        return Optional.empty();
      }
      names.add(new Named(name, classification.get()));
    }
    return Optional.of(new Request(tree, RequestType.TLS_PROTOCOL, names));
  }

  private static Optional<Request> request(Tree tree, RequestType type, List<String> written) {
    return request(tree, type, type, written);
  }

  /** Classifies {@code written} against {@code catalogType}'s table, reporting as {@code type}. */
  private static Optional<Request> request(Tree tree, RequestType type, RequestType catalogType,
      List<String> written) {
    List<Named> names = new ArrayList<>();
    for (String name : written) {
      PqcCatalog.classify(catalogType, name).ifPresent(c -> names.add(new Named(name, c)));
    }
    return names.isEmpty() ? Optional.empty() : Optional.of(new Request(tree, type, names));
  }

  /**
   * The JCA factory a {@code getInstance} receiver stands for when it is Google Tink's
   * {@code EngineFactory<W, T>} (1.24.0, read with javap): {@code getInstance(name)} passes the name to
   * {@code T.getInstance} through Tink's provider list, so {@code EngineFactory.KEY_AGREEMENT}, a local
   * or parameter of that type, or a new factory is the JCA factory {@code T} names. The same holds for
   * the {@code EngineWrapper<T>} it builds on and its classes ({@code new EngineWrapper.TKeyAgreement()
   * .getInstance("ECDH", provider)} is {@code KeyAgreement.getInstance("ECDH", provider)}). The static
   * type decides: a raw or wildcard receiver, a class of the project's own that implements or extends
   * them, and a type variable stay silent. {@code Mac} and {@code MessageDigest} are not in
   * {@link #FACTORIES}, so they stay silent.
   */
  private static @Nullable RequestType tinkEngineFactory(TreePath receiver, RuleContext ctx) {
    if (!(ctx.typeOf(receiver) instanceof DeclaredType declared
        && declared.asElement() instanceof TypeElement owner && inTink(owner))) {
      return null;
    }
    @Nullable TypeMirror engine = null;
    if (owner.getSimpleName().contentEquals("EngineFactory") && declared.getTypeArguments().size() == 2) {
      engine = declared.getTypeArguments().get(1);
    } else if (owner.getSimpleName().contentEquals("EngineWrapper") && declared.getTypeArguments().size() == 1) {
      engine = declared.getTypeArguments().get(0);
    } else {
      // A wrapper class: EngineWrapper.TKeyAgreement implements EngineWrapper<KeyAgreement>.
      for (TypeMirror implemented : owner.getInterfaces()) {
        if (implemented instanceof DeclaredType wrapper && wrapper.asElement() instanceof TypeElement type
            && type.getSimpleName().contentEquals("EngineWrapper") && wrapper.getTypeArguments().size() == 1) {
          engine = wrapper.getTypeArguments().get(0);
        }
      }
    }
    return engine instanceof DeclaredType engineType && engineType.asElement() instanceof TypeElement engineElement
        ? FACTORIES.get(engineElement.getQualifiedName().toString())
        : null;
  }

  private static String staticOwner(TreePath receiver, RuleContext ctx) {
    return ctx.trees().getElement(receiver) instanceof TypeElement type
        ? type.getQualifiedName().toString()
        : "";
  }

  private static boolean receiverIs(TreePath receiver, RuleContext ctx, List<String> types) {
    var type = ctx.typeOf(receiver);
    return types.stream().anyMatch(fqn -> ctx.isSubtypeOf(type, fqn));
  }

  private static List<String> single(TreePath arg, RuleContext ctx) {
    @Nullable String value = constantString(arg, ctx);
    return value == null ? List.of() : List.of(value);
  }

  private static @Nullable String constantString(TreePath arg, RuleContext ctx) {
    return constantString(arg, ctx, 0);
  }

  private static @Nullable String constantString(TreePath arg, RuleContext ctx, int depth) {
    Tree leaf = arg.getLeaf();
    if (leaf instanceof LiteralTree literal && literal.getValue() instanceof String s) {
      return s;
    }
    if (leaf instanceof IdentifierTree || leaf instanceof MemberSelectTree) {
      if (ctx.trees().getElement(arg) instanceof VariableElement variable) {
        if (variable.getConstantValue() instanceof String s) {
          return s;
        }
        if (leaf instanceof IdentifierTree && variable.getKind() == ElementKind.LOCAL_VARIABLE
            && depth < MAX_LOCAL_DEPTH) {
          @Nullable TreePath initializer = effectivelyFinalInitializer(arg, variable, ctx);
          return initializer == null ? null : constantString(initializer, ctx, depth + 1);
        }
      }
    }
    return null;
  }

  /**
   * The initializer of a local declared in the method enclosing {@code use}, or null when it has
   * none or is assigned again anywhere in that method (then it is not effectively final).
   */
  private static @Nullable TreePath effectivelyFinalInitializer(TreePath use, VariableElement local,
      RuleContext ctx) {
    TreePath method = use;
    while (method != null && !(method.getLeaf() instanceof MethodTree)) {
      method = method.getParentPath();
    }
    if (method == null) {
      return null;
    }
    LocalScan scan = LocalScan.within(method, local, ctx);
    return scan.reassigned() || scan.initializers().size() != 1 ? null : scan.initializers().get(0);
  }

  /**
   * What a scan of the tree at a root finds about one local: the initializer of its declaration
   * (none when it is declared without one or outside the root), every read, and whether it is
   * assigned. Complete only when the root contains the local's whole scope. A local is effectively
   * final when it has an initializer and is never assigned.
   */
  private record LocalScan(List<TreePath> initializers, List<TreePath> reads, boolean reassigned) {

    static LocalScan within(TreePath root, VariableElement local, RuleContext ctx) {
      Name name = local.getSimpleName();
      List<TreePath> initializers = new ArrayList<>();
      List<TreePath> reads = new ArrayList<>();
      Set<Tree> targets = new HashSet<>();
      AtomicBoolean reassigned = new AtomicBoolean();
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitVariable(VariableTree node, Void unused) {
          if (node.getInitializer() != null && node.getName().contentEquals(name)
              && local.equals(ctx.trees().getElement(getCurrentPath()))) {
            initializers.add(new TreePath(getCurrentPath(), node.getInitializer()));
          }
          return super.visitVariable(node, unused);
        }

        @Override
        public Void visitAssignment(AssignmentTree node, Void unused) {
          checkTarget(node.getVariable());
          return super.visitAssignment(node, unused);
        }

        @Override
        public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) {
          checkTarget(node.getVariable());
          return super.visitCompoundAssignment(node, unused);
        }

        /** {@code id++}, {@code --id}: a change of value like any assignment. */
        @Override
        public Void visitUnary(UnaryTree node, Void unused) {
          Tree.Kind kind = node.getKind();
          if (kind == Tree.Kind.POSTFIX_INCREMENT || kind == Tree.Kind.PREFIX_INCREMENT
              || kind == Tree.Kind.POSTFIX_DECREMENT || kind == Tree.Kind.PREFIX_DECREMENT) {
            checkTarget(node.getExpression());
          }
          return super.visitUnary(node, unused);
        }

        @Override
        public Void visitIdentifier(IdentifierTree node, Void unused) {
          if (!targets.contains(node) && isLocal(getCurrentPath(), node)) {
            reads.add(getCurrentPath());
          }
          return super.visitIdentifier(node, unused);
        }

        private void checkTarget(ExpressionTree target) {
          if (target instanceof IdentifierTree identifier
              && isLocal(new TreePath(getCurrentPath(), target), identifier)) {
            targets.add(target);
            reassigned.set(true);
          }
        }

        private boolean isLocal(TreePath path, IdentifierTree identifier) {
          return identifier.getName().contentEquals(name)
              && local.equals(ctx.trees().getElement(path));
        }
      }.scan(root, null);
      return new LocalScan(initializers, reads, reassigned.get());
    }
  }

  /** Constant elements of an inline array, or of a final array variable declared in this unit. */
  private static List<String> stringArray(TreePath arg, RuleContext ctx) {
    @Nullable TreePath arrayPath = arrayInitializer(arg, ctx);
    if (arrayPath == null) {
      return List.of();
    }
    List<String> values = new ArrayList<>();
    for (ExpressionTree element : ((NewArrayTree) arrayPath.getLeaf()).getInitializers()) {
      @Nullable String value = constantString(new TreePath(arrayPath, element), ctx);
      if (value != null) {
        values.add(value);
      }
    }
    return values;
  }

  /**
   * Like {@link #stringArray}, but empty unless the array can be read and every element is a
   * constant: a partial list is not a list a protocol check can judge.
   */
  private static List<String> constantArray(TreePath arg, RuleContext ctx) {
    @Nullable TreePath arrayPath = arrayInitializer(arg, ctx);
    if (arrayPath == null) {
      return List.of();
    }
    List<String> values = new ArrayList<>();
    for (ExpressionTree element : ((NewArrayTree) arrayPath.getLeaf()).getInitializers()) {
      @Nullable String value = constantString(new TreePath(arrayPath, element), ctx);
      if (value == null) {
        return List.of();
      }
      values.add(value);
    }
    return values;
  }

  /**
   * The path of an inline array with an initializer list ({@code new String[] {"a"}}, {@code {"a"}}),
   * written at {@code arg} or as the initializer of the final variable {@code arg} names.
   */
  private static @Nullable TreePath arrayInitializer(TreePath arg, RuleContext ctx) {
    TreePath arrayPath = arg;
    if (arg.getLeaf() instanceof IdentifierTree || arg.getLeaf() instanceof MemberSelectTree) {
      if (!(ctx.trees().getElement(arg) instanceof VariableElement variable)
          || !variable.getModifiers().contains(Modifier.FINAL)) {
        return null;
      }
      @Nullable TreePath declaration = ctx.trees().getPath(variable);
      if (declaration == null || !(declaration.getLeaf() instanceof VariableTree tree)
          || tree.getInitializer() == null) {
        return null;
      }
      arrayPath = new TreePath(declaration, tree.getInitializer());
    }
    return arrayPath.getLeaf() instanceof NewArrayTree array && array.getInitializers() != null
        ? arrayPath
        : null;
  }
}
