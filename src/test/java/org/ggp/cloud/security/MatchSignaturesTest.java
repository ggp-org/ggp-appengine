package org.ggp.cloud.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import external.JSON.JSONObject;
import org.ggp.base.util.crypto.BaseCryptography;
import org.ggp.base.util.crypto.SignableJSON;
import org.junit.jupiter.api.Test;

class MatchSignaturesTest {
    @Test
    void signsWithA1Sha256AndVerifiesValidAndRejectsTamperedOrWrongKey() throws Exception {
        BaseCryptography.EncodedKeyPair kp = BaseCryptography.generateKeys();
        BaseCryptography.EncodedKeyPair other = BaseCryptography.generateKeys();

        JSONObject obj = new JSONObject();
        obj.put("matchId", "tiltyard.ticTacToe.v1");
        obj.put("isCompleted", true);

        assertFalse(MatchSignatures.isSignedJson(obj));
        MatchSignatures.signJson(obj, kp.thePublicKey, kp.thePrivateKey);

        assertTrue(MatchSignatures.isSignedJson(obj));
        assertTrue(obj.getString(MatchSignatures.SIG_FIELD).startsWith(MatchSignatures.PREFIX_V1_SHA256));
        assertTrue(MatchSignatures.verifySignedJson(obj));

        // Double signing is rejected
        assertThrows(IllegalStateException.class, () -> MatchSignatures.signJson(obj, kp.thePublicKey, kp.thePrivateKey));

        // Tampered payload rejected
        JSONObject tampered = new JSONObject(obj.toString());
        tampered.put("isCompleted", false);
        assertFalse(MatchSignatures.verifySignedJson(tampered));

        // Wrong public key rejected
        JSONObject wrongKey = new JSONObject(obj.toString());
        wrongKey.put(MatchSignatures.PK_FIELD, other.thePublicKey);
        assertFalse(MatchSignatures.verifySignedJson(wrongKey));

        // Unknown version prefix rejected
        JSONObject unknownPrefix = new JSONObject(obj.toString());
        unknownPrefix.put(
            MatchSignatures.SIG_FIELD,
            "A2" + obj.getString(MatchSignatures.SIG_FIELD).substring(2)
        );
        assertFalse(MatchSignatures.verifySignedJson(unknownPrefix));

        // Corrupted base64 rejected cleanly
        JSONObject badBase64 = new JSONObject(obj.toString());
        badBase64.put(MatchSignatures.SIG_FIELD, "A1!!!not-base64!!!");
        assertFalse(MatchSignatures.verifySignedJson(badBase64));
    }

    @Test
    void verifiesLegacyA0Sha1SignaturesFromGgpBase() throws Exception {
        BaseCryptography.EncodedKeyPair kp = BaseCryptography.generateKeys();

        JSONObject obj = new JSONObject();
        obj.put("matchId", "legacy.match.0");
        SignableJSON.signJSON(obj, kp.thePublicKey, kp.thePrivateKey);

        assertTrue(obj.getString(MatchSignatures.SIG_FIELD).startsWith(MatchSignatures.PREFIX_V0_SHA1));
        assertTrue(MatchSignatures.isSignedJson(obj));
        assertTrue(MatchSignatures.verifySignedJson(obj));

        JSONObject tampered = new JSONObject(obj.toString());
        tampered.put("matchId", "legacy.match.tampered");
        assertFalse(MatchSignatures.verifySignedJson(tampered));
    }

    @Test
    void returnsFalseForNonStringSignatureOrPublicKey() throws Exception {
        JSONObject badSig = new JSONObject();
        badSig.put("matchId", "m1");
        badSig.put(MatchSignatures.PK_FIELD, "0abc");
        badSig.put(MatchSignatures.SIG_FIELD, 12345);
        assertFalse(MatchSignatures.verifySignedJson(badSig));

        JSONObject badPk = new JSONObject();
        badPk.put("matchId", "m1");
        badPk.put(MatchSignatures.PK_FIELD, 12345);
        badPk.put(MatchSignatures.SIG_FIELD, "A1abc");
        assertFalse(MatchSignatures.verifySignedJson(badPk));
    }
}
