package io.codekoll.rules.pqc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PqcGuidanceTest {

  private static final String BUILT_IN_KEM =
      "built into this project's Java platform (KEM.getInstance(\"ML-KEM-768\"))";
  private static final String BUILT_IN_DSA =
      "built into this project's Java platform (Signature.getInstance(\"ML-DSA-65\"))";
  /**
   * Below release 24 the API lacks the constants, but JDK 17.0.21.1 and 21.0.13.1 register ML-KEM
   * and ML-DSA by name (#149), so the advice says so in a sentence of its own.
   */
  private static final String NOT_BUILT_IN_DSA = " ML-DSA is not in the Java API this project targets "
      + "(Java 24 added it), but JDK 17.0.21.1 and 21.0.13.1 provide it by name "
      + "(Signature.getInstance(\"ML-DSA-65\")); on other JDKs use Bouncy Castle PQC or target Java 24+.";
  private static final String NOT_BUILT_IN_KEM = " ML-KEM is not in the Java API this project targets "
      + "(Java 24 added it), but JDK 17.0.21.1 and 21.0.13.1 provide it by name "
      + "(KEM.getInstance(\"ML-KEM-768\")); on other JDKs use Bouncy Castle PQC or target Java 24+.";

  @Test
  void keyAgreementAsksForAHybridWithMlKem() {
    assertEquals("ECDH key agreement is quantum-vulnerable: traffic recorded today can be decrypted "
        + "later. Add ML-KEM (FIPS 203), " + BUILT_IN_KEM + ", and derive the key from both shared "
        + "secrets (hybrid) until every peer supports ML-KEM.",
        PqcGuidance.keyEstablishment(RequestType.KEY_AGREEMENT, Family.EC, List.of("ECDH"), true));
    assertTrue(PqcGuidance.keyEstablishment(RequestType.AGREEMENT_CLASS, Family.XDH,
        List.of("X25519Agreement"), false).endsWith("until every peer supports ML-KEM." + NOT_BUILT_IN_KEM));
  }

  @Test
  void classicalKemSwapsTheAlgorithmBehindTheSameApi() {
    assertEquals("DHKEM key encapsulation is quantum-vulnerable: traffic recorded today can be "
        + "decrypted later. Switch to ML-KEM (FIPS 203), " + BUILT_IN_KEM + "; the KEM API stays the "
        + "same.", PqcGuidance.keyEstablishment(RequestType.KEM, Family.DHKEM, List.of("DHKEM"), true));
  }

  @Test
  void encryptionIsReplacedByKemPlusAesGcm() {
    String rsa = PqcGuidance.keyEstablishment(RequestType.CIPHER, Family.RSA,
        List.of("RSA/ECB/PKCS1Padding"), true);
    assertEquals("RSA/ECB/PKCS1Padding encryption is quantum-vulnerable: data encrypted today can be "
        + "decrypted later. ML-KEM is not a cipher (there is no Cipher.getInstance(\"ML-KEM\")): "
        + "encapsulate an AES key with ML-KEM (FIPS 203), " + BUILT_IN_KEM + ", and encrypt with "
        + "AES/GCM under that key.", rsa);
    String engine = PqcGuidance.keyEstablishment(RequestType.CIPHER_CLASS, Family.RSA,
        List.of("RSAEngine"), false);
    assertTrue(engine.startsWith("RSAEngine encryption is quantum-vulnerable"), engine);
  }

  @Test
  void hpkeNamesItsClassicalKem() {
    String hpke = PqcGuidance.keyEstablishment(RequestType.CIPHER, Family.HPKE, List.of("HPKE"), true);
    assertTrue(hpke.contains("DHKEM"), hpke);
    assertTrue(hpke.contains("AES/GCM"), hpke);
  }

  @Test
  void tlsAdviceNamesTheHybridGroup() {
    assertEquals("x25519, secp256r1 TLS key exchange is quantum-vulnerable: recorded traffic can be "
        + "decrypted later. Put the hybrid group X25519MLKEM768 first and keep x25519, secp256r1 as "
        + "fallback: JDK 25.0.5+ and 27+ support it and enable it by default, so a list without it "
        + "turns it off. A JDK that lacks the group skips the name.",
        PqcGuidance.keyEstablishment(RequestType.TLS_NAMED_GROUP, Family.XDH,
            List.of("x25519", "secp256r1"), false));
    String suite = PqcGuidance.keyEstablishment(RequestType.TLS_CIPHER_SUITE, Family.EC,
        List.of("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"), true);
    assertTrue(suite.contains("TLS 1.3") && suite.contains("X25519MLKEM768"), suite);
  }

  @Test
  void tlsGroupOrderAdviceNamesOnlyTheGroupsAheadOfThePostQuantumOne() {
    assertEquals("x25519 is listed before the post-quantum group X25519MLKEM768: a JDK client offers "
        + "its groups in this order and a JDK server takes the first one it supports, so the key "
        + "exchange stays classical and recorded traffic can be decrypted later. Move X25519MLKEM768 "
        + "to the front and keep x25519 as fallback.",
        PqcGuidance.tlsGroupOrder(List.of("x25519"), "X25519MLKEM768"));
    assertTrue(PqcGuidance.tlsGroupOrder(List.of("x25519", "secp256r1"), "X25519MLKEM768")
        .startsWith("x25519, secp256r1 are listed before"));
  }

  @Test
  void libraryKemClassesGetTheKemAdvice() {
    assertEquals(PqcGuidance.keyEstablishment(RequestType.KEM, Family.RSA, List.of("RSAKEMGenerator"),
        true), PqcGuidance.keyEstablishment(RequestType.KEM_CLASS, Family.RSA,
            List.of("RSAKEMGenerator"), true));
  }

  @Test
  void joseKeyManagementDoesNotPretendAStandardExists() {
    String jwe = PqcGuidance.keyEstablishment(RequestType.JOSE_KEY_MANAGEMENT, Family.RSA,
        List.of("RSA_OAEP_256"), true);
    assertTrue(jwe.startsWith("RSA_OAEP_256 JWE key management is quantum-vulnerable"), jwe);
    assertTrue(jwe.contains("once your JOSE library"), jwe);
  }

  @Test
  void signatureAdviceFollowsTheSite() {
    assertEquals("SHA256withECDSA signatures are quantum-vulnerable: a future quantum computer can forge "
        + "them. Replace with ML-DSA (FIPS 204), " + BUILT_IN_DSA + "; sign with both while verifiers "
        + "migrate.", PqcGuidance.signature(RequestType.SIGNATURE, List.of("SHA256withECDSA"), true));
    assertEquals("Ed25519 signatures are quantum-vulnerable: a future quantum computer can forge them. "
        + "Replace with ML-DSA (FIPS 204); sign with both while verifiers migrate." + NOT_BUILT_IN_DSA,
        PqcGuidance.signature(RequestType.SIGNATURE, List.of("Ed25519"), false));
    assertTrue(PqcGuidance.signature(RequestType.TLS_SIGNATURE_SCHEME, List.of("ed25519"), true)
        .contains("ML-DSA certificates"));
    assertTrue(PqcGuidance.signature(RequestType.XML_SIGNATURE_METHOD, List.of("rsa-sha256"), true)
        .contains("ML-DSA SignatureMethod"));
    assertTrue(PqcGuidance.signature(RequestType.JOSE_SIGNATURE, List.of("RS256"), true)
        .contains("ML-DSA-65 (RFC 9964)"));
    assertTrue(PqcGuidance.signature(RequestType.JOSE_SIGNER_CLASS, List.of("RSASSASigner"), true)
        .contains("RFC 9964"));
  }

  @Test
  void keyMaterialMessagesNameTheRoleWhenKnown() {
    assertEquals("X25519 key material is quantum-vulnerable (used for key establishment). "
        + "Plan its replacement with ML-KEM, " + BUILT_IN_KEM + ".",
        PqcGuidance.keyMaterial(List.of("X25519"), Role.KEY_ESTABLISHMENT, true));
    assertEquals("Ed448 key material is quantum-vulnerable (used for signatures). "
        + "Plan its replacement with ML-DSA." + NOT_BUILT_IN_DSA,
        PqcGuidance.keyMaterial(List.of("Ed448"), Role.SIGNATURE, false));
    assertEquals("EC key material is quantum-vulnerable (used for signatures or key establishment). "
        + "Plan its replacement with ML-KEM or ML-DSA, built into this project's Java platform "
        + "(KEM.getInstance(\"ML-KEM-768\"), Signature.getInstance(\"ML-DSA-65\")).",
        PqcGuidance.keyMaterial(List.of("EC"), Role.KEY_MATERIAL, true));
    assertTrue(PqcGuidance.keyMaterial(List.of("EC"), Role.KEY_MATERIAL, false).endsWith(
        "Plan its replacement with ML-KEM or ML-DSA. ML-KEM and ML-DSA are not in the Java API this "
        + "project targets (Java 24 added them), but JDK 17.0.21.1 and 21.0.13.1 provide them by name "
        + "(KEM.getInstance(\"ML-KEM-768\"), Signature.getInstance(\"ML-DSA-65\")); on other JDKs use "
        + "Bouncy Castle PQC or target Java 24+."));
  }
}
