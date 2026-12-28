package net.whydah.sso.oidc;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.crypto.signers.MLDSASigner;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Verifies a Whydah OAuth2Service id_token signed with the hybrid post-quantum
 * algorithm {@value #ALG}: ML-DSA-65 (FIPS 204) and Ed25519 over the same
 * {@code header.payload}. The token is accepted only if BOTH signatures verify, so it
 * stays as strong as Ed25519 even if ML-DSA were ever broken, and quantum-safe while
 * ML-DSA holds.
 *
 * <p>Needs {@code org.bouncycastle:bcprov-jdk18on} (1.79 or newer) on the classpath. The
 * SDK declares it optional, so an app that uses this class adds that dependency itself.
 *
 * <pre>
 * HybridIdTokenVerifier v = new HybridIdTokenVerifier("https://sso.example.com/oauth2", "my-client-id");
 * Map&lt;String, Object&gt; claims = v.verify(idToken, expectedNonce);   // throws on any failure
 * </pre>
 *
 * The public key is read from {@code <issuer>/.well-known/jwks.json} (the {@code kty AKP}
 * entry whose kid matches the token) and cached; an unknown kid triggers at most one
 * refetch per minute.
 */
public class HybridIdTokenVerifier {

	public static final String ALG = "ML-DSA-65-Ed25519";
	static final int MLDSA_PUB_LEN = 1952;
	static final int ED_PUB_LEN = 32;
	static final int MLDSA_SIG_LEN = 3309;
	static final int ED_SIG_LEN = 64;
	static final long DEFAULT_CLOCK_SKEW_SECONDS = 60;
	private static final long MIN_REFETCH_MILLIS = 60_000;

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Base64.Decoder B64URL = Base64.getUrlDecoder();

	/** Why a token was rejected. The message never contains the token. */
	public static class InvalidIdTokenException extends Exception {
		private static final long serialVersionUID = 1L;

		public InvalidIdTokenException(String reason) {
			super(reason);
		}
	}

	/** Supplies the JWKS document as JSON. */
	public interface JwksSource {
		String fetch() throws Exception;
	}

	private final String issuer;
	private final String clientId;
	private final JwksSource jwksSource;
	private final long clockSkewSeconds;
	private final Map<String, byte[]> keysByKid = new ConcurrentHashMap<>();
	private volatile long lastFetch;

	/** Reads the keys from {@code issuer + "/.well-known/jwks.json"}. */
	public HybridIdTokenVerifier(String issuer, String clientId) {
		this(issuer, clientId, httpJwks(stripSlash(issuer) + "/.well-known/jwks.json"), DEFAULT_CLOCK_SKEW_SECONDS);
	}

	public HybridIdTokenVerifier(String issuer, String clientId, JwksSource jwksSource, long clockSkewSeconds) {
		if (issuer == null || issuer.isBlank() || clientId == null || clientId.isBlank() || jwksSource == null) {
			throw new IllegalArgumentException("issuer, clientId and jwksSource are required");
		}
		this.issuer = stripSlash(issuer);
		this.clientId = clientId;
		this.jwksSource = jwksSource;
		this.clockSkewSeconds = Math.max(0, clockSkewSeconds);
	}

	/** True if the token's header names the hybrid algorithm (it says nothing about validity). */
	public static boolean isHybrid(String token) {
		try {
			return ALG.equals(header(token).get("alg"));
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * Verifies both signatures and the standard id_token claims (iss, aud, exp, nbf and,
	 * when {@code expectedNonce} is not null, nonce). Returns the claims.
	 */
	public Map<String, Object> verify(String idToken, String expectedNonce) throws InvalidIdTokenException {
		if (idToken == null) {
			throw new InvalidIdTokenException("no token");
		}
		String[] parts = idToken.split("\\.", -1);
		if (parts.length != 3) {
			throw new InvalidIdTokenException("not a compact JWS");
		}
		Map<String, Object> header;
		try {
			header = header(idToken);
		} catch (Exception e) {
			throw new InvalidIdTokenException("unreadable header");
		}
		if (!ALG.equals(header.get("alg"))) {
			throw new InvalidIdTokenException("alg is not " + ALG);
		}
		Object kid = header.get("kid");
		if (!(kid instanceof String)) {
			throw new InvalidIdTokenException("no kid");
		}
		byte[] pub = key((String) kid);
		if (!verifySignatures(parts, pub)) {
			throw new InvalidIdTokenException("signature invalid");
		}
		Map<String, Object> claims;
		try {
			claims = MAPPER.readValue(B64URL.decode(parts[1]), new TypeReference<Map<String, Object>>() {});
		} catch (Exception e) {
			throw new InvalidIdTokenException("unreadable claims");
		}
		checkClaims(claims, expectedNonce);
		return claims;
	}

	/**
	 * Checks only the two signatures of a hybrid token against a raw AKP public key
	 * (ML-DSA-65 public key followed by the Ed25519 public key, 1984 bytes). No claim
	 * checks: use {@link #verify} for an id_token.
	 */
	public static boolean verifySignatures(String token, byte[] akpPublicKey) {
		if (token == null) {
			return false;
		}
		String[] parts = token.split("\\.", -1);
		return parts.length == 3 && verifySignatures(parts, akpPublicKey);
	}

	private static boolean verifySignatures(String[] parts, byte[] pub) {
		try {
			if (pub == null || pub.length != MLDSA_PUB_LEN + ED_PUB_LEN) {
				return false;
			}
			byte[] sig = B64URL.decode(parts[2]);
			if (sig.length != MLDSA_SIG_LEN + ED_SIG_LEN) {
				return false;
			}
			byte[] m = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);

			MLDSASigner ml = new MLDSASigner();
			ml.init(false, new MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_65, Arrays.copyOfRange(pub, 0, MLDSA_PUB_LEN)));
			ml.update(m, 0, m.length);
			boolean mlOk = ml.verifySignature(Arrays.copyOfRange(sig, 0, MLDSA_SIG_LEN));

			Ed25519Signer ed = new Ed25519Signer();
			ed.init(false, new Ed25519PublicKeyParameters(pub, MLDSA_PUB_LEN));
			ed.update(m, 0, m.length);
			boolean edOk = ed.verifySignature(Arrays.copyOfRange(sig, MLDSA_SIG_LEN, sig.length));

			// both are always computed; the token needs both
			return mlOk & edOk;
		} catch (Exception e) {
			return false;
		}
	}

	private void checkClaims(Map<String, Object> claims, String expectedNonce) throws InvalidIdTokenException {
		Object iss = claims.get("iss");
		if (!(iss instanceof String) || !issuer.equals(stripSlash((String) iss))) {
			throw new InvalidIdTokenException("wrong issuer");
		}
		Object aud = claims.get("aud");
		boolean audOk = clientId.equals(aud) || (aud instanceof Collection && ((Collection<?>) aud).contains(clientId));
		if (!audOk) {
			throw new InvalidIdTokenException("wrong audience");
		}
		long now = System.currentTimeMillis() / 1000L;
		Object exp = claims.get("exp");
		if (!(exp instanceof Number) || ((Number) exp).longValue() + clockSkewSeconds <= now) {
			throw new InvalidIdTokenException("expired");
		}
		Object nbf = claims.get("nbf");
		if (nbf instanceof Number && ((Number) nbf).longValue() - clockSkewSeconds > now) {
			throw new InvalidIdTokenException("not yet valid");
		}
		if (expectedNonce != null && !expectedNonce.equals(claims.get("nonce"))) {
			throw new InvalidIdTokenException("wrong nonce");
		}
	}

	private byte[] key(String kid) throws InvalidIdTokenException {
		byte[] k = keysByKid.get(kid);
		if (k != null) {
			return k;
		}
		synchronized (this) {
			k = keysByKid.get(kid);
			if (k == null && System.currentTimeMillis() - lastFetch >= MIN_REFETCH_MILLIS) {
				lastFetch = System.currentTimeMillis();
				loadKeys();
				k = keysByKid.get(kid);
			}
		}
		if (k == null) {
			throw new InvalidIdTokenException("unknown kid");
		}
		return k;
	}

	@SuppressWarnings("unchecked")
	private void loadKeys() throws InvalidIdTokenException {
		Map<String, Object> jwks;
		try {
			jwks = MAPPER.readValue(jwksSource.fetch(), new TypeReference<Map<String, Object>>() {});
		} catch (Exception e) {
			throw new InvalidIdTokenException("cannot read the JWKS (" + e.getClass().getSimpleName() + ")");
		}
		Object keys = jwks.get("keys");
		if (!(keys instanceof List)) {
			return;
		}
		for (Object o : (List<Object>) keys) {
			if (!(o instanceof Map)) {
				continue;
			}
			Map<String, Object> jwk = (Map<String, Object>) o;
			if (!"AKP".equals(jwk.get("kty")) || !(jwk.get("kid") instanceof String) || !(jwk.get("pub") instanceof String)) {
				continue;
			}
			if (jwk.get("alg") != null && !ALG.equals(jwk.get("alg"))) {
				continue;
			}
			try {
				byte[] pub = B64URL.decode((String) jwk.get("pub"));
				if (pub.length == MLDSA_PUB_LEN + ED_PUB_LEN) {
					keysByKid.put((String) jwk.get("kid"), pub);
				}
			} catch (IllegalArgumentException ignored) {
				// skip a malformed key
			}
		}
	}

	private static Map<String, Object> header(String token) throws Exception {
		String h = token.substring(0, token.indexOf('.'));
		return MAPPER.readValue(B64URL.decode(h), new TypeReference<Map<String, Object>>() {});
	}

	private static String stripSlash(String s) {
		return s == null ? null : s.replaceAll("/+$", "");
	}

	static JwksSource httpJwks(String url) {
		HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
		return () -> {
			HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (r.statusCode() != 200) {
				throw new IllegalStateException("HTTP " + r.statusCode());
			}
			return r.body();
		};
	}
}
