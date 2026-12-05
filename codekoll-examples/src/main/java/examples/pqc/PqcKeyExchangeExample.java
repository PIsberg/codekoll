package examples.pqc;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import javax.crypto.KEM;
import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.net.ssl.SSLParameters;

/**
 * Example for rule {@code CK-PQC-KEY-EXCHANGE}.
 *
 * <p><b>What is wrong:</b> {@link #buggy(PrivateKey, PublicKey)} derives a shared secret with X25519
 * key agreement, which a large quantum computer breaks with Shor's algorithm.
 *
 * <p><b>What happens at runtime:</b> it works today. An attacker who records the handshake can
 * store it and derive the same secret once a quantum computer exists, then decrypt everything that
 * secret protected (harvest now, decrypt later).
 *
 * <p><b>How to fix it:</b> establish the secret with ML-KEM, as {@link #fixed()} does, and run it
 * hybrid with the classical algorithm until every peer supports ML-KEM. ML-KEM encapsulates a
 * secret rather than agreeing on one, so the protocol changes shape; it is not a rename.
 *
 * <p>TLS is the same threat with a configuration fix: {@link #buggyTls(SSLParameters)} replaces the
 * JDK's default group list, which on JDK 25.0.5+ and 27+ starts with the hybrid group
 * {@code X25519MLKEM768}, with classical groups only, and limits the protocols to TLS 1.2, which
 * cannot negotiate that TLS 1.3 group at all. {@link #fixedTls(SSLParameters)} lists the hybrid group
 * first, keeps {@code x25519} as fallback for peers that lack it, and enables TLS 1.3.
 */
public class PqcKeyExchangeExample {

  public byte[] buggy(PrivateKey mine, PublicKey theirs) throws Exception {
    KeyAgreement agreement = KeyAgreement.getInstance("X25519"); // :: CK-PQC-KEY-EXCHANGE
    agreement.init(mine);
    agreement.doPhase(theirs, true);
    return agreement.generateSecret();
  }

  public void buggyTls(SSLParameters parameters) {
    parameters.setNamedGroups(new String[] {"x25519", "secp256r1"}); // :: CK-PQC-KEY-EXCHANGE
    parameters.setProtocols(new String[] {"TLSv1.2"}); // :: CK-PQC-KEY-EXCHANGE
  }

  public void fixedTls(SSLParameters parameters) {
    parameters.setNamedGroups(new String[] {"X25519MLKEM768", "x25519", "secp256r1"});
    parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
  }

  public boolean fixed() throws Exception {
    KeyPair receiver = KeyPairGenerator.getInstance("ML-KEM").generateKeyPair();
    KEM kem = KEM.getInstance("ML-KEM");
    KEM.Encapsulated sent = kem.newEncapsulator(receiver.getPublic()).encapsulate();
    SecretKey received = kem.newDecapsulator(receiver.getPrivate()).decapsulate(sent.encapsulation());
    return received.equals(sent.key());
  }
}
