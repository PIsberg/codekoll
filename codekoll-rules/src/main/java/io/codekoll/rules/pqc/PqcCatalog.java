package io.codekoll.rules.pqc;

import io.codekoll.rules.pqc.Classification.NotAsymmetric;
import io.codekoll.rules.pqc.Classification.PostQuantum;
import io.codekoll.rules.pqc.Classification.Vulnerable;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Classifies algorithm names by request type, and library classes by simple name. Named entries
 * come from {@code pqc-catalog.tsv}: the JDK sections are generated from the JDK provider registry,
 * with a few hand-written rows for third-party JCA names (Bouncy Castle's {@code ECDSA} signature and
 * key pair generator, the EdDSA provider's {@code NONEwithEdDSA}),
 * the JOSE, library-class, Google Tink, Apache SSHD, Bouncy Castle OpenPGP and JSch sections are
 * written by hand from the libraries' jars.
 * Symmetric and post-quantum families are recognised by prefix so that new modes and parameter sets of known-safe
 * families need no entry. Classical families only a third-party provider registers are recognised by
 * token ({@code ECIES}, {@code SM2}), third-party signature and PSS parameter spellings
 * ({@code SHA256withRSA/PSS}) by their signature part, Bouncy Castle's KDF key agreements
 * ({@code ECDHWITHSHA256KDF}) by their agreement part, and its OID aliases ({@code 1.3.132.1.11.1}) by
 * OID or arc. A name that is none of these is unclassified, which
 * {@code PqcCatalogCompletenessTest} turns into a build failure for every name the running JDK
 * exposes.
 */
final class PqcCatalog {

  private static final String RESOURCE = "pqc-catalog.tsv";

  private static final Set<RequestType> PROVIDER_TYPES = EnumSet.of(RequestType.SIGNATURE,
      RequestType.KEY_AGREEMENT, RequestType.KEM, RequestType.CIPHER, RequestType.KEY_PAIR_GENERATOR,
      RequestType.KEY_FACTORY, RequestType.ALGORITHM_PARAMETERS,
      RequestType.ALGORITHM_PARAMETER_GENERATOR);

  private static final List<String> NOT_ASYMMETRIC_PREFIXES = List.of("AES", "ARCFOUR", "BLOWFISH",
      "CHACHA20", "DES", "GCM", "OAEP", "PBE", "RC2", "RC4", "TRIPLEDES");

  private static final Map<String, Family> POST_QUANTUM_PREFIXES = Map.ofEntries(
      Map.entry("ML-KEM", Family.ML_KEM),
      Map.entry("ML-DSA", Family.ML_DSA),
      Map.entry("SLH-DSA", Family.SLH_DSA),
      Map.entry("HSS/LMS", Family.HSS_LMS),
      // Spellings third-party providers use, including composites that pair a post-quantum
      // algorithm with a classical one: that pairing is the recommended hybrid, not a finding.
      Map.entry("MLKEM", Family.ML_KEM),
      Map.entry("MLDSA", Family.ML_DSA),
      Map.entry("SLHDSA", Family.SLH_DSA),
      Map.entry("KYBER", Family.ML_KEM),
      Map.entry("DILITHIUM", Family.ML_DSA),
      Map.entry("FALCON", Family.SLH_DSA),
      Map.entry("SPHINCS", Family.SLH_DSA),
      Map.entry("XMSS", Family.HSS_LMS),
      Map.entry("LMS", Family.HSS_LMS));

  /**
   * Families only a third-party provider registers, matched anywhere in the name (so
   * {@code NONEWITHGOST-3410-2001} and {@code GOST3411WITHDSTU4145LE} count): Bouncy Castle 1.83 has 13
   * ECIES spellings and 20 SM2 ones, so listing each name would age badly. Verified against that
   * provider's registry. Anything not listed here stays unclassified and is never reported.
   */
  private static final List<Map.Entry<String, Family>> PROVIDER_TOKENS = List.of(
      Map.entry("ECIES", Family.EC),
      // Bouncy Castle 1.87's DH and X25519/X448 IES ciphers, its EC-based ETSI KEM and RSA-KEM cipher.
      Map.entry("DHIES", Family.DH),
      Map.entry("XIES", Family.XDH),
      Map.entry("ETSIKEM", Family.EC),
      Map.entry("RSA-KTS-KEM", Family.RSA),
      Map.entry("ECMQV", Family.EC),
      Map.entry("ECCDH", Family.EC),
      Map.entry("ECDHC", Family.EC),
      Map.entry("PLAIN-ECDSA", Family.EC),
      Map.entry("SM2", Family.EC),
      // Bouncy Castle 1.87's SM9, SM9-KEM, SM9-SIGN, SM9-ENC (GM$Mappings).
      Map.entry("SM9", Family.PAIRING),
      // Bouncy Castle 1.87's Ukrainian DSTU 4145, an elliptic-curve signature (DSTU4145, DSTU-4145-2002,
      // GOST3411WITHDSTU4145LE).
      Map.entry("DSTU4145", Family.EC),
      Map.entry("DSTU-4145", Family.EC),
      // Before GOST3410: the elliptic-curve variant contains the other name. The hyphenated spellings
      // are Bouncy Castle 1.87 aliases: GOST R 34.10-2001 and later are elliptic-curve, GOST-3410 and
      // GOST-3410-94 the 1994 discrete-log algorithm.
      Map.entry("ECGOST3410", Family.EC),
      Map.entry("ECGOST-3410", Family.EC),
      Map.entry("GOST-3410-2001", Family.EC),
      Map.entry("GOST-3410-2012", Family.EC),
      Map.entry("GOST-3410-2018", Family.EC),
      Map.entry("GOST3410", Family.DSA),
      Map.entry("GOST-3410", Family.DSA),
      Map.entry("ELGAMAL", Family.DH));

  /**
   * OID aliases Bouncy Castle 1.87 registers at run time for its classical algorithms (read with javap
   * from its asymmetric Mappings classes), with or without the {@code OID.} prefix. An entry ending in
   * a dot is a whole arc and matches by prefix, only for arcs that hold classical algorithms alone
   * (PKCS #1, the SEC and X9.63 KDF schemes, BSI ECKA-EG, ECDSA-plain and EAC TA-ECDSA, TeleTrusT
   * signatures, GOST R 34.10-2012, SM2, SM9; checked against all 1603 OID constants in Bouncy Castle
   * 1.87); the others match exactly, since their arcs also hold post-quantum or symmetric ones
   * (S/MIME's HSS/LMS 1.2.840.113549.1.9.16.3.17, PKIX's composite ML-DSA 1.3.6.1.5.5.7.6.37). Only a
   * name of digits and dots is looked up. Ahead of an arc: the RSASSA-PSS OID inside PKCS #1.
   */
  private static final List<Map.Entry<String, Family>> PROVIDER_OIDS = List.of(
      Map.entry("1.2.840.113549.1.1.10", Family.RSASSA_PSS),
      Map.entry("1.2.840.113549.1.1.", Family.RSA),
      Map.entry("2.5.8.1.1", Family.RSA),
      Map.entry("1.0.18033.2.2.4", Family.RSA),
      Map.entry("1.2.840.113549.1.9.16.3.14", Family.RSA),
      Map.entry("1.3.36.3.3.1.", Family.RSA),
      Map.entry("1.3.6.1.5.5.7.6.30", Family.RSASSA_PSS),
      Map.entry("1.3.6.1.5.5.7.6.31", Family.RSASSA_PSS),
      Map.entry("1.3.6.1.5.5.7.6.32", Family.EC),
      Map.entry("1.3.6.1.5.5.7.6.33", Family.EC),
      Map.entry("1.3.36.3.3.2.", Family.EC),
      Map.entry("1.3.132.1.11.", Family.EC),
      Map.entry("1.3.132.1.14.", Family.EC),
      Map.entry("1.3.132.1.15.", Family.EC),
      Map.entry("1.3.133.16.840.63.0.", Family.EC),
      Map.entry("0.4.0.127.0.7.1.1.5.1.1.", Family.EC),
      Map.entry("0.4.0.127.0.7.1.1.4.1.", Family.EC),
      Map.entry("0.4.0.127.0.7.2.2.2.2.", Family.EC),
      Map.entry("1.2.804.2.1.1.1.1.3.1.1", Family.EC),
      Map.entry("1.2.804.2.1.1.1.1.3.1.1.1.1", Family.EC),
      Map.entry("1.2.643.2.2.3", Family.EC),
      Map.entry("1.2.643.2.2.19", Family.EC),
      Map.entry("1.2.643.2.2.96", Family.EC),
      Map.entry("1.2.643.2.2.98", Family.EC),
      Map.entry("1.2.643.7.1.1.1.", Family.EC),
      Map.entry("1.2.643.7.1.1.3.", Family.EC),
      Map.entry("1.2.643.7.1.1.6.", Family.EC),
      Map.entry("1.2.643.2.2.4", Family.DSA),
      Map.entry("1.2.643.2.2.20", Family.DSA),
      Map.entry("1.2.156.10197.1.301.", Family.EC),
      Map.entry("1.2.156.10197.1.501", Family.EC),
      Map.entry("1.2.156.10197.1.503", Family.EC),
      Map.entry("1.2.156.10197.1.302.", Family.PAIRING),
      Map.entry("1.2.840.10046.2.1", Family.DH),
      Map.entry("1.2.840.113549.1.9.16.3.5", Family.DH),
      Map.entry("1.2.840.113549.1.9.16.3.10", Family.DH),
      Map.entry("1.3.14.7.2.1.1", Family.DH),
      Map.entry("1.2.840.113549.1.9.16.3.19", Family.XDH),
      Map.entry("1.2.840.113549.1.9.16.3.20", Family.XDH),
      Map.entry("1.2.840.113549.1.9.16.3.21", Family.XDH));

  /**
   * The signature part of a third-party provider's signature spelling, matched by prefix. Conscrypt
   * 2.5.2 registers {@code SHA256withRSA/PSS}, {@code SHA256withRSAandMGF1} and
   * {@code ECDSAwithSHA1}; Bouncy Castle 1.87 builds digest + {@code WITH}, {@code with},
   * {@code With} or {@code /} + algorithm at run time ({@code SHA256WITHDETECDSA},
   * {@code RIPEMD160WithRSA/ISO9796-2}, {@code SHA256/ECDSA}), too many to list (both read with
   * javap). RSA parts are handled before this list: PSS, or {@code RSAAND} + a mask function
   * ({@code SHA256WITHRSAANDMGF1}, {@code SHA256WITHRSAANDSHAKE128}), makes them RSASSA-PSS.
   */
  private static final List<Map.Entry<String, Family>> SIGNATURE_PARTS = List.of(
      Map.entry("DETECDSA", Family.EC),
      Map.entry("ECDDSA", Family.EC),
      Map.entry("CVC-ECDSA", Family.EC),
      Map.entry("ECDSA", Family.EC),
      Map.entry("ECNR", Family.EC),
      Map.entry("DETDSA", Family.DSA),
      Map.entry("DDSA", Family.DSA),
      Map.entry("DSA", Family.DSA),
      // Conscrypt's digest-OID "with" key-OID aliases: RSASSA-PSS, then PKCS #1, EC public key, DSA.
      Map.entry("1.2.840.113549.1.1.10", Family.RSASSA_PSS),
      Map.entry("1.2.840.113549.1.1.", Family.RSA),
      Map.entry("1.2.840.10045.", Family.EC),
      Map.entry("1.2.840.10040.4.", Family.DSA));

  /**
   * The agreement part of Bouncy Castle 1.87's agreement + {@code WITH} + KDF key agreement names
   * ({@code ECDHWITHSHA256KDF}, {@code DHUWITHSHA1CKDF}, {@code X25519withSHA256HKDF}; read with javap
   * from its DH, EC and EdEC Mappings), matched exactly: the unified ({@code U}) and MQV variants are the
   * same families. {@code ECCDH} and {@code ECMQV} names are tokens already.
   */
  private static final Map<String, Family> AGREEMENT_PARTS = Map.ofEntries(
      Map.entry("DH", Family.DH), Map.entry("DHU", Family.DH), Map.entry("MQV", Family.DH),
      Map.entry("ECDH", Family.EC), Map.entry("ECKAEG", Family.EC),
      Map.entry("X25519", Family.XDH), Map.entry("X25519U", Family.XDH), Map.entry("X448", Family.XDH),
      Map.entry("X448U", Family.XDH), Map.entry("XDH", Family.XDH));

  private static final Map<String, Family> SUITE_KEY_EXCHANGE = Map.of("RSA", Family.RSA,
      "DH", Family.DH, "DHE", Family.DH, "ECDH", Family.EC, "ECDHE", Family.EC);

  /** Catalog sections whose names are library classes, not algorithm names. */
  private static final Set<RequestType> CLASS_TYPES = EnumSet.of(RequestType.CIPHER_CLASS,
      RequestType.KEM_CLASS, RequestType.AGREEMENT_CLASS, RequestType.JOSE_ENCRYPTER_CLASS,
      RequestType.SIGNER_CLASS, RequestType.JOSE_SIGNER_CLASS, RequestType.KEY_PAIR_CLASS);

  /** A library class with a catalog entry, and the section it is listed in. */
  record ClassEntry(RequestType type, Classification classification) {}

  /** Both lookups, filled by one pass over the resource. */
  private record Tables(Map<RequestType, Map<String, Classification>> names,
      Map<String, ClassEntry> classes) {}

  private static final Tables TABLES = load();

  private static final Map<RequestType, Map<String, Classification>> TABLE = TABLES.names();

  private PqcCatalog() {}

  /** The verdict for {@code name} requested through {@code type}, or empty when unclassified. */
  static Optional<Classification> classify(RequestType type, String name) {
    return classify(type, name, true);
  }

  /**
   * {@link #classify} without the provider spelling grammars (signature, PSS parameters, KDF key
   * agreement): what the catalog's rows, prefixes, tokens and OID aliases alone say.
   * {@code PqcCatalogCompletenessTest} checks the JDK's names with it, so a new JDK name still needs a
   * row rather than passing through a grammar.
   */
  static Optional<Classification> classifyListed(RequestType type, String name) {
    return classify(type, name, false);
  }

  private static Optional<Classification> classify(RequestType type, String name, boolean spellings) {
    if (type == RequestType.TLS_CIPHER_SUITE) {
      return Optional.of(classifySuite(name));
    }
    String key = key(type, name);
    Classification entry = TABLE.getOrDefault(type, Map.of()).get(key);
    if (entry != null) {
      return Optional.of(entry);
    }
    if (PROVIDER_TYPES.contains(type)) {
      for (Map.Entry<String, Family> prefix : POST_QUANTUM_PREFIXES.entrySet()) {
        if (key.startsWith(prefix.getKey())) {
          return Optional.of(new PostQuantum(prefix.getValue()));
        }
      }
      for (Map.Entry<String, Family> token : PROVIDER_TOKENS) {
        if (key.contains(token.getKey())) {
          return Optional.of(providerEntry(type, token.getValue(), name.trim()));
        }
      }
      String oid = key.startsWith("OID.") ? key.substring("OID.".length()) : key;
      for (Map.Entry<String, Family> alias : isOid(oid) ? PROVIDER_OIDS : List.<Map.Entry<String, Family>>of()) {
        String known = alias.getKey();
        if (known.endsWith(".") ? oid.startsWith(known) : oid.equals(known)) {
          return Optional.of(providerEntry(type, alias.getValue(), name.trim()));
        }
      }
      if (spellings && type == RequestType.SIGNATURE) {
        Optional<Classification> spelling = classifySignatureSpelling(key, name.trim());
        if (spelling.isPresent()) {
          return spelling;
        }
      }
      if (spellings && type == RequestType.ALGORITHM_PARAMETERS) {
        // Bouncy Castle names its PSS parameters like PSS signatures (SHA256WITHRSAANDMGF1); no other
        // signature spelling names parameters, so only a PSS or post-quantum verdict counts.
        Optional<Classification> spelling = classifySignatureSpelling(key, name.trim())
            .filter(found -> found instanceof PostQuantum
                || found instanceof Vulnerable vulnerable && vulnerable.family() == Family.RSASSA_PSS);
        if (spelling.isPresent()) {
          return spelling;
        }
      }
      if (spellings && type == RequestType.KEY_AGREEMENT) {
        Optional<Classification> spelling = classifyAgreementSpelling(key, name.trim());
        if (spelling.isPresent()) {
          return spelling;
        }
      }
      for (String prefix : NOT_ASYMMETRIC_PREFIXES) {
        if (key.startsWith(prefix)) {
          return Optional.of(new NotAsymmetric());
        }
      }
    }
    return Optional.empty();
  }

  /**
   * The catalog entry for a library class's simple name, spelled exactly as the library declares
   * it, or empty when it is not listed. Loading fails if two sections list the same class.
   */
  static Optional<ClassEntry> classifyClass(String simpleName) {
    return Optional.ofNullable(TABLES.classes().get(simpleName));
  }

  /**
   * Lookup keys with an explicit entry for {@code type}: upper-cased, except TLS protocol, Tink template
   * and SSH signature list names.
   */
  static Set<String> names(RequestType type) {
    return Collections.unmodifiableSet(TABLE.getOrDefault(type, Map.of()).keySet());
  }

  /** Splits a comma-separated property value such as {@code jdk.tls.namedGroups}. */
  static List<String> splitList(String value) {
    return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
  }

  /**
   * A provider signature spelling: digest {@code WITH} algorithm, algorithm {@code WITH} digest, or
   * digest {@code /} algorithm. Either side may be the signature part; a name where neither is a
   * known one stays unclassified.
   */
  private static Optional<Classification> classifySignatureSpelling(String key, String name) {
    int with = key.indexOf("WITH");
    int split = with > 0 ? with : key.indexOf('/');
    int rest = with > 0 ? with + "WITH".length() : split + 1;
    if (split <= 0 || rest >= key.length()) {
      return Optional.empty();
    }
    Optional<Classification> second = signaturePart(key.substring(rest), name);
    Optional<Classification> found = second.isPresent() ? second : signaturePart(key.substring(0, split), name);
    // A post-quantum name that no part starts with (SHA256WITHRSAANDMLDSA) is a composite or a
    // misspelling, never a plain classical signature: leave it unclassified.
    boolean namesPostQuantum = POST_QUANTUM_PREFIXES.keySet().stream().anyMatch(key::contains);
    return namesPostQuantum && found.filter(PostQuantum.class::isInstance).isEmpty() ? Optional.empty() : found;
  }

  private static Optional<Classification> signaturePart(String part, String name) {
    for (Map.Entry<String, Family> prefix : POST_QUANTUM_PREFIXES.entrySet()) {
      if (part.startsWith(prefix.getKey())) {
        return Optional.of(new PostQuantum(prefix.getValue()));
      }
    }
    if (part.startsWith("RSA")) {
      Family family = part.contains("PSS") || part.startsWith("RSAAND") ? Family.RSASSA_PSS : Family.RSA;
      return Optional.of(providerEntry(RequestType.SIGNATURE, family, name));
    }
    for (Map.Entry<String, Family> signature : SIGNATURE_PARTS) {
      if (part.startsWith(signature.getKey())) {
        return Optional.of(providerEntry(RequestType.SIGNATURE, signature.getValue(), name));
      }
    }
    return Optional.empty();
  }

  /**
   * Bouncy Castle's agreement + {@code WITH} + KDF name: the agreement part matches
   * {@link #AGREEMENT_PARTS} exactly and the rest ends in {@code KDF} ({@code KDF}, {@code CKDF},
   * {@code HKDF}). A name that also names a post-quantum algorithm is a composite, not a classical
   * agreement, and stays unclassified.
   */
  private static Optional<Classification> classifyAgreementSpelling(String key, String name) {
    int with = key.indexOf("WITH");
    if (with <= 0 || !key.endsWith("KDF") || with + "WITH".length() >= key.length()
        || POST_QUANTUM_PREFIXES.keySet().stream().anyMatch(key::contains)) {
      return Optional.empty();
    }
    Family family = AGREEMENT_PARTS.get(key.substring(0, with));
    return family == null ? Optional.empty()
        : Optional.of(providerEntry(RequestType.KEY_AGREEMENT, family, name));
  }

  /** Digits and dots only, so an arc never claims a composite spelling that starts with an OID. */
  private static boolean isOid(String name) {
    return !name.isEmpty() && name.chars().allMatch(c -> c == '.' || c >= '0' && c <= '9');
  }

  /**
   * Role follows the request type, and for keys and parameters the family, as the JDK's own rows do:
   * DSA and RSASSA-PSS keys sign, DH and XDH keys agree, RSA and EC keys serve both.
   */
  private static Vulnerable providerEntry(RequestType type, Family family, String name) {
    Role role = switch (type) {
      case SIGNATURE -> Role.SIGNATURE;
      case KEY_AGREEMENT, KEM, CIPHER -> Role.KEY_ESTABLISHMENT;
      default -> switch (family) {
        case DSA, RSASSA_PSS -> Role.SIGNATURE;
        case DH, XDH -> Role.KEY_ESTABLISHMENT;
        default -> Role.KEY_MATERIAL;
      };
    };
    return new Vulnerable(family, role, name);
  }

  /**
   * {@code name} folded the way the catalog folds its keys, for a matcher that compares a written name
   * against a closed list of library names case-insensitively.
   */
  static String folded(String name) {
    return name.toUpperCase(Locale.ROOT);
  }

  private static String key(RequestType type, String name) {
    String trimmed = name.trim();
    if (type == RequestType.TLS_PROTOCOL || type == RequestType.TINK_TEMPLATE_NAME
        || type == RequestType.SSH_SIGNATURE_LIST) {
      // The JDK matches protocol names, Tink template names and JSch signature names exactly and
      // rejects any other spelling.
      return trimmed;
    }
    if (type == RequestType.CIPHER) {
      int slash = trimmed.indexOf('/');
      trimmed = slash < 0 ? trimmed : trimmed.substring(0, slash).trim();
    }
    return trimmed.toUpperCase(Locale.ROOT);
  }

  /**
   * TLS 1.2 and older suites name their key exchange between the {@code TLS_}/{@code SSL_} prefix and
   * {@code _WITH_}; TLS 1.3 suites have no {@code _WITH_} and leave key exchange to named groups.
   */
  private static Classification classifySuite(String suite) {
    String upper = suite.trim().toUpperCase(Locale.ROOT);
    int with = upper.indexOf("_WITH_");
    if (with < 0 || !(upper.startsWith("TLS_") || upper.startsWith("SSL_"))) {
      return new NotAsymmetric();
    }
    String exchange = upper.substring(4, with).split("_", 2)[0];
    Family family = SUITE_KEY_EXCHANGE.get(exchange);
    return family == null
        ? new NotAsymmetric()
        : new Vulnerable(family, Role.KEY_ESTABLISHMENT, suite.trim());
  }

  private static Tables load() {
    Map<RequestType, Map<String, Classification>> table = new EnumMap<>(RequestType.class);
    Map<String, ClassEntry> classes = new HashMap<>();
    List<String> lines;
    try (InputStream in = Objects.requireNonNull(PqcCatalog.class.getResourceAsStream(RESOURCE),
            "missing resource " + RESOURCE);
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      lines = reader.lines().toList();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + RESOURCE, e);
    }
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      if (!line.isBlank() && !line.startsWith("#")) {
        addRow(table, classes, line, i + 1);
      }
    }
    Map<RequestType, Map<String, Classification>> frozen = new EnumMap<>(RequestType.class);
    table.forEach((type, entries) -> frozen.put(type, Map.copyOf(entries)));
    return new Tables(Collections.unmodifiableMap(frozen), Map.copyOf(classes));
  }

  private static void addRow(Map<RequestType, Map<String, Classification>> table,
      Map<String, ClassEntry> classes, String line, int lineNumber) {
    String[] columns = line.split("\t");
    if (columns.length != 5) {
      throw new IllegalStateException(RESOURCE + ":" + lineNumber + " needs 5 tab-separated columns");
    }
    RequestType type = RequestType.valueOf(columns[0]);
    String[] names = columns[4].split(",");
    Classification classification = switch (columns[1]) {
      case "VULNERABLE" -> new Vulnerable(Family.valueOf(columns[2]), Role.valueOf(columns[3]), names[0]);
      case "POST_QUANTUM" -> new PostQuantum(Family.valueOf(columns[2]));
      case "NOT_ASYMMETRIC" -> new NotAsymmetric();
      default -> throw new IllegalStateException(RESOURCE + ":" + lineNumber + " unknown class "
          + columns[1]);
    };
    if (CLASS_TYPES.contains(type)) {
      for (String name : names) {
        if (classes.putIfAbsent(name.trim(), new ClassEntry(type, classification)) != null) {
          throw new IllegalStateException(RESOURCE + ":" + lineNumber + " duplicates class " + name);
        }
      }
      return;
    }
    Map<String, Classification> entries = table.computeIfAbsent(type, t -> new HashMap<>());
    for (String name : names) {
      if (entries.putIfAbsent(key(type, name), classification) != null) {
        throw new IllegalStateException(RESOURCE + ":" + lineNumber + " duplicates " + type + " " + name);
      }
    }
  }
}
