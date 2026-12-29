package org.ggp.cloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import external.JSON.JSONObject;
import java.util.List;
import org.ggp.base.player.gamer.statemachine.sample.SampleSearchLightGamer;
import org.ggp.base.player.request.factory.RequestFactory;
import org.ggp.base.player.request.grammar.Request;
import org.ggp.base.util.crypto.BaseCryptography;
import org.ggp.base.util.crypto.BaseHashing;
import org.ggp.base.util.crypto.SignableJSON;
import org.ggp.base.util.game.Game;
import org.ggp.base.util.statemachine.Role;
import org.ggp.base.util.statemachine.implementation.prover.ProverStateMachine;
import org.junit.jupiter.api.Test;

class GgpBaseCompatTest {
    private static final String MINIMAL_GAME = """
        (role white)
        (init (step 0))
        (legal white noop)
        (next (step 1))
        (terminal (true (step 1)))
        (goal white 100)
        """;

    @Test
    void cryptoAndSigningWorkOnJdk21() throws Exception {
        BaseCryptography.EncodedKeyPair kp = BaseCryptography.generateKeys();
        assertNotNull(kp.thePublicKey);
        assertNotNull(kp.thePrivateKey);

        JSONObject obj = new JSONObject();
        obj.put("matchId", "compat-test");
        SignableJSON.signJSON(obj, kp.thePublicKey, kp.thePrivateKey);
        assertTrue(SignableJSON.isSignedJSON(obj));
        assertTrue(SignableJSON.verifySignedJSON(obj));

        String hash = BaseHashing.computeSHA1Hash(kp.thePublicKey);
        assertEquals(40, hash.length());
    }

    @Test
    void gameProverAndSampleSearchLightGamerWorkOnJdk21() throws Exception {
        Game game = Game.createEphemeralGame(Game.preprocessRulesheet(MINIMAL_GAME));
        List<Role> roles = Role.computeRoles(game.getRules());
        assertEquals(1, roles.size());

        ProverStateMachine sm = new ProverStateMachine();
        sm.initialize(game.getRules());
        assertFalse(sm.isTerminal(sm.getInitialState()));

        SampleSearchLightGamer gamer = new SampleSearchLightGamer();
        Request infoReq = new RequestFactory().create(gamer, "( INFO )");
        String infoResp = infoReq.process(System.currentTimeMillis());
        assertNotNull(infoResp);
        assertTrue(infoResp.contains("available"));
    }
}
