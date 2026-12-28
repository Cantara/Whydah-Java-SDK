package net.whydah.sso.oidc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator;
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator;
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.crypto.signers.MLDSASigner;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.whydah.sso.oidc.HybridIdTokenVerifier.InvalidIdTokenException;

class HybridIdTokenVerifierTest {

	private static final String ISS = "https://sso.example.com/oauth2";
	private static final String CLIENT = "client-1";
	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

	/** A test-only signer with the same wire format as Whydah-OAuth2Service. */
	static final class Signer {
		final MLDSAPrivateKeyParameters mlPriv;
		final Ed25519PrivateKeyParameters edPriv;
		final byte[] pub;

		Signer() {
			SecureRandom r = new SecureRandom();
			MLDSAKeyPairGenerator mg = new MLDSAKeyPairGenerator();
			mg.init(new MLDSAKeyGenerationParameters(r, MLDSAParameters.ml_dsa_65));
			AsymmetricCipherKeyPair ml = mg.generateKeyPair();
			Ed25519KeyPairGenerator eg = new Ed25519KeyPairGenerator();
			eg.init(new Ed25519KeyGenerationParameters(r));
			AsymmetricCipherKeyPair ed = eg.generateKeyPair();
			mlPriv = (MLDSAPrivateKeyParameters) ml.getPrivate();
			edPriv = (Ed25519PrivateKeyParameters) ed.getPrivate();
			byte[] mp = ((MLDSAPublicKeyParameters) ml.getPublic()).getEncoded();
			byte[] ep = ((Ed25519PublicKeyParameters) ed.getPublic()).getEncoded();
			pub = new byte[mp.length + ep.length];
			System.arraycopy(mp, 0, pub, 0, mp.length);
			System.arraycopy(ep, 0, pub, mp.length, ep.length);
		}

		String sign(String kid, Map<String, Object> claims) throws Exception {
			Map<String, Object> h = new LinkedHashMap<>();
			h.put("alg", HybridIdTokenVerifier.ALG);
			h.put("typ", "JWT");
			h.put("kid", kid);
			String input = B64.encodeToString(MAPPER.writeValueAsBytes(h)) + "." + B64.encodeToString(MAPPER.writeValueAsBytes(claims));
			byte[] m = input.getBytes(StandardCharsets.US_ASCII);
			MLDSASigner ms = new MLDSASigner();
			ms.init(true, mlPriv);
			ms.update(m, 0, m.length);
			byte[] s1 = ms.generateSignature();
			Ed25519Signer es = new Ed25519Signer();
			es.init(true, edPriv);
			es.update(m, 0, m.length);
			byte[] s2 = es.generateSignature();
			byte[] sig = new byte[s1.length + s2.length];
			System.arraycopy(s1, 0, sig, 0, s1.length);
			System.arraycopy(s2, 0, sig, s1.length, s2.length);
			return input + "." + B64.encodeToString(sig);
		}

		String jwks(String kid) throws Exception {
			Map<String, Object> rsa = Map.of("kty", "RSA", "kid", "rsa-1", "n", "AQAB", "e", "AQAB");
			Map<String, Object> akp = Map.of("kty", "AKP", "alg", HybridIdTokenVerifier.ALG, "use", "sig", "kid", kid, "pub", B64.encodeToString(pub));
			return MAPPER.writeValueAsString(Map.of("keys", List.of(rsa, akp)));
		}
	}

	private static Map<String, Object> claims(long expOffset) {
		long now = System.currentTimeMillis() / 1000L;
		Map<String, Object> c = new LinkedHashMap<>();
		c.put("iss", ISS);
		c.put("sub", "user-1");
		c.put("aud", CLIENT);
		c.put("iat", now);
		c.put("exp", now + expOffset);
		c.put("nonce", "n-1");
		return c;
	}

	private static HybridIdTokenVerifier verifier(Signer s, String kid) {
		return new HybridIdTokenVerifier(ISS + "/", CLIENT, () -> s.jwks(kid), 60);
	}

	private static String flip(String token, int sigByte) {
		String[] p = token.split("\\.");
		byte[] sig = Base64.getUrlDecoder().decode(p[2]);
		sig[sigByte] ^= 0x01;
		return p[0] + "." + p[1] + "." + B64.encodeToString(sig);
	}

	@Test
	void validTokenVerifies() throws Exception {
		Signer s = new Signer();
		String token = s.sign("pqc-hybrid-1", claims(3600));
		Map<String, Object> c = verifier(s, "pqc-hybrid-1").verify(token, "n-1");
		assertEquals("user-1", c.get("sub"));
		assertTrue(HybridIdTokenVerifier.isHybrid(token));
		assertTrue(HybridIdTokenVerifier.verifySignatures(token, s.pub));
	}

	@Test
	void eitherBrokenSignatureRejectsTheToken() throws Exception {
		Signer s = new Signer();
		String token = s.sign("k", claims(3600));
		HybridIdTokenVerifier v = verifier(s, "k");
		assertThrows(InvalidIdTokenException.class, () -> v.verify(flip(token, 10), null), "ML-DSA half");
		assertThrows(InvalidIdTokenException.class, () -> v.verify(flip(token, HybridIdTokenVerifier.MLDSA_SIG_LEN + 5), null), "Ed25519 half");
	}

	@Test
	void otherKeyIsRejected() throws Exception {
		Signer real = new Signer();
		Signer other = new Signer();
		String token = other.sign("k", claims(3600));
		assertThrows(InvalidIdTokenException.class, () -> verifier(real, "k").verify(token, null));
		assertFalse(HybridIdTokenVerifier.verifySignatures(token, real.pub));
	}

	@Test
	void claimsAreChecked() throws Exception {
		Signer s = new Signer();
		HybridIdTokenVerifier v = verifier(s, "k");
		assertEquals("expired", assertThrows(InvalidIdTokenException.class, () -> v.verify(s.sign("k", claims(-120)), null)).getMessage());
		assertEquals("wrong nonce", assertThrows(InvalidIdTokenException.class, () -> v.verify(s.sign("k", claims(3600)), "other")).getMessage());

		Map<String, Object> wrongAud = claims(3600);
		wrongAud.put("aud", "someone-else");
		assertEquals("wrong audience", assertThrows(InvalidIdTokenException.class, () -> v.verify(s.sign("k", wrongAud), null)).getMessage());

		Map<String, Object> listAud = claims(3600);
		listAud.put("aud", List.of("x", CLIENT));
		v.verify(s.sign("k", listAud), null);

		Map<String, Object> wrongIss = claims(3600);
		wrongIss.put("iss", "https://evil.example.com/oauth2");
		assertEquals("wrong issuer", assertThrows(InvalidIdTokenException.class, () -> v.verify(s.sign("k", wrongIss), null)).getMessage());
	}

	@Test
	void otherAlgorithmsAreRefused() throws Exception {
		Signer s = new Signer();
		String hybrid = s.sign("k", claims(3600));
		String[] p = hybrid.split("\\.");
		String rs256Header = B64.encodeToString("{\"alg\":\"RS256\",\"kid\":\"k\"}".getBytes(StandardCharsets.US_ASCII));
		String noneHeader = B64.encodeToString("{\"alg\":\"none\",\"kid\":\"k\"}".getBytes(StandardCharsets.US_ASCII));
		HybridIdTokenVerifier v = verifier(s, "k");
		assertThrows(InvalidIdTokenException.class, () -> v.verify(rs256Header + "." + p[1] + "." + p[2], null));
		assertThrows(InvalidIdTokenException.class, () -> v.verify(noneHeader + "." + p[1] + ".", null));
		assertThrows(InvalidIdTokenException.class, () -> v.verify("garbage", null));
		assertFalse(HybridIdTokenVerifier.isHybrid("garbage"));
	}

	@Test
	void unknownKidRefetchesAtMostOncePerMinute() throws Exception {
		Signer s = new Signer();
		AtomicInteger fetches = new AtomicInteger();
		HybridIdTokenVerifier v = new HybridIdTokenVerifier(ISS, CLIENT, () -> {
			fetches.incrementAndGet();
			return s.jwks("k");
		}, 60);
		v.verify(s.sign("k", claims(3600)), null);
		v.verify(s.sign("k", claims(3600)), null);
		assertEquals(1, fetches.get(), "cached");
		assertThrows(InvalidIdTokenException.class, () -> v.verify(s.sign("rotated", claims(3600)), null));
		assertEquals(1, fetches.get(), "no refetch storm on an unknown kid");
	}

	@Test
	void rawKeyLengthIsChecked() throws Exception {
		Signer s = new Signer();
		String token = s.sign("k", claims(3600));
		byte[] shortKey = new byte[100];
		assertFalse(HybridIdTokenVerifier.verifySignatures(token, shortKey));
	}
}
