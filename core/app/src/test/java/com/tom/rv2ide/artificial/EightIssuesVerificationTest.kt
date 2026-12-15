/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Verification unit tests for the 8 issues resolved in this phase.
 */

package com.tom.rv2ide.artificial

import com.tom.rv2ide.artificial.discovery.ModelDiscoveryService
import com.tom.rv2ide.artificial.transport.OpenAICompatibleAdapter
import com.tom.rv2ide.editor.language.treesitter.CppAutoComplete
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EightIssuesVerificationTest {

    // 1. Tool Call Markup Stripping (Fix for Screenshot 4: </tool_calls:6124c78e> leak)
    @Test
    fun testStripToolCallMarkup() {
        val inputWithClosingTag = """
            We need to inspect the directory.
            </tool_calls:6124c78e>
        """.trimIndent()
        val cleaned = OpenAICompatibleAdapter.stripToolCallMarkup(inputWithClosingTag)
        assertFalse("Should not contain leaked closing tag", cleaned.contains("tool_calls"))
        assertEquals("We need to inspect the directory.", cleaned)

        val inputWithFullBlock = """
            I am listing the files:
            <tool_calls:6124c78e>
            {"name": "list_directory", "arguments": {"path": "."}}
            </tool_calls:6124c78e>
            Done.
        """.trimIndent()
        val cleanedBlock = OpenAICompatibleAdapter.stripToolCallMarkup(inputWithFullBlock)
        assertFalse(cleanedBlock.contains("tool_calls"))
        assertFalse(cleanedBlock.contains("list_directory"))
        assertEquals("I am listing the files:\n\nDone.", cleanedBlock)

        val inputWithSpecialTag = """
            <|tool_call|>{"name": "test_tool"}<|/tool_call|>
            Hello developer!
        """.trimIndent()
        val cleanedSpecial = OpenAICompatibleAdapter.stripToolCallMarkup(inputWithSpecialTag)
        assertEquals("Hello developer!", cleanedSpecial)
    }

    // 2. Inline Tool Call Extraction (Fix for Screenshot 4 & 5: Models outputting tool calls inline)
    @Test
    fun testExtractInlineToolCalls() {
        val adapter = OpenAICompatibleAdapter()
        val payload = """
            <thought>Let's inspect the game files</thought>
            <tool_calls:6124c78e>
            {"name": "list_directory", "arguments": {"path": "game/assets"}}
            </tool_calls:6124c78e>
        """.trimIndent()

        // Construct valid JSON response
        val choiceObj = org.json.JSONObject().apply {
            put("index", 0)
            put("message", org.json.JSONObject().apply {
                put("role", "assistant")
                put("content", payload)
            })
            put("finish_reason", "stop")
        }
        val rootObj = org.json.JSONObject().apply {
            put("id", "chatcmpl-test")
            put("model", "xKiro-stealth")
            put("choices", org.json.JSONArray().put(choiceObj))
        }
        val jsonResponse = rootObj.toString()

        val parsed = adapter.parseNonStreamingResponse(jsonResponse, "xKiro-stealth")
        assertEquals(1, parsed.toolCalls.size)
        assertEquals("list_directory", parsed.toolCalls[0].name)
        assertTrue(parsed.toolCalls[0].argumentsJson.contains("game/assets"))
        // Check that leaked tool markup is stripped from text
        assertFalse("Text should not contain tool call tags", parsed.text.contains("tool_calls:6124c78e"))
    }

    // 3. IntelliSense Reverse Engineering, Mod Menu & Hooking Additions (Issue 8)
    @Test
    fun testReverseEngineeringAndModdingIntelliSense() {
        val catalogs = CppAutoComplete.ALL_CATALOGS

        val floatingMenu = catalogs.find { it.label == "floating_mod_menu" }
        assertNotNull("floating_mod_menu snippet should exist", floatingMenu)
        assertTrue(floatingMenu!!.insertText.contains("ROXUM Mod Menu"))
        assertTrue(floatingMenu.insertText.contains("God Mode"))

        val and64Hook = catalogs.find { it.label == "and64_inline_hook" }
        assertNotNull("and64_inline_hook snippet should exist", and64Hook)
        assertTrue(and64Hook!!.insertText.contains("A64HookFunction"))

        val shadowhook = catalogs.find { it.label == "shadowhook_hook" }
        assertNotNull("shadowhook_hook snippet should exist", shadowhook)
        assertTrue(shadowhook!!.insertText.contains("shadowhook_hook_sym_name"))

        val zygisk = catalogs.find { it.label == "zygisk_module" }
        assertNotNull("zygisk_module snippet should exist", zygisk)
        assertTrue(zygisk!!.insertText.contains("REGISTER_ZYGISK_MODULE"))

        val arm64Nop = catalogs.find { it.label == "arm64_patch_nop" }
        assertNotNull("arm64_patch_nop snippet should exist", arm64Nop)
        assertTrue(arm64Nop!!.insertText.contains("0xD503201F"))

        val worldToScreen = catalogs.find { it.label == "world_to_screen_esp" }
        assertNotNull("world_to_screen_esp snippet should exist", worldToScreen)
        assertTrue(worldToScreen!!.insertText.contains("WorldToScreen"))

        val imguiEsp = catalogs.find { it.label == "imgui_esp_box" }
        assertNotNull("imgui_esp_box snippet should exist", imguiEsp)
        assertTrue(imguiEsp!!.insertText.contains("DrawESPBox"))

        val bypassSsl = catalogs.find { it.label == "bypass_ssl_pinning" }
        assertNotNull("bypass_ssl_pinning snippet should exist", bypassSsl)
        assertTrue(bypassSsl!!.insertText.contains("SSL_CTX_set_custom_verify"))

        val bypassRoot = catalogs.find { it.label == "bypass_root_check" }
        assertNotNull("bypass_root_check snippet should exist", bypassRoot)
        assertTrue(bypassRoot!!.insertText.contains("hook_access"))
    }
}
