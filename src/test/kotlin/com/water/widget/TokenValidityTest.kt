package com.water.widget

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TokenValidityTest {
    @Test fun separatesValidExpiredLimitedAndFailed() {
        assertEquals(TokenValidity.VALID, TokenValidity.from(JSONObject("""{"code":0}""")))
        assertEquals(TokenValidity.EXPIRED, TokenValidity.from(JSONObject("""{"code":-99}""")))
        assertEquals(TokenValidity.LIMITED, TokenValidity.from(JSONObject("""{"code":-98}""")))
        assertEquals(TokenValidity.FAILED, TokenValidity.from(JSONObject("""{"code":-1}""")))
        assertEquals(TokenValidity.FAILED, TokenValidity.from(null))
        assertEquals(TokenValidity.FAILED, TokenValidity.from(JSONObject()))
    }
}
