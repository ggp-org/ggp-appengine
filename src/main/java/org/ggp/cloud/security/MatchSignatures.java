package org.ggp.cloud.security;

import external.JSON.JSONArray;
import external.JSON.JSONException;
import external.JSON.JSONObject;
import external.JSON.JSONString;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeSet;
import org.ggp.base.util.crypto.SignableJSON;

/**
 * Versioned GGP match JSON signing and verification supporting:
 * <ul>
 *   <li>{@code A1...}: {@code SHA256WithRSA} (preferred for all new matches)</li>
 *   <li>{@code A0...}: legacy {@code SHA1WithRSA} (verified via unmodified {@code ggp-base})</li>
 * </ul>
 *
 * <p>Uses the existing {@code 0}-prefixed Base64 DER RSA key format from {@code BaseCryptography}
 * so public keys and SHA-1 host IDs remain completely unchanged.
 */
public final class MatchSignatures {
    public static final String PK_FIELD = "matchHostPK";
    public static final String SIG_FIELD = "matchHostSignature";
    public static final String PREFIX_V1_SHA256 = "A1";
    public static final String PREFIX_V0_SHA1 = "A0";

    private MatchSignatures() {}

    public static boolean isSignedJson(JSONObject obj) {
        return obj != null && obj.has(PK_FIELD) && obj.has(SIG_FIELD);
    }

    public static void signJson(JSONObject obj, String encodedPublicKey, String encodedPrivateKey)
        throws JSONException {
        if (obj == null) {
            throw new IllegalArgumentException("JSON object must not be null");
        }
        if (obj.has(PK_FIELD) || obj.has(SIG_FIELD)) {
            throw new IllegalStateException("Already signed JSON! Cannot sign again.");
        }
        if (encodedPublicKey == null || encodedPublicKey.isBlank()) {
            throw new IllegalArgumentException("Public key must not be blank");
        }
        PrivateKey privateKey = decodePrivateKey(encodedPrivateKey);
        if (privateKey == null) {
            throw new IllegalArgumentException("Could not decode RSA private key");
        }

        obj.put(PK_FIELD, encodedPublicKey);
        try {
            String canonical = renderCanonicalJson(obj);
            Signature signer = Signature.getInstance("SHA256WithRSA");
            signer.initSign(privateKey);
            signer.update(canonical.getBytes(StandardCharsets.UTF_8));
            byte[] sigBytes = signer.sign();
            obj.put(SIG_FIELD, PREFIX_V1_SHA256 + Base64.getEncoder().encodeToString(sigBytes));
        } catch (GeneralSecurityException e) {
            obj.remove(PK_FIELD);
            obj.remove(SIG_FIELD);
            throw new IllegalStateException("Failed to sign match JSON with SHA256WithRSA", e);
        }
    }

    public static boolean verifySignedJson(JSONObject obj) throws JSONException {
        if (!isSignedJson(obj)) {
            throw new IllegalStateException("JSON not signed! Cannot verify.");
        }
        Object sigObj = obj.opt(SIG_FIELD);
        if (!(sigObj instanceof String sig)) {
            return false;
        }
        if (sig.startsWith(PREFIX_V1_SHA256)) {
            Object pkObj = obj.opt(PK_FIELD);
            if (!(pkObj instanceof String pk)) {
                return false;
            }
            PublicKey publicKey = decodePublicKey(pk);
            if (publicKey == null) {
                return false;
            }
            byte[] sigBytes;
            try {
                sigBytes = Base64.getDecoder().decode(sig.substring(PREFIX_V1_SHA256.length()));
            } catch (IllegalArgumentException e) {
                return false;
            }
            JSONObject copy = new JSONObject(obj.toString());
            copy.remove(SIG_FIELD);
            String canonical = renderCanonicalJson(copy);
            try {
                Signature verifier = Signature.getInstance("SHA256WithRSA");
                verifier.initVerify(publicKey);
                verifier.update(canonical.getBytes(StandardCharsets.UTF_8));
                return verifier.verify(sigBytes);
            } catch (GeneralSecurityException e) {
                return false;
            }
        }
        if (sig.startsWith(PREFIX_V0_SHA1)) {
            return SignableJSON.verifySignedJSON(obj);
        }
        return false;
    }

    /**
     * Matches {@code ggp-base}'s {@code CanonicalJSON.renderSimpleCanonicalJSON} byte-for-byte
     * (lexicographically sorted object keys, no extra whitespace, {@code JSONObject.quote}).
     */
    static String renderCanonicalJson(Object value) throws JSONException {
        if (value instanceof JSONObject obj) {
            TreeSet<String> sortedKeys = new TreeSet<>();
            Iterator<?> it = obj.keys();
            while (it.hasNext()) {
                sortedKeys.add(it.next().toString());
            }
            StringBuilder sb = new StringBuilder("{");
            for (String key : sortedKeys) {
                if (sb.length() > 1) {
                    sb.append(',');
                }
                sb.append(JSONObject.quote(key)).append(':').append(renderCanonicalJson(obj.get(key)));
            }
            sb.append('}');
            return sb.toString();
        }
        if (value instanceof JSONArray arr) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(renderCanonicalJson(arr.get(i)));
            }
            sb.append(']');
            return sb.toString();
        }
        if (value == null || value.equals(null)) {
            return "null";
        }
        if (value instanceof JSONString js) {
            String str = js.toJSONString();
            if (str == null) {
                throw new JSONException("Bad value from toJSONString: null");
            }
            return str;
        }
        if (value instanceof Number num) {
            return JSONObject.numberToString(num);
        }
        if (value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof Map<?, ?> map) {
            return renderCanonicalJson(new JSONObject(map));
        }
        if (value instanceof Collection<?> col) {
            return renderCanonicalJson(new JSONArray(col));
        }
        if (value.getClass().isArray()) {
            return renderCanonicalJson(new JSONArray(value));
        }
        return JSONObject.quote(value.toString());
    }

    private static PublicKey decodePublicKey(String encoded) {
        if (encoded == null || !encoded.startsWith("0")) {
            return null;
        }
        try {
            byte[] der = Base64.getDecoder().decode(encoded.substring(1));
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    private static PrivateKey decodePrivateKey(String encoded) {
        if (encoded == null || !encoded.startsWith("0")) {
            return null;
        }
        try {
            byte[] der = Base64.getDecoder().decode(encoded.substring(1));
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }
}
