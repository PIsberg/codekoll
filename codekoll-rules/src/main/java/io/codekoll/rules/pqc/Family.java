package io.codekoll.rules.pqc;

/** Algorithm family a requested name belongs to, classical or post-quantum. */
enum Family {
  RSA,
  RSASSA_PSS,
  DSA,
  EC,
  EDDSA,
  DH,
  XDH,
  DHKEM,
  HPKE,
  ML_KEM,
  ML_DSA,
  SLH_DSA,
  HSS_LMS,
  /** Streamlined NTRU Prime, the KEM in SSH's sntrup761x25519-sha512 hybrid key exchange. */
  NTRU_PRIME,
  /**
   * Pairing-based elliptic-curve schemes (SM9, SAKKE, BLS): a discrete logarithm in the curve
   * groups breaks them, as it breaks ECDSA.
   */
  PAIRING
}
