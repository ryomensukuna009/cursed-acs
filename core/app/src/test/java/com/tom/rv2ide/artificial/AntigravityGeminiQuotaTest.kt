package com.tom.rv2ide.artificial

import com.tom.rv2ide.artificial.quota.AntigravityQuotaBucketId
import com.tom.rv2ide.artificial.quota.AntigravityQuotaCoordinator
import com.tom.rv2ide.artificial.quota.AntigravityQuotaState
import com.tom.rv2ide.artificial.quota.GeminiFiveHourQuotaParser
import com.tom.rv2ide.artificial.quota.GeminiWeeklyQuotaParser
import com.tom.rv2ide.artificial.quota.ThirdPartyFiveHourQuotaParser
import com.tom.rv2ide.artificial.quota.ThirdPartyWeeklyQuotaParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Validates BUG-07: Antigravity Gemini quota parsing when Google backend returns
 * companion models with default quotaInfo, rolling 5h resets, and independent 3p quotas.
 */
class AntigravityGeminiQuotaTest {

    private lateinit var g5hParser: GeminiFiveHourQuotaParser
    private lateinit var gWeeklyParser: GeminiWeeklyQuotaParser
    private lateinit var tp5hParser: ThirdPartyFiveHourQuotaParser
    private lateinit var tpWeeklyParser: ThirdPartyWeeklyQuotaParser

    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        g5hParser = GeminiFiveHourQuotaParser()
        gWeeklyParser = GeminiWeeklyQuotaParser()
        tp5hParser = ThirdPartyFiveHourQuotaParser()
        tpWeeklyParser = ThirdPartyWeeklyQuotaParser()
    }

    @Test
    fun testRealWorldGoogleAvailableModelsResponseGeminiBothQuotasShow() {
        // Simulates Google Antigravity companion endpoint response
        val root = JSONObject().apply {
            val models = JSONObject().apply {
                put("gemini-2.5-pro", JSONObject().apply {
                    put("displayName", "Gemini 2.5 Pro")
                    put("quotaInfo", JSONObject()) // unthrottled, empty quotaInfo
                })
                put("gemini-2.5-flash", JSONObject().apply {
                    put("displayName", "Gemini 2.5 Flash")
                    put("quotaInfo", JSONObject())
                })
                put("claude-3-7-sonnet", JSONObject().apply {
                    put("displayName", "Claude 3.7 Sonnet")
                    put("quotaInfo", JSONObject().apply {
                        put("remainingFraction", 0.72)
                        put("weeklyQuota", JSONObject().apply {
                            put("remainingFraction", 0.88)
                        })
                    })
                })
            }
            put("models", models)
        }

        val g5h = g5hParser.parse(root, now)
        val gWeekly = gWeeklyParser.parse(root, now)
        val tp5h = tp5hParser.parse(root, now)
        val tpWeekly = tpWeeklyParser.parse(root, now)

        // Gemini 5h and Weekly must BOTH show Fresh data (100% available)
        assertTrue("Gemini 5h must be Fresh", g5h is AntigravityQuotaState.Fresh)
        assertEquals(100.0, (g5h as AntigravityQuotaState.Fresh).percentage, 0.01)

        assertTrue("Gemini Weekly must be Fresh", gWeekly is AntigravityQuotaState.Fresh)
        assertEquals(100.0, (gWeekly as AntigravityQuotaState.Fresh).percentage, 0.01)

        // Third-party must also remain accurate and untouched
        assertTrue("Third-party 5h must be Fresh", tp5h is AntigravityQuotaState.Fresh)
        assertEquals(72.0, (tp5h as AntigravityQuotaState.Fresh).percentage, 0.01)

        assertTrue("Third-party Weekly must be Fresh", tpWeekly is AntigravityQuotaState.Fresh)
        assertEquals(88.0, (tpWeekly as AntigravityQuotaState.Fresh).percentage, 0.01)
    }

    @Test
    fun testRealWorldThrottledGeminiSessionReturnsZeroWithCountdown() {
        val root = JSONObject().apply {
            val models = JSONObject().apply {
                put("gemini-2.5-pro", JSONObject().apply {
                    put("displayName", "Gemini 2.5 Pro")
                    put("quotaInfo", JSONObject().apply {
                        put("resetTime", "2026-11-06T12:00:00Z")
                    })
                })
            }
            put("models", models)
        }

        val g5h = g5hParser.parse(root, now)
        assertTrue("Gemini 5h must be Fresh", g5h is AntigravityQuotaState.Fresh)
        assertEquals(0.0, (g5h as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertNotNull(g5h.resetTimeIso)
    }
}
