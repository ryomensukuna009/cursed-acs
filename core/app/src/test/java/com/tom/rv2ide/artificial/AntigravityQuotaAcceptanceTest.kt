/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Acceptance and Regression Tests for Real Antigravity Quota Intelligence.
 */

package com.tom.rv2ide.artificial

import com.tom.rv2ide.artificial.quota.AntigravityQuotaBucketId
import com.tom.rv2ide.artificial.quota.AntigravityQuotaCoordinator
import com.tom.rv2ide.artificial.quota.AntigravityQuotaMapper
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AntigravityQuotaAcceptanceTest {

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

    private fun createStandardResponseJson(
        g5hFrac: Double = 0.85,
        gWeeklyFrac: Double = 0.92,
        tp5hFrac: Double = 0.60,
        tpWeeklyFrac: Double = 0.75
    ): JSONObject {
        val root = JSONObject()
        val groups = JSONArray()

        // 1. Gemini group
        val gGroup = JSONObject().apply {
            put("groupId", "gemini")
            put("displayName", "Google Gemini")
            val bArr = JSONArray().apply {
                put(JSONObject().apply {
                    put("window", "5h")
                    put("displayName", "Gemini 5-Hour Limit")
                    put("remainingFraction", g5hFrac)
                    put("resetTime", "2026-11-03T18:00:00Z")
                })
                put(JSONObject().apply {
                    put("window", "weekly")
                    put("displayName", "Gemini Weekly (7-Day)")
                    put("remainingFraction", gWeeklyFrac)
                    put("resetTime", "2026-11-08T00:00:00Z")
                })
            }
            put("buckets", bArr)
        }
        groups.put(gGroup)

        // 2. Third-Party / Claude / GPT group
        val tpGroup = JSONObject().apply {
            put("groupId", "claude_gpt")
            put("displayName", "Claude & GPT Models")
            val bArr = JSONArray().apply {
                put(JSONObject().apply {
                    put("window", "5h")
                    put("displayName", "Third-Party 5-Hour")
                    put("remainingFraction", tp5hFrac)
                    put("resetTime", "2026-11-03T19:30:00Z")
                })
                put(JSONObject().apply {
                    put("window", "weekly")
                    put("displayName", "Third-Party Weekly")
                    put("remainingFraction", tpWeeklyFrac)
                    put("resetTime", "2026-11-08T00:00:00Z")
                })
            }
            put("buckets", bArr)
        }
        groups.put(tpGroup)

        root.put("groups", groups)
        return root
    }

    @Test
    fun testAllFourBucketsPresentAndAccurate() {
        val json = createStandardResponseJson(0.75, 0.90, 0.50, 0.80)

        val g5h = g5hParser.parse(json, now)
        val gWeekly = gWeeklyParser.parse(json, now)
        val tp5h = tp5hParser.parse(json, now)
        val tpWeekly = tpWeeklyParser.parse(json, now)

        assertTrue("G5h should be Fresh", g5h is AntigravityQuotaState.Fresh)
        assertTrue("GWeekly should be Fresh", gWeekly is AntigravityQuotaState.Fresh)
        assertTrue("TP5h should be Fresh", tp5h is AntigravityQuotaState.Fresh)
        assertTrue("TPWeekly should be Fresh", tpWeekly is AntigravityQuotaState.Fresh)

        assertEquals(75.0, (g5h as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertEquals(90.0, (gWeekly as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertEquals(50.0, (tp5h as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertEquals(80.0, (tpWeekly as AntigravityQuotaState.Fresh).percentage, 0.01)

        assertEquals("2026-11-03T18:00:00Z", g5h.resetTimeIso)
    }

    @Test
    fun testOnlyGeminiBucketsPresent_ThirdPartyMarkedNotApplicable() {
        val root = JSONObject()
        val groups = JSONArray().apply {
            put(JSONObject().apply {
                put("groupId", "gemini")
                put("displayName", "Google Gemini")
                put("buckets", JSONArray().apply {
                    put(JSONObject().apply {
                        put("window", "5h")
                        put("remainingFraction", 0.95)
                    })
                    put(JSONObject().apply {
                        put("window", "weekly")
                        put("remainingFraction", 1.0)
                    })
                })
            })
        }
        root.put("groups", groups)

        val g5h = g5hParser.parse(root, now)
        val tp5h = tp5hParser.parse(root, now)
        val tpWeekly = tpWeeklyParser.parse(root, now)

        assertTrue(g5h is AntigravityQuotaState.Fresh)
        // Crucial requirement: Must NOT display fake 100% when third-party does not exist!
        assertTrue("TP5h must be NotApplicable", tp5h is AntigravityQuotaState.NotApplicable)
        assertTrue("TPWeekly must be NotApplicable", tpWeekly is AntigravityQuotaState.NotApplicable)
        assertFalse(tp5h.isAvailable)
    }

    @Test
    fun testOnlyThirdPartyBucketsPresent() {
        val root = JSONObject()
        val groups = JSONArray().apply {
            put(JSONObject().apply {
                put("groupId", "claude_gpt")
                put("displayName", "Claude & GPT Models")
                put("buckets", JSONArray().apply {
                    put(JSONObject().apply {
                        put("window", "5h")
                        put("remainingFraction", 0.40)
                    })
                    put(JSONObject().apply {
                        put("window", "weekly")
                        put("remainingFraction", 0.65)
                    })
                })
            })
        }
        root.put("groups", groups)

        val g5h = g5hParser.parse(root, now)
        val tp5h = tp5hParser.parse(root, now)

        assertTrue("G5h should be Unavailable", g5h is AntigravityQuotaState.Unavailable)
        assertTrue("TP5h should be Fresh", tp5h is AntigravityQuotaState.Fresh)
        assertEquals(40.0, (tp5h as AntigravityQuotaState.Fresh).percentage, 0.01)
    }

    @Test
    fun testOneBucketMissing_IsolationGuaranteed() {
        val json = createStandardResponseJson()
        // Corrupt GWeekly by removing its window
        val groups = json.getJSONArray("groups")
        val gGroup = groups.getJSONObject(0)
        gGroup.put("buckets", JSONArray().apply {
            put(JSONObject().apply {
                put("window", "5h")
                put("remainingFraction", 0.70)
            })
            // Missing weekly bucket completely
        })

        val g5h = g5hParser.parse(json, now)
        val gWeekly = gWeeklyParser.parse(json, now)
        val tp5h = tp5hParser.parse(json, now)

        assertTrue("G5h should succeed independently", g5h is AntigravityQuotaState.Fresh)
        assertEquals(70.0, (g5h as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertTrue("GWeekly should be Unavailable", gWeekly is AntigravityQuotaState.Unavailable)
        assertTrue("TP5h should succeed independently", tp5h is AntigravityQuotaState.Fresh)
    }

    @Test
    fun testOneBucketReturnsZeroRemaining() {
        val json = createStandardResponseJson(g5hFrac = 0.0, gWeeklyFrac = 0.50)

        val g5h = g5hParser.parse(json, now)
        val gWeekly = gWeeklyParser.parse(json, now)

        assertTrue(g5h is AntigravityQuotaState.Fresh)
        assertEquals(0.0, (g5h as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertEquals(0.0, g5h.fraction, 0.01)
        assertTrue(gWeekly is AntigravityQuotaState.Fresh)
        assertEquals(50.0, (gWeekly as AntigravityQuotaState.Fresh).percentage, 0.01)
    }

    @Test
    fun testWeeklyExhaustedWithFiveHourRefreshUnavailable_AccurateRepresentation() {
        // Requirement: When weekly quota reaches zero and five-hour refresh no longer applies,
        // represent accurately and do NOT invent a 5-hour reset time!
        val json = createStandardResponseJson(g5hFrac = 0.0, gWeeklyFrac = 0.0)

        val gWeekly = gWeeklyParser.parse(json, now)
        assertTrue(gWeekly is AntigravityQuotaState.Fresh)
        assertEquals(0.0, (gWeekly as AntigravityQuotaState.Fresh).fraction, 0.01)

        val isWeeklyExhausted = (gWeekly.fraction <= 0.0)
        val g5h = g5hParser.parse(json, now, isWeeklyExhausted = isWeeklyExhausted)

        assertTrue(g5h is AntigravityQuotaState.Fresh)
        assertEquals(0.0, (g5h as AntigravityQuotaState.Fresh).percentage, 0.01)
        assertNull("Reset time must NOT be invented when weekly is exhausted", g5h.resetTimeIso)
    }

    @Test
    fun testMissingResetTime_HandledSafely() {
        val root = JSONObject().apply {
            put("groups", JSONArray().apply {
                put(JSONObject().apply {
                    put("groupId", "gemini")
                    put("displayName", "Google Gemini")
                    put("buckets", JSONArray().apply {
                        put(JSONObject().apply {
                            put("window", "5h")
                            put("remainingFraction", 0.85)
                            // No resetTime
                        })
                    })
                })
            })
        }

        val g5h = g5hParser.parse(root, now)
        assertTrue(g5h is AntigravityQuotaState.Fresh)
        val fresh = g5h as AntigravityQuotaState.Fresh
        assertNull(fresh.resetTimeIso)
        assertEquals("", fresh.countdown)
        assertEquals(85.0, fresh.percentage, 0.01)
    }

    @Test
    fun testInvalidOrMalformedFraction_HandledSafely() {
        val root = JSONObject().apply {
            put("groups", JSONArray().apply {
                put(JSONObject().apply {
                    put("groupId", "gemini")
                    put("displayName", "Google Gemini")
                    put("buckets", JSONArray().apply {
                        put(JSONObject().apply {
                            put("window", "5h")
                            put("remainingFraction", "invalid_string")
                        })
                    })
                })
            })
        }

        val g5h = g5hParser.parse(root, now)
        // Must fail gracefully into Unavailable or Error without crashing
        assertTrue(g5h is AntigravityQuotaState.Unavailable || g5h is AntigravityQuotaState.Error)
    }

    @Test
    fun testUnknownFutureQuotaGroup_PreservedWithoutCrashing() {
        val root = JSONObject().apply {
            put("groups", JSONArray().apply {
                put(JSONObject().apply {
                    put("groupId", "future_quantum_models")
                    put("displayName", "Future Quantum Models Group")
                    put("buckets", JSONArray().apply {
                        put(JSONObject().apply {
                            put("window", "5h")
                            put("remainingFraction", 0.99)
                        })
                    })
                })
            })
        }

        val g5h = g5hParser.parse(root, now)
        val tp5h = tp5hParser.parse(root, now)

        assertTrue(g5h is AntigravityQuotaState.Unavailable)
        assertTrue(tp5h is AntigravityQuotaState.NotApplicable)
    }

    @Test
    fun testStaleStateTransitionPreservesPreviousData() {
        val fresh = AntigravityQuotaState.Fresh(
            bucketId = AntigravityQuotaBucketId.GEMINI_FIVE_HOUR,
            fraction = 0.72,
            percentage = 72.0,
            resetTimeIso = "2026-11-03T18:00:00Z",
            countdown = "Resets in 2h",
            lastSyncTimeMs = now - 300_000L,
            group = "gemini"
        )

        val ui = AntigravityQuotaMapper.mapToUi(fresh, "Gemini 5-Hour", "#22C55E")
        assertEquals("72%", ui.valueText)
        assertEquals(72, ui.progress)
        assertTrue(ui.isAvailable)

        // Transition to Stale
        val stale = AntigravityQuotaState.Stale(
            bucketId = fresh.bucketId,
            fraction = fresh.fraction,
            percentage = fresh.percentage,
            resetTimeIso = fresh.resetTimeIso,
            countdown = fresh.countdown,
            lastSyncTimeMs = fresh.lastSyncTimeMs,
            group = fresh.group,
            reason = "Network unreachable"
        )

        val staleUi = AntigravityQuotaMapper.mapToUi(stale, "Gemini 5-Hour", "#22C55E")
        assertTrue(staleUi.valueText.contains("72% (Cached)"))
        assertEquals(72, staleUi.progress)
        assertTrue(staleUi.isAvailable)
        assertTrue(staleUi.freshnessText.contains("Stale"))
    }

    @Test
    fun testBackendErrorStateMapping() {
        val err401 = AntigravityQuotaState.Error(
            bucketId = AntigravityQuotaBucketId.GEMINI_FIVE_HOUR,
            error = null,
            httpStatus = 401,
            message = "Authentication rejected"
        )
        val ui401 = AntigravityQuotaMapper.mapToUi(err401, "Gemini 5-Hour", "#22C55E")
        assertEquals("401 Unauthorized", ui401.valueText)
        assertFalse(ui401.isAvailable)

        val err429 = AntigravityQuotaState.Error(
            bucketId = AntigravityQuotaBucketId.GEMINI_FIVE_HOUR,
            error = null,
            httpStatus = 429,
            message = "Rate limit hit"
        )
        val ui429 = AntigravityQuotaMapper.mapToUi(err429, "Gemini 5-Hour", "#22C55E")
        assertEquals("429 Rate Limited", ui429.valueText)

        val err503 = AntigravityQuotaState.Error(
            bucketId = AntigravityQuotaBucketId.GEMINI_FIVE_HOUR,
            error = null,
            httpStatus = 503,
            message = "Service unavailable"
        )
        val ui503 = AntigravityQuotaMapper.mapToUi(err503, "Gemini 5-Hour", "#22C55E")
        assertEquals("Backend Error (503)", ui503.valueText)
    }

    @Test
    fun testDisabledBucketReturnsUnavailableOrNotApplicable() {
        val root = JSONObject().apply {
            put("groups", JSONArray().apply {
                put(JSONObject().apply {
                    put("groupId", "gemini")
                    put("displayName", "Google Gemini")
                    put("buckets", JSONArray().apply {
                        put(JSONObject().apply {
                            put("window", "5h")
                            put("remainingFraction", 0.50)
                            put("disabled", true)
                        })
                        put(JSONObject().apply {
                            put("window", "weekly")
                            put("remainingFraction", 0.70)
                            put("disabled", true)
                        })
                    })
                })
                put(JSONObject().apply {
                    put("groupId", "claude_gpt")
                    put("displayName", "Claude & GPT Models")
                    put("buckets", JSONArray().apply {
                        put(JSONObject().apply {
                            put("window", "5h")
                            put("remainingFraction", 0.80)
                            put("disabled", true)
                        })
                        put(JSONObject().apply {
                            put("window", "weekly")
                            put("remainingFraction", 0.90)
                            put("disabled", true)
                        })
                    })
                })
            })
        }

        val g5h = g5hParser.parse(root, now)
        val gWeekly = gWeeklyParser.parse(root, now)
        val tp5h = tp5hParser.parse(root, now)
        val tpWeekly = tpWeeklyParser.parse(root, now)

        assertTrue("G5h with disabled=true must be Unavailable", g5h is AntigravityQuotaState.Unavailable)
        assertTrue("GWeekly with disabled=true must be Unavailable", gWeekly is AntigravityQuotaState.Unavailable)
        assertTrue("TP5h with disabled=true must be NotApplicable", tp5h is AntigravityQuotaState.NotApplicable)
        assertTrue("TPWeekly with disabled=true must be NotApplicable", tpWeekly is AntigravityQuotaState.NotApplicable)
    }

    @Test
    fun testCoordinatorCacheDeduplication() {
        val coordinator = AntigravityQuotaCoordinator()
        assertFalse("New coordinator cache should not be fresh initially", coordinator.isCacheFresh())
    }
}
