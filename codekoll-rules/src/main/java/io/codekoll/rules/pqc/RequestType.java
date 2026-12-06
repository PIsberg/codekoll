package io.codekoll.rules.pqc;

/** The platform API a request site calls; decides which catalog section applies and which rule reports. */
enum RequestType {
  SIGNATURE,
  KEY_AGREEMENT,
  KEM,
  CIPHER,
  KEY_PAIR_GENERATOR,
  KEY_FACTORY,
  ALGORITHM_PARAMETERS,
  ALGORITHM_PARAMETER_GENERATOR,
  PARAMETER_SPEC,
  TLS_NAMED_GROUP,
  TLS_CIPHER_SUITE,
  TLS_SIGNATURE_SCHEME,
  /**
   * A TLS protocol version list, for example {@code SSLParameters.setProtocols}: without
   * {@code TLSv1.3} it rules out every post-quantum group.
   */
  TLS_PROTOCOL,
  XML_SIGNATURE_METHOD,
  /** A JOSE/JWT library's signature algorithm constant, for example {@code RS256}. */
  JOSE_SIGNATURE,
  /** A JOSE/JWT library's key-management algorithm constant, for example {@code RSA-OAEP-256}. */
  JOSE_KEY_MANAGEMENT,
  /** A library class that agrees on a key, for example Bouncy Castle's {@code X25519Agreement}. */
  AGREEMENT_CLASS,
  /**
   * A library class that encrypts or transports a key, for example Bouncy Castle's {@code RSAEngine},
   * or a cipher engine that signs ({@code RSABlindingEngine}, role SIGNATURE).
   */
  CIPHER_CLASS,
  /** A library class that encapsulates a secret, for example Bouncy Castle's {@code RSAKEMGenerator}. */
  KEM_CLASS,
  /** A JOSE library's JWE encrypter or decrypter, for example Nimbus' {@code RSAEncrypter}. */
  JOSE_ENCRYPTER_CLASS,
  /** A library class that signs or verifies, for example Bouncy Castle's {@code ECDSASigner}. */
  SIGNER_CLASS,
  /** A JOSE library's JWS signer or verifier, for example Nimbus' {@code RSASSASigner}. */
  JOSE_SIGNER_CLASS,
  /** A library class that generates keys, for example Bouncy Castle's {@code RSAKeyPairGenerator}. */
  KEY_PAIR_CLASS,
  /** A cast or type test to an algorithm-specific key interface, for example {@code RSAPublicKey}. */
  KEY_TYPE,
  /**
   * A Google Tink signature parameters class or constant, for example {@code EcdsaParameters} or
   * {@code PredefinedSignatureParameters.ECDSA_P256}, or a subtle signer or verifier such as
   * {@code EcdsaSignJce} or {@code Ed25519Signer}.
   */
  TINK_SIGNATURE,
  /**
   * A Google Tink JWT signature parameters class, for example {@code JwtEcdsaParameters}, or a
   * jwt.subtle signer or verifier such as {@code JwtEcdsaPublicKeySign}.
   */
  TINK_JWT_SIGNATURE,
  /**
   * A Google Tink hybrid encryption parameters class or constant, for example
   * {@code EciesParameters} or {@code HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256}, or a subtle
   * ECIES or RSA-KEM primitive such as {@code EciesAeadHkdfHybridEncrypt}.
   */
  TINK_HYBRID,
  /**
   * A Google Tink key template name, for example {@code "ECDSA_P256"} in {@code KeyTemplates.get}. A
   * catalog section only: a match is reported as {@link #TINK_SIGNATURE}, {@link #TINK_JWT_SIGNATURE}
   * or {@link #TINK_HYBRID} by its role and its {@code JWT_} prefix. Names match exactly, as Tink's
   * registry does.
   */
  TINK_TEMPLATE_NAME,
  /**
   * An Apache SSHD key exchange constant, for example {@code BuiltinDHFactories.curve25519}, or the
   * factory picked by wire name with {@code fromFactoryName("curve25519-sha256")}.
   */
  SSH_KEX,
  /**
   * An Apache SSHD signature constant, for example {@code BuiltinSignatures.ed25519}, or signatures
   * picked or listed by wire name ({@code fromFactoryName}, {@code parseSignatureList},
   * {@code configureSignatures}, a manager's {@code setSignatureFactoriesNameList}).
   */
  SSH_SIGNATURE,
  /**
   * A Bouncy Castle OpenPGP algorithm choice: a PublicKeyAlgorithmTags id passed to a signer or key
   * pair constructor, a PGPKeyPairGenerator method or an OpenPGPKeyGenerator method. Its role picks
   * the rule.
   */
  OPENPGP,
  /**
   * An SSH key exchange list by wire name, as JSch's "kex" setting, SSHD's
   * {@code BuiltinDHFactories.parseDHFactoriesList} and {@code SshConfigFileReader.configureKeyExchanges}
   * take it.
   */
  SSH_KEX_LIST,
  /**
   * An SSH signature algorithm list by wire name, as JSch's "server_host_key",
   * "PubkeyAcceptedAlgorithms" and "ca_signature_algorithms" settings take it. Names match exactly, as
   * JSch compares them, and entries are not trimmed.
   */
  SSH_SIGNATURE_LIST,
  /** A JSch user key type id, for example {@code KeyPair.RSA}. */
  JSCH_KEY_TYPE
}
