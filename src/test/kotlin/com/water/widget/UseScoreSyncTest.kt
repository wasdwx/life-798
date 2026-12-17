package com.water.widget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UseScoreSyncTest {
    private fun master(useScore: Any?): JSONObject {
        val account = JSONObject()
        if (useScore != null) account.put("useScore", useScore)
        return JSONObject()
            .put("code", 0)
            .put("data", JSONObject().put("account", account))
    }

    @Test fun defaultIsEnabled() {
        assertTrue(UseScorePreference.DEFAULT_ENABLED)
    }

    @Test fun writeSuccessRequiresCodeZero() {
        assertTrue(UseScoreSync.evaluateWrite(JSONObject().put("code", 0)))
        assertFalse(UseScoreSync.evaluateWrite(JSONObject().put("code", -1).put("msg", "验签失败")))
        assertFalse(UseScoreSync.evaluateWrite(null))
    }

    @Test fun readExtractsOnlyValidPreferenceBit() {
        assertEquals(1, UseScoreSync.evaluateRead(master(1)))
        assertEquals(0, UseScoreSync.evaluateRead(master(0)))
        assertEquals(0, UseScoreSync.evaluateRead(master(null)))
        assertNull(UseScoreSync.evaluateRead(master("yes")))
        assertNull(UseScoreSync.evaluateRead(JSONObject().put("code", -99)))
        assertNull(UseScoreSync.evaluateRead(null))
    }

    @Test fun decideSkipsRedundantWrite() {
        assertTrue(UseScoreSync.decide(1, true))
        assertFalse(UseScoreSync.decide(0, true))
        assertFalse(UseScoreSync.decide(null, true))
        assertTrue(UseScoreSync.decide(0, false))
    }

    @Test fun outcomeRequiresWriteAndReadBackAgreement() {
        assertEquals(UseScoreSync.Outcome.ENABLED, UseScoreSync.outcome(true, 1, true))
        assertEquals(UseScoreSync.Outcome.FAILED, UseScoreSync.outcome(true, 0, true))
        assertEquals(UseScoreSync.Outcome.FAILED, UseScoreSync.outcome(true, null, true))
        assertEquals(UseScoreSync.Outcome.FAILED, UseScoreSync.outcome(false, 1, true))
        assertEquals(UseScoreSync.Outcome.ENABLED, UseScoreSync.outcome(true, 0, false))
    }
}
