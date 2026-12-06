package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.codekoll.rules.pqc.Classification.NotAsymmetric;
import io.codekoll.rules.pqc.Classification.PostQuantum;
import io.codekoll.rules.pqc.Classification.Vulnerable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PqcCatalogTest {

  private static Classification classify(RequestType type, String name) {
    return PqcCatalog.classify(type, name)
        .orElseThrow(() -> new AssertionError(type + " " + name + " is unclassified"));
  }

  private static Vulnerable vulnerable(RequestType type, String name) {
    return assertInstanceOf(Vulnerable.class, classify(type, name), type + " " + name);
  }

  @Test
  void lookupIgnoresCase() {
    assertEquals("SHA256withECDSA",
        vulnerable(RequestType.SIGNATURE, "sha256withecdsa").canonicalName());
  }

  /**
   * Third-party provider signature spellings, read with javap from Conscrypt 2.5.2's OpenSSLProvider and
   * Bouncy Castle 1.87, which builds digest + WITH/with/With/"/" + algorithm at run time (#150).
   */
  @Test
  void providerSignatureSpellingsClassifyByTheirSignaturePart() {
    Map<String, Family> expected = new LinkedHashMap<>();
    expected.put("SHA256withRSA/PSS", Family.RSASSA_PSS);
    expected.put("SHA256withRSAandMGF1", Family.RSASSA_PSS);
    expected.put("SHA3-256WITHRSAANDMGF1", Family.RSASSA_PSS);
    expected.put("NONEWITHRSASSA-PSS", Family.RSASSA_PSS);
    expected.put("SHA256withRSAEncryption", Family.RSA);
    expected.put("RIPEMD160WithRSA/ISO9796-2", Family.RSA);
    expected.put("RIPEMD160WITHRSA", Family.RSA);
    expected.put("SHA256/RSA", Family.RSA);
    expected.put("ECDSAwithSHA1", Family.EC);
    expected.put("SHA256WITHDETECDSA", Family.EC);
    expected.put("SHA256WITHCVC-ECDSA", Family.EC);
    expected.put("RIPEMD160withECDSA", Family.EC);
    expected.put("SHA256/ECDSA", Family.EC);
    expected.put("1.3.14.3.2.26with1.2.840.10040.4.1", Family.DSA);
    expected.put("SHA3-256WITHDDSA", Family.DSA);
    expected.put("SHA256WITHECDDSA", Family.EC);
    expected.put("SHA256WITHECNR", Family.EC);
    expected.put("SHA256WITHDETDSA", Family.DSA);
    expected.put("SHA256WITHRSAANDSHAKE128", Family.RSASSA_PSS);
    expected.put("2.16.840.1.101.3.4.2.1with1.2.840.113549.1.1.10", Family.RSASSA_PSS);
    expected.put("2.16.840.1.101.3.4.2.1with1.2.840.113549.1.1.1", Family.RSA);
    expected.put("2.16.840.1.101.3.4.2.1with1.2.840.10045.2.1", Family.EC);
    expected.put("2.16.840.1.101.3.4.2.1with1.2.840.113549.1.1.11", Family.RSA);
    expected.put("1.3.14.3.2.26with1.2.840.10040.4.3", Family.DSA);
    expected.forEach((name, family) -> {
      Vulnerable entry = vulnerable(RequestType.SIGNATURE, name);
      assertEquals(family, entry.family(), name);
      assertEquals(Role.SIGNATURE, entry.role(), name);
      assertEquals(name, entry.canonicalName(), name);
    });
    // ECDSAWITHMLDSA65: the second part is read first, so the post-quantum part decides.
    for (String postQuantum : List.of("SHA512WITHMLDSA65", "SHA256WITHXMSS", "HASHWITHSLHDSA", "ECDSAWITHMLDSA65")) {
      assertInstanceOf(PostQuantum.class, classify(RequestType.SIGNATURE, postQuantum), postQuantum);
    }
    // A classical part beside a post-quantum name that no part starts with is a composite or a
    // misspelling, not a classical signature: unclassified, never reported.
    for (String unknown : List.of("SHA256WITHFOO", "RSAWITH", "ECDSA/", "WITHRSA", "SHA256/FOO",
        "SHA256WITHRSAANDMLDSA", "SHA256withRSA+Dilithium2", "SHA256WITHECDSA-MLDSA65")) {
      assertTrue(PqcCatalog.classify(RequestType.SIGNATURE, unknown).isEmpty(), unknown);
    }
    // The grammar is the Signature section's: a key agreement spelling is not a signature.
    assertTrue(PqcCatalog.classify(RequestType.KEY_AGREEMENT, "FOOWITHRSA").isEmpty());
    // And the JDK completeness gate does not see it, so a new JDK name still needs a row.
    assertTrue(PqcCatalog.classifyListed(RequestType.SIGNATURE, "SHA256withRSA/PSS").isEmpty());
    assertEquals(PqcCatalog.classify(RequestType.SIGNATURE, "SHA256withECDSA"),
        PqcCatalog.classifyListed(RequestType.SIGNATURE, "SHA256withECDSA"));
  }

  /**
   * Bouncy Castle 1.87's signature names with no digest part, and its DSTU 4145 and hyphenated GOST
   * spellings, read with javap from its Mappings classes (#150).
   */
  @Test
  void bouncyCastleBareAndRegionalSignatureNamesClassify() {
    Map<String, Family> expected = new LinkedHashMap<>();
    for (String name : List.of("ECDSA", "DETECDSA", "ECDDSA", "DSTU4145", "DSTU-4145", "DSTU-4145-2002",
        "GOST3411WITHDSTU4145LE", "ECGOST-3410", "GOST-3410-2001", "NONEWITHGOST-3410-2001", "GOST-3410-2012-256",
        "GOST-3410-2018-512")) {
      expected.put(name, Family.EC);
    }
    for (String name : List.of("DDSA", "DETDSA", "GOST-3410", "GOST-3410-94")) {
      expected.put(name, Family.DSA);
    }
    expected.put("RSA", Family.RSA);
    expected.put("RAWRSA", Family.RSA);
    expected.put("RSAPSS", Family.RSASSA_PSS);
    expected.put("RAWRSAPSS", Family.RSASSA_PSS);
    expected.put("RAWRSASSA-PSS", Family.RSASSA_PSS);
    expected.forEach((name, family) -> {
      Vulnerable entry = vulnerable(RequestType.SIGNATURE, name);
      assertEquals(family, entry.family(), name);
      assertEquals(Role.SIGNATURE, entry.role(), name);
    });
    // The regional families are tokens, so a key pair generator of the same name is key material,
    // and the role follows the request type.
    assertEquals(Family.EC, vulnerable(RequestType.KEY_PAIR_GENERATOR, "DSTU4145").family());
    assertEquals(Family.EC, vulnerable(RequestType.KEY_PAIR_GENERATOR, "ECGOST-3410").family());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_AGREEMENT, "GOST-3410-2001").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.KEY_PAIR_GENERATOR, "GOST-3410").role());
    // Bouncy Castle's EC key pair generators and factories by algorithm: KeyPairGenerator.getInstance("ECDSA", "BC").
    for (RequestType type : List.of(RequestType.KEY_PAIR_GENERATOR, RequestType.KEY_FACTORY)) {
      assertEquals(Family.EC, vulnerable(type, "ECDSA").family());
      assertEquals(Family.EC, vulnerable(type, "ECDH").family());
    }
  }

  /**
   * Bouncy Castle 1.87's key agreements with a KDF, IES ciphers and PSS parameter names, read with javap
   * from its DH, EC, EdEC and RSA Mappings classes (#150).
   */
  @Test
  void bouncyCastleAgreementCipherAndParameterNamesClassify() {
    Map<String, Family> agreements = new LinkedHashMap<>();
    agreements.put("ECDHWITHSHA256KDF", Family.EC);
    agreements.put("ECDHWITHSHA384HKDF", Family.EC);
    agreements.put("ECKAEGWITHSHA256KDF", Family.EC);
    agreements.put("DHWITHSHA256KDF", Family.DH);
    agreements.put("DHUWITHSHA1CKDF", Family.DH);
    agreements.put("MQVWITHSHA256KDF", Family.DH);
    agreements.put("X25519WITHSHA256CKDF", Family.XDH);
    agreements.put("X25519UWITHSHA256KDF", Family.XDH);
    agreements.put("X448withSHA512HKDF", Family.XDH);
    agreements.put("XDHwithSHA256HKDF", Family.XDH);
    agreements.put("X448UWITHSHA512KDF", Family.XDH);
    agreements.forEach((name, family) -> {
      Vulnerable entry = vulnerable(RequestType.KEY_AGREEMENT, name);
      assertEquals(family, entry.family(), name);
      assertEquals(Role.KEY_ESTABLISHMENT, entry.role(), name);
      assertEquals(name, entry.canonicalName(), name);
    });
    // The agreement part matches exactly, the tail must be a KDF, and a post-quantum name anywhere
    // leaves the name unclassified, as the signature grammar does.
    for (String unknown : List.of("FOOWITHSHA256KDF", "ECDHWITH", "NH", "DHXWITHSHA256KDF", "X25519WITHMLKEM768",
        "ECDHWITHSHA256KDFANDMLKEM768", "ECDHWITHSHA256", "X25519WITHML-KEM-768KDF")) {
      assertTrue(PqcCatalog.classify(RequestType.KEY_AGREEMENT, unknown).isEmpty(), unknown);
    }
    // Like the signature grammar, the completeness gate does not see the agreement one.
    assertTrue(PqcCatalog.classifyListed(RequestType.KEY_AGREEMENT, "ECDHWITHSHA256KDF").isEmpty());

    Map<String, Family> ciphers = new LinkedHashMap<>();
    ciphers.put("IES", Family.DH);
    ciphers.put("IESWITHAES-CBC", Family.DH);
    ciphers.put("IESwithAES-CBC", Family.DH);
    ciphers.put("IESWITHDESEDE-CBC", Family.DH);
    ciphers.put("DHIESwithAES-CBC", Family.DH);
    ciphers.put("XIES", Family.XDH);
    ciphers.put("XIESwithSHA256andAES-CBC", Family.XDH);
    ciphers.put("RSA-KTS-KEM-KWS", Family.RSA);
    ciphers.put("ETSIKEMWITHSHA256", Family.EC);
    ciphers.forEach((name, family) -> {
      Vulnerable entry = vulnerable(RequestType.CIPHER, name);
      assertEquals(family, entry.family(), name);
      assertEquals(Role.KEY_ESTABLISHMENT, entry.role(), name);
    });
    for (String unknown : List.of("BIKE", "HQC128", "XWING")) {
      assertTrue(PqcCatalog.classify(RequestType.CIPHER, unknown).isEmpty(), unknown);
    }

    for (String name : List.of("SHA256WITHRSAANDMGF1", "NONEWITHRSAPSS", "SHA256withRSA/PSS", "RSAPSS", "RAWRSAPSS")) {
      Vulnerable entry = vulnerable(RequestType.ALGORITHM_PARAMETERS, name);
      assertEquals(Family.RSASSA_PSS, entry.family(), name);
      assertEquals(Role.SIGNATURE, entry.role(), name);
    }
    // Only PSS parameters take the signature grammar's verdict; IES parameters are shared by the DH,
    // EC and XDH IES ciphers, so no one family fits.
    for (String unknown : List.of("SHA256WITHECDSA", "SHA256withRSA", "IES")) {
      assertTrue(PqcCatalog.classify(RequestType.ALGORITHM_PARAMETERS, unknown).isEmpty(), unknown);
    }
  }

  /**
   * Bouncy Castle 1.87's last classical textual JCA names (its OID aliases are not covered yet): EdDSA
   * parameters (edec.AlgorithmParametersSpi) and the ECDH generator it also registers as ECDHWITHSHA1KDF
   * (ec.KeyPairGeneratorSpi$ECDH), read with javap (#150).
   */
  @Test
  void bouncyCastleEdDsaParametersAndKdfGeneratorClassify() {
    for (String name : List.of("ED25519", "ED448", "1.3.101.112", "OID.1.3.101.113")) {
      Vulnerable entry = vulnerable(RequestType.ALGORITHM_PARAMETERS, name);
      assertEquals(Family.EDDSA, entry.family(), name);
      assertEquals(Role.SIGNATURE, entry.role(), name);
    }
    Vulnerable generator = vulnerable(RequestType.KEY_PAIR_GENERATOR, "ECDHWITHSHA1KDF");
    assertEquals(Family.EC, generator.family());
    assertEquals(Role.KEY_MATERIAL, generator.role());
    // Only the generator name exists; the agreement grammar stays a KeyAgreement grammar.
    assertTrue(PqcCatalog.classify(RequestType.KEY_PAIR_GENERATOR, "ECDHWITHSHA256KDF").isEmpty());
    // CONTEXT parameters carry the context string of ML-DSA, SLH-DSA and composite signatures.
    assertTrue(PqcCatalog.classify(RequestType.ALGORITHM_PARAMETERS, "CONTEXT").isEmpty());
  }

  /**
   * Bouncy Castle 1.87's run-time OID aliases of classical algorithms, read with javap from its
   * asymmetric Mappings classes (#150): exact OIDs, or whole arcs that hold only classical algorithms.
   */
  @Test
  void bouncyCastleOidAliasesClassify() {
    List<Object[]> cases = List.of(
        new Object[] {RequestType.KEY_PAIR_GENERATOR, "1.3.133.16.840.63.0.2", Family.EC},
        new Object[] {RequestType.KEY_FACTORY, "OID.1.3.132.1.14.3", Family.EC},
        new Object[] {RequestType.KEY_AGREEMENT, "1.3.132.1.15.0", Family.EC},
        new Object[] {RequestType.KEY_AGREEMENT, "0.4.0.127.0.7.1.1.5.1.1.6", Family.EC},
        new Object[] {RequestType.KEY_AGREEMENT, "1.2.840.113549.1.9.16.3.5", Family.DH},
        new Object[] {RequestType.KEY_AGREEMENT, "1.2.840.113549.1.9.16.3.20", Family.XDH},
        new Object[] {RequestType.KEY_AGREEMENT, "1.2.156.10197.1.301.2", Family.EC},
        new Object[] {RequestType.KEY_AGREEMENT, "1.2.156.10197.1.302.2", Family.PAIRING},
        new Object[] {RequestType.KEY_AGREEMENT, "1.2.643.2.2.96", Family.EC},
        new Object[] {RequestType.KEY_AGREEMENT, "1.2.643.7.1.1.6.2", Family.EC},
        new Object[] {RequestType.KEY_FACTORY, "1.2.840.10046.2.1", Family.DH},
        new Object[] {RequestType.KEY_FACTORY, "1.2.804.2.1.1.1.1.3.1.1.1.1", Family.EC},
        new Object[] {RequestType.KEY_PAIR_GENERATOR, "1.3.14.7.2.1.1", Family.DH},
        new Object[] {RequestType.KEY_PAIR_GENERATOR, "1.2.643.2.2.20", Family.DSA},
        new Object[] {RequestType.KEY_PAIR_GENERATOR, "1.2.643.7.1.1.1.2", Family.EC},
        new Object[] {RequestType.KEY_PAIR_GENERATOR, "2.5.8.1.1", Family.RSA},
        new Object[] {RequestType.ALGORITHM_PARAMETERS, "2.5.8.1.1", Family.RSA},
        new Object[] {RequestType.ALGORITHM_PARAMETER_GENERATOR, "OID.1.2.643.2.2.20", Family.DSA},
        new Object[] {RequestType.CIPHER, "1.2.840.113549.1.1.1", Family.RSA},
        new Object[] {RequestType.CIPHER, "1.0.18033.2.2.4", Family.RSA},
        new Object[] {RequestType.CIPHER, "1.2.840.113549.1.9.16.3.14", Family.RSA},
        new Object[] {RequestType.CIPHER, "1.2.156.10197.1.301.3.2.11", Family.EC},
        new Object[] {RequestType.CIPHER, "1.2.156.10197.1.302.3", Family.PAIRING},
        new Object[] {RequestType.SIGNATURE, "1.2.840.113549.1.1.3", Family.RSA},
        new Object[] {RequestType.SIGNATURE, "1.3.36.3.3.1.4", Family.RSA},
        new Object[] {RequestType.SIGNATURE, "1.3.36.3.3.2.2", Family.EC},
        new Object[] {RequestType.SIGNATURE, "1.3.6.1.5.5.7.6.31", Family.RSASSA_PSS},
        new Object[] {RequestType.SIGNATURE, "1.3.6.1.5.5.7.6.32", Family.EC},
        new Object[] {RequestType.SIGNATURE, "0.4.0.127.0.7.2.2.2.2.5", Family.EC},
        new Object[] {RequestType.SIGNATURE, "0.4.0.127.0.7.1.1.4.1.11", Family.EC},
        new Object[] {RequestType.SIGNATURE, "1.2.643.2.2.3", Family.EC},
        new Object[] {RequestType.SIGNATURE, "1.2.643.2.2.4", Family.DSA},
        new Object[] {RequestType.SIGNATURE, "1.2.643.7.1.1.3.3", Family.EC},
        new Object[] {RequestType.SIGNATURE, "1.2.156.10197.1.501", Family.EC},
        new Object[] {RequestType.SIGNATURE, "1.2.156.10197.1.302.1", Family.PAIRING});
    for (Object[] c : cases) {
      RequestType type = (RequestType) c[0];
      String oid = (String) c[1];
      Vulnerable entry = vulnerable(type, oid);
      assertEquals(c[2], entry.family(), oid);
      assertEquals(oid, entry.canonicalName(), oid);
    }
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_AGREEMENT, "1.3.132.1.11.1").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.SIGNATURE, "1.3.36.3.3.2.1").role());
    assertEquals(Role.KEY_MATERIAL, vulnerable(RequestType.KEY_FACTORY, "1.3.132.1.11.1").role());
    // A key of a family the JDK's own rows give one role keeps that role through a provider name.
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_FACTORY, "1.2.840.10046.2.1").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_PAIR_GENERATOR, "1.3.14.7.2.1.1").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_PAIR_GENERATOR, "ElGamal").role());
    assertEquals(Role.KEY_ESTABLISHMENT,
        vulnerable(RequestType.ALGORITHM_PARAMETER_GENERATOR, "OID.1.3.14.7.2.1.1").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.KEY_PAIR_GENERATOR, "1.2.643.2.2.20").role());
    // The RSASSA-PSS OID goes ahead of the PKCS #1 arc.
    Vulnerable pss = vulnerable(RequestType.ALGORITHM_PARAMETER_GENERATOR, "1.2.840.113549.1.1.10");
    assertEquals(Family.RSASSA_PSS, pss.family());
    assertEquals(Role.SIGNATURE, pss.role());
    // An arc matches only a name made of OID digits: a composite spelling keeps its post-quantum verdict.
    assertTrue(PqcCatalog.classify(RequestType.SIGNATURE, "1.3.132.1.11.1WITHML-KEM").orElseThrow()
        instanceof PostQuantum);
    // The OAEP parameter OID is padding like OAEP, while the same OID as a Cipher is RSA.
    assertEquals(PqcCatalog.classify(RequestType.ALGORITHM_PARAMETERS, "OAEP"),
        PqcCatalog.classify(RequestType.ALGORITHM_PARAMETERS, "OID.1.2.840.113549.1.1.7"));
    assertEquals(Family.RSA, vulnerable(RequestType.CIPHER, "1.2.840.113549.1.1.7").family());
    // HSS/LMS keeps its JDK post-quantum row.
    assertTrue(PqcCatalog.classify(RequestType.SIGNATURE, "1.2.840.113549.1.9.16.3.17").orElseThrow()
        instanceof PostQuantum);
    // Arcs end at a dot and exact OIDs match whole. Mixed arcs stay unclassified past their listed OIDs:
    // composite ML-DSA under PKIX, a GOST digest, GOST 2012's digest arc, the EAC RSA arc, the SM2
    // curve and an SM4 mode.
    for (String unknown : List.of("1.3.132.1.110", "2.5.8.1.10", "1.3.6.1.5.5.7.6.37", "1.2.643.2.2.9",
        "1.2.840.113549.1.9.16.3.50", "1.2.643.7.1.1.2.2", "0.4.0.127.0.7.2.2.2.1.2", "1.2.156.10197.1.301",
        "1.2.156.10197.1.104.2")) {
      assertTrue(PqcCatalog.classify(RequestType.SIGNATURE, unknown).isEmpty(), unknown);
      assertTrue(PqcCatalog.classify(RequestType.KEY_AGREEMENT, unknown).isEmpty(), unknown);
    }
  }

  /** Tink names classify by section; the post-quantum ones stay silent (#150). */
  @Test
  void tinkNamesClassifyBySection() {
    assertEquals(Family.EC, vulnerable(RequestType.TINK_SIGNATURE, "ECDSA_P256").family());
    assertEquals(Family.EC, vulnerable(RequestType.TINK_SIGNATURE, "EcdsaSignKeyManager").family());
    assertEquals(Family.RSASSA_PSS,
        vulnerable(RequestType.TINK_JWT_SIGNATURE, "JwtRsaSsaPssParameters").family());
    assertEquals(Role.KEY_ESTABLISHMENT,
        vulnerable(RequestType.TINK_HYBRID, "DHKEM_X25519_HKDF_SHA256").role());
    assertInstanceOf(PostQuantum.class, classify(RequestType.TINK_HYBRID, "X_WING"));
    assertInstanceOf(PostQuantum.class, classify(RequestType.TINK_SIGNATURE, "CompositeMlDsaParameters"));
  }

  /** SSHD constants classify by enum; its post-quantum key exchanges stay silent (#150). */
  @Test
  void sshdConstantsClassifyByEnum() {
    assertEquals(Family.DH, vulnerable(RequestType.SSH_KEX, "dhg14_256").family());
    assertEquals(Family.XDH, vulnerable(RequestType.SSH_KEX, "curve25519_libssh").family());
    assertEquals(Family.EDDSA, vulnerable(RequestType.SSH_SIGNATURE, "sk_ssh_ed25519").family());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.SSH_SIGNATURE, "rsaSHA512_cert").role());
    assertInstanceOf(PostQuantum.class, classify(RequestType.SSH_KEX, "mlkem1024nistp384"));
    assertInstanceOf(PostQuantum.class, classify(RequestType.SSH_KEX, "sntrup761x25519_openssh"));
  }

  /** OpenPGP ids and generators carry the role that picks their rule (#150). */
  @Test
  void openPgpNamesCarryTheirUse() {
    assertEquals(Role.KEY_MATERIAL, vulnerable(RequestType.OPENPGP, "RSA_GENERAL").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.OPENPGP, "EC").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.OPENPGP, "compositeRSAKey").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.OPENPGP, "EDDSA_LEGACY").role());
    assertEquals(Family.DH, vulnerable(RequestType.OPENPGP, "ELGAMAL_GENERAL").family());
    assertInstanceOf(PostQuantum.class, classify(RequestType.OPENPGP, "slhDsaShake256sMlKem1024X448Key"));
    // Reserved ids with no algorithm stay unclassified, so silent.
    assertTrue(PqcCatalog.classify(RequestType.OPENPGP, "AEDH").isEmpty());
  }

  /** The Bouncy Castle classes without a drop-in post-quantum replacement (#150). */
  @Test
  void bouncyCastleLeftoversClassify() {
    assertEquals(Family.PAIRING, libraryClass(RequestType.SIGNER_CLASS, "BLSSigner").family());
    assertEquals(Family.PAIRING, libraryClass(RequestType.KEM_CLASS, "SAKKEKEMSGenerator").family());
    assertEquals(Family.EC, libraryClass(RequestType.SIGNER_CLASS, "BIP340Signer").family());
    assertEquals(Role.SIGNATURE, libraryClass(RequestType.CIPHER_CLASS, "RSABlindingEngine").role());
    assertEquals(Family.DH, libraryClass(RequestType.CIPHER_CLASS, "CramerShoupCoreEngine").family());
    assertEquals(Role.KEY_ESTABLISHMENT,
        libraryClass(RequestType.KEY_PAIR_CLASS, "SM9EncMasterKeyPairGenerator").role());
  }

  /**
   * CK-PQC-KEY-EXCHANGE reports a cipher class with role KEY_ESTABLISHMENT and CK-PQC-SIGNATURE one
   * with role SIGNATURE; a row with any other role would be reported by neither.
   */
  @Test
  void everyCipherClassRowHasAReportedRole() throws Exception {
    try (var in = PqcCatalog.class.getResourceAsStream("pqc-catalog.tsv")) {
      String text = new String(java.util.Objects.requireNonNull(in).readAllBytes(),
          java.nio.charset.StandardCharsets.UTF_8);
      text.lines().filter(line -> line.startsWith("CIPHER_CLASS\tVULNERABLE\t")).forEach(line -> {
        String role = line.split("\t")[3];
        assertTrue(role.equals("KEY_ESTABLISHMENT") || role.equals("SIGNATURE"), line);
      });
    }
  }

  /** A library class row: its section and classification, looked up by exact simple name. */
  private static Vulnerable libraryClass(RequestType section, String name) {
    var entry = PqcCatalog.classifyClass(name).orElseThrow(() -> new AssertionError(name + " is unclassified"));
    assertEquals(section, entry.type(), name);
    return assertInstanceOf(Vulnerable.class, entry.classification(), name);
  }

  /** JSch wire names and key type ids (#150). */
  @Test
  void jschNamesClassify() {
    assertEquals(Family.DH,
        vulnerable(RequestType.SSH_KEX_LIST, "diffie-hellman-group-exchange-sha512@ssh.com").family());
    assertEquals(Family.XDH, vulnerable(RequestType.SSH_KEX_LIST, "curve448-sha512").family());
    assertInstanceOf(PostQuantum.class, classify(RequestType.SSH_KEX_LIST, "sntrup761x25519-sha512@openssh.com"));
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.JSCH_KEY_TYPE, "ED448").role());
    assertTrue(PqcCatalog.classify(RequestType.JSCH_KEY_TYPE, "UNKNOWN").isEmpty());
  }

  /**
   * Every signature name JSch 2.28.9 maps to a signature class and every OpenSSH certificate type it
   * knows (read with javap) is classical; JSch compares them exactly.
   */
  @Test
  void jschSignatureNamesClassifyExactly() {
    Map<String, Family> names = new LinkedHashMap<>();
    for (String name : List.of("ssh-rsa", "rsa-sha2-256", "rsa-sha2-512", "ssh-rsa-sha224@ssh.com",
        "ssh-rsa-sha256@ssh.com", "ssh-rsa-sha384@ssh.com", "ssh-rsa-sha512@ssh.com", "ssh-rsa-cert-v01@openssh.com",
        "rsa-sha2-256-cert-v01@openssh.com", "rsa-sha2-512-cert-v01@openssh.com")) {
      names.put(name, Family.RSA);
    }
    names.put("ssh-dss", Family.DSA);
    names.put("ssh-dss-cert-v01@openssh.com", Family.DSA);
    for (String curve : List.of("nistp256", "nistp384", "nistp521")) {
      names.put("ecdsa-sha2-" + curve, Family.EC);
      names.put("ecdsa-sha2-" + curve + "-cert-v01@openssh.com", Family.EC);
    }
    for (String name : List.of("ssh-ed25519", "ssh-ed448", "ssh-ed25519-cert-v01@openssh.com",
        "ssh-ed448-cert-v01@openssh.com")) {
      names.put(name, Family.EDDSA);
    }
    assertEquals(22, names.size());
    names.forEach((name, family) -> {
      Vulnerable entry = vulnerable(RequestType.SSH_SIGNATURE_LIST, name);
      assertEquals(family, entry.family(), name);
      assertEquals(Role.SIGNATURE, entry.role(), name);
    });
    assertTrue(PqcCatalog.classify(RequestType.SSH_SIGNATURE_LIST, "SSH-RSA").isEmpty());
    assertTrue(PqcCatalog.classify(RequestType.SSH_SIGNATURE_LIST, "sk-ssh-ed25519@openssh.com").isEmpty());
  }

  /**
   * The SSHD sections list each constant's wire name beside it (read with javap from 2.20.1), resolved
   * ignoring case as SSHD does; a name only JSch knows names no SSHD factory.
   */
  @Test
  void sshdWireNamesClassify() {
    assertEquals(Family.XDH, vulnerable(RequestType.SSH_KEX, "CURVE25519-SHA256").family());
    assertInstanceOf(PostQuantum.class, classify(RequestType.SSH_KEX, "mlkem768x25519-sha256"));
    assertTrue(PqcCatalog.classify(RequestType.SSH_KEX, "diffie-hellman-group14-sha256@ssh.com").isEmpty());
    assertEquals(Family.EC, vulnerable(RequestType.SSH_SIGNATURE, "sk-ecdsa-sha2-nistp256@openssh.com").family());
    assertEquals(Family.RSA, vulnerable(RequestType.SSH_SIGNATURE, "rsa-sha2-512-cert-v01@openssh.com").family());
    assertTrue(PqcCatalog.classify(RequestType.SSH_SIGNATURE, "ssh-ed448").isEmpty());
    assertTrue(PqcCatalog.classify(RequestType.SSH_SIGNATURE, "ssh-rsa-sha256@ssh.com").isEmpty());
    assertTrue(PqcCatalog.classify(RequestType.SSH_SIGNATURE_LIST, "sk-ssh-ed25519@openssh.com").isEmpty());
  }

  /** Tink's subtle primitives (read with javap from 1.24.0), each in the section and family it names. */
  @Test
  void tinkSubtleClassesClassify() {
    Map<String, Family> signatures = new LinkedHashMap<>();
    for (String name : List.of("EcdsaSignJce", "EcdsaVerifyJce", "EcdsaSigner", "EcdsaVerifier")) {
      signatures.put(name, Family.EC);
    }
    for (String name : List.of("Ed25519Sign", "Ed25519Verify", "Ed25519Signer", "Ed25519Verifier")) {
      signatures.put(name, Family.EDDSA);
    }
    for (String name : List.of("RsaSsaPkcs1SignJce", "RsaSsaPkcs1VerifyJce", "RsaSsaPkcs1Signer",
        "RsaSsaPkcs1Verifier")) {
      signatures.put(name, Family.RSA);
    }
    for (String name : List.of("RsaSsaPssSignJce", "RsaSsaPssVerifyJce", "RsaSsaPssSigner", "RsaSsaPssVerifier")) {
      signatures.put(name, Family.RSASSA_PSS);
    }
    signatures.forEach((name, family) -> assertEquals(family,
        vulnerable(RequestType.TINK_SIGNATURE, name).family(), name));
    for (String name : List.of("EciesAeadHkdfHybridEncrypt", "EciesAeadHkdfHybridDecrypt", "EciesHkdfSenderKem",
        "EciesHkdfRecipientKem", "EciesEncrypt", "EciesDecrypt")) {
      assertEquals(Family.EC, vulnerable(RequestType.TINK_HYBRID, name).family(), name);
    }
    for (String name : List.of("RsaKemHybridEncrypt", "RsaKemHybridDecrypt")) {
      assertEquals(Family.RSA, vulnerable(RequestType.TINK_HYBRID, name).family(), name);
    }
    Map<String, Family> jwt = Map.of("JwtEcdsaPublicKeySign", Family.EC, "JwtEcdsaPublicKeyVerify", Family.EC,
        "JwtRsaSsaPkcs1PublicKeySign", Family.RSA, "JwtRsaSsaPkcs1PublicKeyVerify", Family.RSA,
        "JwtRsaSsaPssPublicKeySign", Family.RSASSA_PSS, "JwtRsaSsaPssPublicKeyVerify", Family.RSASSA_PSS);
    jwt.forEach((name, family) -> assertEquals(family,
        vulnerable(RequestType.TINK_JWT_SIGNATURE, name).family(), name));
  }

  /** The JDK rejects a protocol name in any other case, so the catalog does not guess either. */
  @Test
  void tlsProtocolNamesMatchExactly() {
    assertInstanceOf(PostQuantum.class, classify(RequestType.TLS_PROTOCOL, "TLSv1.3"));
    assertEquals("TLSv1.2", vulnerable(RequestType.TLS_PROTOCOL, "TLSv1.2").canonicalName());
    assertInstanceOf(NotAsymmetric.class, classify(RequestType.TLS_PROTOCOL, "DTLSv1.2"));
    assertTrue(PqcCatalog.classify(RequestType.TLS_PROTOCOL, "tlsv1.2").isEmpty());
    assertTrue(PqcCatalog.classify(RequestType.TLS_PROTOCOL, "TLSv1.4").isEmpty());
  }

  /** Tink looks a template name up exactly and throws on any other spelling (#150). */
  @Test
  void tinkTemplateNamesMatchExactly() {
    assertEquals(Family.EDDSA, vulnerable(RequestType.TINK_TEMPLATE_NAME, "ED25519WithRawOutput").family());
    assertInstanceOf(PostQuantum.class, classify(RequestType.TINK_TEMPLATE_NAME, "ML_DSA_65"));
    assertTrue(PqcCatalog.classify(RequestType.TINK_TEMPLATE_NAME, "ED25519WITHRAWOUTPUT").isEmpty());
    assertTrue(PqcCatalog.classify(RequestType.TINK_TEMPLATE_NAME, "ecdsa_p256").isEmpty());
    assertTrue(PqcCatalog.classify(RequestType.TINK_TEMPLATE_NAME, "AES128_GCM").isEmpty());
  }

  @Test
  void aliasesAndOidsResolveToTheirCanonicalEntry() {
    assertEquals("SHA1withDSA", vulnerable(RequestType.SIGNATURE, "DSS").canonicalName());
    assertEquals("NONEwithDSA", vulnerable(RequestType.SIGNATURE, "RawDSA").canonicalName());
    assertEquals("SHA1withDSA", vulnerable(RequestType.SIGNATURE, "SHAwithDSA").canonicalName());
    assertEquals("RSASSA-PSS", vulnerable(RequestType.SIGNATURE, "PSS").canonicalName());
    assertEquals("SHA1withRSA", vulnerable(RequestType.SIGNATURE, "1.3.14.3.2.29").canonicalName());
    assertEquals("SHA256withECDSA",
        vulnerable(RequestType.SIGNATURE, "OID.1.2.840.10045.4.3.2").canonicalName());
    assertEquals("EC", vulnerable(RequestType.KEY_PAIR_GENERATOR, "EllipticCurve").canonicalName());
    assertEquals("DiffieHellman", vulnerable(RequestType.KEY_AGREEMENT, "DH").canonicalName());
    assertEquals("X25519", vulnerable(RequestType.KEY_AGREEMENT, "1.3.101.110").canonicalName());
  }

  @Test
  void cipherLookupUsesTheFirstTransformationSegment() {
    Vulnerable rsa = vulnerable(RequestType.CIPHER, "RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
    assertEquals(Family.RSA, rsa.family());
    assertEquals(Role.KEY_ESTABLISHMENT, rsa.role());
  }

  @Test
  void classicalKemAndHpkeAreKeyEstablishment() {
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEM, "DHKEM").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.CIPHER, "HPKE").role());
  }

  @Test
  void postQuantumNamesAndOidsAreSafe() {
    assertInstanceOf(PostQuantum.class, classify(RequestType.KEM, "ML-KEM-768"));
    assertInstanceOf(PostQuantum.class, classify(RequestType.KEM, "2.16.840.1.101.3.4.4.2"));
    assertInstanceOf(PostQuantum.class, classify(RequestType.SIGNATURE, "ML-DSA-65"));
    assertInstanceOf(PostQuantum.class, classify(RequestType.SIGNATURE, "HSS/LMS"));
    assertInstanceOf(PostQuantum.class, classify(RequestType.SIGNATURE, "SLH-DSA-SHA2-128s"));
  }

  @Test
  void symmetricAndPasswordBasedNamesAreNotAsymmetric() {
    assertInstanceOf(NotAsymmetric.class, classify(RequestType.CIPHER, "AES/GCM/NoPadding"));
    assertInstanceOf(NotAsymmetric.class, classify(RequestType.CIPHER, "PBEWithHmacSHA256AndAES_256"));
    assertInstanceOf(NotAsymmetric.class, classify(RequestType.CIPHER, "ChaCha20-Poly1305"));
    assertInstanceOf(NotAsymmetric.class, classify(RequestType.ALGORITHM_PARAMETERS, "OAEP"));
  }

  @Test
  void keyMaterialRoleFollowsTheFamily() {
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_PAIR_GENERATOR, "X25519").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.KEY_PAIR_GENERATOR, "Ed25519").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.KEY_FACTORY, "RSASSA-PSS").role());
    assertEquals(Role.KEY_MATERIAL, vulnerable(RequestType.KEY_PAIR_GENERATOR, "EC").role());
    assertEquals(Role.KEY_MATERIAL, vulnerable(RequestType.KEY_FACTORY, "RSA").role());
  }

  @Test
  void tlsSuitesClassifyByKeyExchangeToken() {
    for (String suite : List.of("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_RSA_WITH_AES_128_CBC_SHA",
        "SSL_DHE_RSA_WITH_3DES_EDE_CBC_SHA", "TLS_ECDH_ECDSA_WITH_AES_128_CBC_SHA")) {
      assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.TLS_CIPHER_SUITE, suite).role(), suite);
    }
    for (String suite : List.of("TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_EMPTY_RENEGOTIATION_INFO_SCSV", "TLS_PSK_WITH_AES_128_CBC_SHA")) {
      assertInstanceOf(NotAsymmetric.class, classify(RequestType.TLS_CIPHER_SUITE, suite), suite);
    }
  }

  @Test
  void tlsGroupsAndSchemesHaveTheirRole() {
    for (String group : List.of("x25519", "secp256r1", "ffdhe2048", "X448")) {
      assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.TLS_NAMED_GROUP, group).role(), group);
    }
    for (String scheme : List.of("ecdsa_secp256r1_sha256", "rsa_pss_rsae_sha256", "ed25519", "dsa_sha1")) {
      assertEquals(Role.SIGNATURE, vulnerable(RequestType.TLS_SIGNATURE_SCHEME, scheme).role(), scheme);
    }
  }

  @Test
  void xmlSignatureMethodUrisClassify() {
    assertEquals(Family.RSA, vulnerable(RequestType.XML_SIGNATURE_METHOD,
        "http://www.w3.org/2001/04/xmldsig-more#rsa-sha256").family());
    assertEquals(Family.EC, vulnerable(RequestType.XML_SIGNATURE_METHOD,
        "http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha256").family());
    assertInstanceOf(NotAsymmetric.class, classify(RequestType.XML_SIGNATURE_METHOD,
        "http://www.w3.org/2001/04/xmldsig-more#hmac-sha256"));
  }

  /**
   * Names only a third-party provider registers, spelled as Bouncy Castle 1.83 registers them.
   * Matched by family token anywhere in the name because BC registers 13 ECIES spellings and 20 SM2 ones.
   */
  @Test
  void providerSpecificClassicalNamesAreVulnerable() {
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.CIPHER, "ECIES").role());
    assertEquals(Role.KEY_ESTABLISHMENT,
        vulnerable(RequestType.CIPHER, "ECIESwithSHA256andAES-CBC").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.CIPHER, "ELGAMAL/PKCS1").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_AGREEMENT, "ECMQV").role());
    assertEquals(Role.KEY_ESTABLISHMENT, vulnerable(RequestType.KEY_AGREEMENT, "ECDHC").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.SIGNATURE, "SHA256WITHPLAIN-ECDSA").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.SIGNATURE, "SHA256WITHSM2").role());
    assertEquals(Role.SIGNATURE, vulnerable(RequestType.SIGNATURE, "ECGOST3410").role());
    assertEquals(Role.KEY_MATERIAL, vulnerable(RequestType.KEY_PAIR_GENERATOR, "ECIES").role());
  }

  /**
   * A composite that pairs ML-DSA with ECDSA is the recommended hybrid, not a finding, and the
   * provider's own post-quantum spellings carry no hyphen.
   */
  @Test
  void providerPostQuantumAndHybridNamesAreSafe() {
    for (String name : List.of("MLDSA44", "MLDSA44-ECDSA-P256-SHA256-PREHASH", "DILITHIUM2",
        "SPHINCSPLUS", "FALCON-512")) {
      assertInstanceOf(PostQuantum.class, classify(RequestType.SIGNATURE, name), name);
    }
    assertInstanceOf(PostQuantum.class, classify(RequestType.KEM, "KYBER768"));
  }

  @Test
  void unknownNamesStayUnclassified() {
    assertTrue(PqcCatalog.classify(RequestType.SIGNATURE, "NoSuchAlgorithm").isEmpty());
  }

  @Test
  void propertyListsSplitOnCommasAndTrim() {
    assertEquals(List.of("x25519", "ffdhe2048"), PqcCatalog.splitList(" x25519 , ffdhe2048,"));
  }

  /** A class is matched by the exact simple name the library declares, in one section only. */
  @Test
  void libraryClassNamesMatchExactly() {
    assertEquals(RequestType.CIPHER_CLASS, PqcCatalog.classifyClass("RSAEngine").orElseThrow().type());
    assertEquals(RequestType.JOSE_SIGNER_CLASS,
        PqcCatalog.classifyClass("RSASSASigner").orElseThrow().type());
    assertTrue(PqcCatalog.classifyClass("rsaengine").isEmpty());
    assertTrue(PqcCatalog.classifyClass("RSAENGINE").isEmpty());
    assertTrue(PqcCatalog.classifyClass("String").isEmpty());
  }

  /** IANA TLS supported groups with ML-KEM (RFC 10024 hybrids and the pure groups). */
  @Test
  void registeredPostQuantumTlsGroupsAreSafe() {
    for (String group : List.of("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024", "MLKEM512",
        "MLKEM768", "MLKEM1024")) {
      assertInstanceOf(PostQuantum.class, classify(RequestType.TLS_NAMED_GROUP, group), group);
    }
  }
}
