package com.tom.rv2ide.artificial.transport

import com.tom.rv2ide.artificial.auth.AntigravityManager
import com.tom.rv2ide.artificial.exceptions.MalformedApiResponseException
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.UrlNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader

class OpenAICompatibleAdapter : ProtocolAdapter {

    override val supportedProtocols: Set<ApiProtocol> = setOf(
        ApiProtocol.OPENAI_COMPATIBLE,
        ApiProtocol.OPENROUTER,
        ApiProtocol.GEMINI_OPENAI,
        ApiProtocol.CUSTOM_GENERIC
    )

    override fun buildHttpRequest(
        request: UnifiedChatRequest,
        apiKey: String?
    ): BuiltHttpRequest {
        val cleanKey = apiKey?.trim().orEmpty()
        val parsedHost = runCatching {
            java.net.URI(request.profile.baseUrl.trim()).host?.lowercase(java.util.Locale.ROOT)
        }.getOrNull().orEmpty()
        val isCustomProfile = request.profile.id.startsWith("custom_", ignoreCase = true)

        fun hostMatches(vararg exactOrSuffixHosts: String): Boolean {
            if (parsedHost.isEmpty()) return false
            return exactOrSuffixHosts.any { target ->
                parsedHost == target || parsedHost.endsWith(".$target")
            }
        }

        val isChatGptHost = hostMatches("openai.com", "chatgpt.com")
        val isChatGptOAuth = (!isCustomProfile && (
            request.profile.id.equals("openai", ignoreCase = true) ||
                request.profile.id.equals("chatgpt", ignoreCase = true) ||
                isChatGptHost
            ) || isChatGptHost) &&
            (cleanKey.startsWith("ey") || cleanKey.length > 150 ||
                request.modelId.contains("terra", ignoreCase = true) ||
                request.modelId.contains("codex", ignoreCase = true) ||
                request.modelId.startsWith("gpt-5", ignoreCase = true) ||
                request.modelId.startsWith("gpt-6", ignoreCase = true))

        val isStrictGrokHost = hostMatches("grok.com", "api.x.ai", "cli-chat-proxy.grok.com")
        val isGrokProfile = isStrictGrokHost || (!isCustomProfile && (
            request.profile.id.equals("grok", ignoreCase = true) ||
                request.profile.id.equals("xai", ignoreCase = true)
            ))
        val isGrokOAuth = isGrokProfile && cleanKey.isNotBlank() && !cleanKey.startsWith("xai-")

        val isKimi = hostMatches("kimi.ai", "moonshot.cn", "moonshot.ai") || (!isCustomProfile &&
            request.profile.id.equals("kimi", ignoreCase = true))

        val isAntigravity = hostMatches("daily-cloudcode-pa.googleapis.com", "cloudcode-pa.googleapis.com") || (!isCustomProfile && (
            request.profile.id.equals("antigravity", ignoreCase = true) ||
                request.profile.id.equals("agy", ignoreCase = true)
            ))

        val isOpenCode = hostMatches("opencode.ai") || (!isCustomProfile && (
            request.profile.id.equals("opencode", ignoreCase = true) ||
                request.profile.id.equals("opencode_zen", ignoreCase = true) ||
                request.profile.id.equals("opencode-zen", ignoreCase = true)
            ))

        val isQwen = hostMatches("qwen.ai", "dashscope-intl.aliyuncs.com", "dashscope.aliyuncs.com") || (!isCustomProfile &&
            request.profile.id.equals("qwen", ignoreCase = true))

        val isGitHubCopilot = hostMatches("githubcopilot.com") || (!isCustomProfile &&
            request.profile.id.equals("github", ignoreCase = true))

        val url = when {
            isChatGptOAuth -> "https://chatgpt.com/backend-api/codex/responses"
            isGrokOAuth -> "https://cli-chat-proxy.grok.com/v1/chat/completions"
            isAntigravity -> "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse"
            isKimi -> {
                if (request.profile.baseUrl.contains("moonshot.cn")) {
                    "https://api.moonshot.cn/v1/chat/completions"
                } else {
                    "https://api.kimi.ai/v1/chat/completions"
                }
            }
            isOpenCode -> {
                val base = request.profile.baseUrl.ifBlank { "https://opencode.ai/zen/v1" }.trimEnd('/')
                "$base/chat/completions"
            }
            isQwen -> {
                if (cleanKey.startsWith("sk-") && request.profile.baseUrl.contains("portal.qwen.ai")) {
                    "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions"
                } else if (!cleanKey.startsWith("sk-") && (request.profile.baseUrl.contains("dashscope") || request.profile.baseUrl.isBlank())) {
                    "https://portal.qwen.ai/v1/chat/completions"
                } else {
                    "${request.profile.baseUrl.trimEnd('/')}/chat/completions"
                }
            }
            isGitHubCopilot -> "https://api.githubcopilot.com/chat/completions"
            else -> {
                val rawUrl = UrlNormalizer.resolveChatEndpoint(
                    baseUrl = request.profile.baseUrl,
                    chatPathOverride = request.profile.chatEndpointPath,
                    protocol = request.profile.protocol,
                    modelId = request.modelId,
                    stream = request.stream
                )
                ProtocolAdapterHelper.applyQueryParamAuthIfNeeded(rawUrl, request.profile, apiKey)
            }
        }

        val headers = ProtocolAdapterHelper.buildCommonHeaders(
            profile = request.profile,
            apiKey = if (isOpenCode && cleanKey.isBlank()) "public" else cleanKey.ifBlank { null },
            acceptSse = request.stream
        )
        if (isOpenCode) {
            headers["User-Agent"] = "opencode/1.0"
            headers["x-opencode-client"] = "acs-mobile"
            headers["Origin"] = "https://opencode.ai"
            headers["Referer"] = "https://opencode.ai/"
        }
        if (isGitHubCopilot) {
            headers["Copilot-Integration-Id"] = "vscode-chat"
            headers["Editor-Version"] = "vscode/1.95.0"
            headers["Editor-Plugin-Version"] = "copilot-chat/0.22.4"
            headers["Openai-Intent"] = "conversation-panel"
            headers["User-Agent"] = "GithubCopilot/1.155.0"
        }
        if (isChatGptOAuth) {
            headers["x-codex-routing-hint"] = "model=${request.modelId}"
        }
        if (isGrokOAuth) {
            headers["X-XAI-Token-Auth"] = "xai-grok-cli"
            headers["User-Agent"] = "GrokCLI/1.0"
        }
        if (isKimi) {
            headers["User-Agent"] = "KimiCLI/1.0"
            headers["X-Msh-Platform"] = "kimi_code_cli"
            headers["X-Msh-Version"] = "1.0.0"
        }
        if (isAntigravity) {
            headers["Authorization"] = "Bearer $cleanKey"
            headers["Content-Type"] = "application/json"
            headers["Accept"] = "text/event-stream"
            headers["User-Agent"] = AntigravityManager.USER_AGENT
            headers["X-Goog-Api-Client"] = "gl-node/22.17.0"
            headers["Client-Metadata"] = """{"ideType":"ANTIGRAVITY","ideName":"antigravity","ideVersion":"${AntigravityManager.getClientVersion()}","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}"""
            if (request.modelId.contains("claude", ignoreCase = true) || request.modelId.contains("thinking", ignoreCase = true)) {
                headers["anthropic-beta"] = "interleaved-thinking-2025-05-14"
            }
        }

        val messagesArray = JSONArray()
        if (!request.systemPrompt.isNullOrBlank()) {
            messagesArray.put(
                JSONObject().apply {
                    put("role", "system")
                    put("content", request.systemPrompt)
                }
            )
        }

        for (msg in request.messages) {
            when (msg.role) {
                ChatRole.SYSTEM -> {
                    messagesArray.put(
                        JSONObject().apply {
                            put("role", "system")
                            put("content", msg.content)
                        }
                    )
                }
                ChatRole.USER -> {
                    val msgObj = JSONObject().apply {
                        put("role", "user")
                        if (!msg.imageBase64.isNullOrBlank()) {
                            val mime = msg.imageMimeType ?: "image/jpeg"
                            val parts = JSONArray().apply {
                                put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", msg.content)
                                })
                                put(JSONObject().apply {
                                    put("type", "image_url")
                                    put("image_url", JSONObject().apply {
                                        put("url", "data:$mime;base64,${msg.imageBase64}")
                                    })
                                })
                            }
                            put("content", parts)
                        } else {
                            put("content", msg.content)
                        }
                    }
                    messagesArray.put(msgObj)
                }
                ChatRole.ASSISTANT -> {
                    val msgObj = JSONObject().apply {
                        put("role", "assistant")
                        if (msg.content.isNotEmpty() || msg.toolCalls.isEmpty()) {
                            put("content", msg.content)
                        } else {
                            put("content", JSONObject.NULL)
                        }
                    }
                    if (msg.toolCalls.isNotEmpty()) {
                        val tcArray = JSONArray()
                        for (tc in msg.toolCalls) {
                            tcArray.put(
                                JSONObject().apply {
                                    put("id", tc.id)
                                    put("type", "function")
                                    put(
                                        "function",
                                        JSONObject().apply {
                                            put("name", tc.name)
                                            put("arguments", tc.argumentsJson.ifBlank { "{}" })
                                        }
                                    )
                                    if (request.profile.protocol == ApiProtocol.GEMINI_OPENAI &&
                                        !isAntigravity &&
                                        !tc.thoughtSignature.isNullOrBlank()
                                    ) {
                                        put(
                                            "extra_content",
                                            JSONObject().put(
                                                "google",
                                                JSONObject().put("thought_signature", tc.thoughtSignature)
                                            )
                                        )
                                    }
                                }
                            )
                        }
                        msgObj.put("tool_calls", tcArray)
                    }
                    messagesArray.put(msgObj)
                }
                ChatRole.TOOL -> {
                    val tr = msg.toolResult
                    messagesArray.put(
                        JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", tr?.toolCallId ?: "call_0")
                            if (!tr?.toolName.isNullOrBlank()) {
                                put("name", tr?.toolName)
                            }
                            put("content", tr?.content ?: msg.content)
                        }
                    )
                }
            }
        }

        val isResponsesApi = isChatGptOAuth ||
            url.substringBefore("?").endsWith("/responses", ignoreCase = true)

        val body = if (isResponsesApi) {
            val inputArr = JSONArray()
            var instructions = request.systemPrompt.orEmpty()

            for (msg in request.messages) {
                when (msg.role) {
                    ChatRole.SYSTEM -> {
                        if (msg.content.isNotBlank()) {
                            instructions = if (instructions.isEmpty()) msg.content else "$instructions\n\n${msg.content}"
                        }
                    }
                    ChatRole.USER -> {
                        val contentArr = JSONArray().apply {
                            put(JSONObject().apply {
                                put("type", "input_text")
                                put("text", msg.content)
                            })
                            if (!msg.imageBase64.isNullOrBlank()) {
                                val mime = msg.imageMimeType ?: "image/jpeg"
                                put(JSONObject().apply {
                                    put("type", "input_image")
                                    put("image_url", "data:$mime;base64,${msg.imageBase64}")
                                })
                            }
                        }
                        inputArr.put(JSONObject().apply {
                            put("type", "message")
                            put("role", "user")
                            put("content", contentArr)
                        })
                    }
                    ChatRole.ASSISTANT -> {
                        val text = msg.content.trim()
                        if (text.isNotEmpty() && text != "\n\n") {
                            val contentArr = JSONArray().apply {
                                put(JSONObject().apply {
                                    put("type", "output_text")
                                    put("text", text)
                                })
                            }
                            inputArr.put(JSONObject().apply {
                                put("type", "message")
                                put("role", "assistant")
                                put("status", "completed")
                                put("content", contentArr)
                            })
                        }
                        for (tc in msg.toolCalls) {
                            inputArr.put(JSONObject().apply {
                                put("type", "function_call")
                                put("call_id", tc.id)
                                put("name", tc.name)
                                put("arguments", tc.argumentsJson.ifBlank { "{}" })
                            })
                        }
                    }
                    ChatRole.TOOL -> {
                        val tr = msg.toolResult
                        inputArr.put(JSONObject().apply {
                            put("type", "function_call_output")
                            put("call_id", tr?.toolCallId ?: "call_0")
                            put("output", tr?.content ?: msg.content)
                        })
                    }
                }
            }

            if (inputArr.length() == 0) {
                val fallbackText = instructions.takeIf { it.isNotBlank() } ?: "Hello"
                inputArr.put(JSONObject().apply {
                    put("type", "message")
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "input_text")
                            put("text", fallbackText)
                        })
                    })
                })
            }

            JSONObject().apply {
                put("model", request.modelId)
                put("instructions", instructions)
                put("input", inputArr)
                put("stream", true)
                put("store", false)
                headers["session_id"]?.let { sessId ->
                    put("prompt_cache_key", sessId)
                }
                val mLower = request.modelId.lowercase()
                if (mLower.contains("o1") || mLower.contains("o3") || mLower.contains("o4") ||
                    mLower.contains("gpt-5") || mLower.contains("gpt-6") || mLower.contains("codex") || mLower.contains("terra") || mLower.contains("reason")) {
                    put("include", JSONArray().apply { put("reasoning.encrypted_content") })
                }

                if (request.tools.isNotEmpty()) {
                    val toolsArr = JSONArray()
                    for (tool in request.tools) {
                        toolsArr.put(JSONObject().apply {
                            put("type", "function")
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", tool.toJsonSchemaObject())
                        })
                    }
                    put("tools", toolsArr)
                    put("tool_choice", "auto")
                }
            }
        } else if (isAntigravity) {
            val rawProject = AntigravityManager.getOrResolveProjectIdSync(cleanKey)
            val resolvedProject = if (rawProject.isBlank() || rawProject == "rising-fact-p41fc") "aicode-consumers" else rawProject
            val baseSysInstruction = "You are Antigravity, a powerful agentic AI assistant designed by the Google Deepmind team working on Advanced Agentic Coding. You are pair programming with a USER to solve their task. Respond in beautifully formatted markdown with clear code blocks."
            val rawSys = if (!request.systemPrompt.isNullOrBlank()) {
                "${request.systemPrompt}\n\n$baseSysInstruction"
            } else {
                baseSysInstruction
            }
            // Google CloudCode endpoint rejects systemInstruction payloads exceeding 6KB
            val fullSys = if (rawSys.length > 5500) {
                rawSys.take(5500) + "\n\n[Guidelines truncated for Antigravity system instruction compliance]"
            } else {
                rawSys
            }

            val targetAntigravityModel = AntigravityManager.resolveAntigravityModel(request.modelId, request.reasoningEffort)
            JSONObject().apply {
                put("project", resolvedProject)
                put("model", targetAntigravityModel)
                put("requestType", "agent")
                put("requestId", "agent-" + java.util.UUID.randomUUID().toString())
                put("userAgent", "antigravity")
                put("request", JSONObject().apply {
                    put("sessionId", java.util.UUID.randomUUID().toString())
                    val contentsArr = JSONArray()
                    var lastModelToolCalls = emptyList<ToolCall>()
                    var msgIdx = 0
                    while (msgIdx < request.messages.size) {
                        val m = request.messages[msgIdx]
                        when (m.role) {
                            ChatRole.USER -> {
                                contentsArr.put(JSONObject().apply {
                                    put("role", "user")
                                    val partsArr = JSONArray()
                                    partsArr.put(JSONObject().apply { put("text", m.content) })
                                    if (!m.imageBase64.isNullOrBlank()) {
                                        partsArr.put(JSONObject().apply {
                                            put("inlineData", JSONObject().apply {
                                                put("mimeType", m.imageMimeType ?: "image/jpeg")
                                                put("data", m.imageBase64)
                                            })
                                        })
                                    }
                                    put("parts", partsArr)
                                })
                                lastModelToolCalls = emptyList()
                                msgIdx++
                            }
                            ChatRole.ASSISTANT -> {
                                val partsArr = JSONArray()
                                val hasAnyThoughtSig = !m.thoughtSignature.isNullOrBlank() ||
                                    m.toolCalls.any { !it.thoughtSignature.isNullOrBlank() }
                                if (!m.reasoningText.isNullOrBlank() && hasAnyThoughtSig) {
                                    partsArr.put(JSONObject().apply {
                                        put("thought", true)
                                        put("text", m.reasoningText)
                                        if (!m.thoughtSignature.isNullOrBlank()) {
                                            put("thoughtSignature", m.thoughtSignature)
                                        }
                                    })
                                }
                                if (m.content.isNotEmpty()) {
                                    partsArr.put(JSONObject().apply { put("text", m.content) })
                                }
                                for (tc in m.toolCalls) {
                                    val argsObj = try {
                                        JSONObject(tc.argumentsJson.ifBlank { "{}" })
                                    } catch (_: Exception) {
                                        JSONObject()
                                    }
                                    val sig = tc.thoughtSignature?.takeIf { it.isNotBlank() }
                                        ?: m.thoughtSignature?.takeIf { it.isNotBlank() }
                                        ?: "e30="
                                    partsArr.put(JSONObject().apply {
                                        put("thoughtSignature", sig)
                                        put("functionCall", JSONObject().apply {
                                            put("name", tc.name)
                                            if (tc.id.isNotBlank()) {
                                                put("id", tc.id)
                                            }
                                            put("args", argsObj)
                                        })
                                    })
                                }
                                if (partsArr.length() > 0) {
                                    contentsArr.put(JSONObject().apply {
                                        put("role", "model")
                                        put("parts", partsArr)
                                    })
                                }
                                lastModelToolCalls = m.toolCalls
                                msgIdx++
                            }
                            ChatRole.TOOL -> {
                                // Group consecutive TOOL messages into a single user turn correlated with open functionCalls
                                val consecutiveToolMsgs = mutableListOf<Pair<Int, UnifiedChatMessage>>()
                                var localIdx = 0
                                while (msgIdx < request.messages.size && request.messages[msgIdx].role == ChatRole.TOOL) {
                                    consecutiveToolMsgs.add(Pair(localIdx++, request.messages[msgIdx]))
                                    msgIdx++
                                }
                                val partsArr = JSONArray()
                                if (lastModelToolCalls.isNotEmpty()) {
                                    val matchedIndices = mutableSetOf<Int>()
                                    for (tc in lastModelToolCalls) {
                                        var matchIdx = consecutiveToolMsgs.indexOfFirst {
                                            it.first !in matchedIndices && it.second.toolResult?.toolCallId == tc.id
                                        }
                                        if (matchIdx == -1) {
                                            matchIdx = consecutiveToolMsgs.indexOfFirst {
                                                it.first !in matchedIndices &&
                                                    (it.second.toolResult?.toolName.equals(tc.name, ignoreCase = true) ||
                                                     com.tom.rv2ide.artificial.tools.AgentToolRegistry.canonicalToolName(it.second.toolResult?.toolName ?: "") ==
                                                     com.tom.rv2ide.artificial.tools.AgentToolRegistry.canonicalToolName(tc.name))
                                            }
                                        }
                                        val callId = tc.id.takeIf { it.isNotBlank() }
                                        if (matchIdx != -1) {
                                            matchedIndices.add(matchIdx)
                                            val tm = consecutiveToolMsgs[matchIdx].second
                                            val tr = tm.toolResult
                                            val resultText = tr?.content ?: tm.content
                                            partsArr.put(JSONObject().apply {
                                                put("functionResponse", JSONObject().apply {
                                                    put("name", tc.name)
                                                    if (callId != null) {
                                                        put("id", callId)
                                                    }
                                                    put("response", JSONObject().apply {
                                                        put("result", resultText)
                                                        if (tr?.isError == true) {
                                                            put("error", true)
                                                        }
                                                    })
                                                })
                                            })
                                        } else {
                                            partsArr.put(JSONObject().apply {
                                                put("functionResponse", JSONObject().apply {
                                                    put("name", tc.name)
                                                    if (callId != null) {
                                                        put("id", callId)
                                                    }
                                                    put("response", JSONObject().apply {
                                                        put("result", "[Tool call produced no output or was cancelled]")
                                                        put("error", true)
                                                    })
                                                })
                                            })
                                        }
                                    }
                                }
                                if (partsArr.length() > 0) {
                                    contentsArr.put(JSONObject().apply {
                                        put("role", "user")
                                        put("parts", partsArr)
                                    })
                                }
                                lastModelToolCalls = emptyList()
                            }
                            ChatRole.SYSTEM -> {
                                msgIdx++
                            }
                        }
                    }
                    put("contents", contentsArr)
                    put("systemInstruction", JSONObject().apply {
                        put("role", "user")
                        val sysParts = JSONArray()
                        sysParts.put(JSONObject().apply { put("text", fullSys) })
                        put("parts", sysParts)
                    })
                    val toolsArr = JSONArray()
                    if (request.enableGeminiNativeGrounding) {
                        toolsArr.put(JSONObject().apply {
                            put("googleSearch", JSONObject())
                        })
                    } else if (request.tools.isNotEmpty()) {
                        val fnDecls = JSONArray()
                        for (tool in request.tools) {
                            fnDecls.put(
                                JSONObject().apply {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", tool.toGeminiSchemaObject())
                                }
                            )
                        }
                        toolsArr.put(JSONObject().put("functionDeclarations", fnDecls))
                    }
                    if (toolsArr.length() > 0) {
                        put("tools", toolsArr)
                    }
                    put("generationConfig", JSONObject().apply {
                        val isClaude = request.modelId.contains("claude", ignoreCase = true)
                        val isSimpleNoToolTurn = request.tools.isEmpty() && !request.enableGeminiNativeGrounding
                        val explicitEffort = request.reasoningEffort
                        val isThinking = !isSimpleNoToolTurn && (
                            request.modelId.contains("thinking", ignoreCase = true) ||
                                request.modelId.contains("flash-high", ignoreCase = true) ||
                                request.modelId.contains("flash-medium", ignoreCase = true) ||
                                request.modelId.contains("tiered", ignoreCase = true) ||
                                request.modelId.contains("pro", ignoreCase = true) ||
                                targetAntigravityModel.contains("hydrogen", ignoreCase = true) ||
                                request.modelId.contains("argon", ignoreCase = true) ||
                                request.modelId.contains("gemini-4", ignoreCase = true) ||
                                (explicitEffort != null && explicitEffort != com.tom.rv2ide.artificial.models.ReasoningEffort.OFF)
                            )

                        val tBudget = when (explicitEffort) {
                            com.tom.rv2ide.artificial.models.ReasoningEffort.LOW -> 2048
                            com.tom.rv2ide.artificial.models.ReasoningEffort.MEDIUM -> 4096
                            com.tom.rv2ide.artificial.models.ReasoningEffort.HIGH -> 8192
                            com.tom.rv2ide.artificial.models.ReasoningEffort.MAXIMUM -> 16384
                            else -> if (isClaude) 2048 else 4096
                        }
                        val maxTok = if (isSimpleNoToolTurn) {
                            (request.maxTokens ?: 2048).coerceIn(512, 4096)
                        } else {
                            (request.maxTokens ?: 8192).coerceAtLeast(if (isThinking) 16384 else 8192)
                        }
                        put("maxOutputTokens", maxTok)

                        if (isThinking && explicitEffort != com.tom.rv2ide.artificial.models.ReasoningEffort.OFF) {
                            if (isClaude) {
                                put("thinkingConfig", JSONObject().apply {
                                    put("include_thoughts", true)
                                    put("thinking_budget", tBudget)
                                })
                            } else {
                                put("thinkingConfig", JSONObject().apply {
                                    put("includeThoughts", true)
                                    put("thinkingBudget", tBudget)
                                })
                            }
                        }
                    })
                })
            }
        } else {
            JSONObject().apply {
                put("model", request.modelId)
                put("messages", messagesArray)
                put("stream", request.stream)
                if (isGrokProfile) {
                    put("store", false)
                }
                if (request.stream) {
                    put("stream_options", JSONObject().apply { put("include_usage", true) })
                }
                val lowerModel = request.modelId.lowercase()
                val omitTemperature = lowerModel.startsWith("o1") ||
                    lowerModel.startsWith("o3") ||
                    lowerModel.startsWith("o4") ||
                    lowerModel.contains("gpt-5-nano")
                if (!omitTemperature) {
                    request.temperature?.let { put("temperature", it) }
                }
                request.maxTokens?.let { put("max_tokens", it) }
                request.reasoningEffort?.let { effort ->
                    if (effort != com.tom.rv2ide.artificial.models.ReasoningEffort.OFF &&
                        effort != com.tom.rv2ide.artificial.models.ReasoningEffort.AUTO) {
                        val effortStr = when (effort) {
                            com.tom.rv2ide.artificial.models.ReasoningEffort.MAXIMUM -> "high"
                            else -> effort.key
                        }
                        if (effortStr.isNotBlank() && effortStr != "auto") {
                            put("reasoning_effort", effortStr)
                        }
                    }
                }

                if (request.tools.isNotEmpty()) {
                    val toolsArr = JSONArray()
                    for (tool in request.tools) {
                        toolsArr.put(
                            JSONObject().apply {
                                put("type", "function")
                                put(
                                    "function",
                                    JSONObject().apply {
                                        put("name", tool.name)
                                        put("description", tool.description)
                                        put("parameters", tool.toJsonSchemaObject())
                                    }
                                )
                            }
                        )
                    }
                    put("tools", toolsArr)
                    put("tool_choice", "auto")
                }
            }
        }

        return BuiltHttpRequest(
            url = url,
            headers = headers,
            bodyJson = body.toString()
        )
    }

    override fun parseNonStreamingResponse(
        responseBody: String,
        modelId: String
    ): UnifiedChatResponse {
        val trimmed = responseBody.trimStart()
        if (trimmed.startsWith("data:") || trimmed.startsWith("event:") || trimmed.startsWith(":")) {
            val reader = BufferedReader(responseBody.reader())
            return parseStreamingResponse(
                reader = reader,
                modelId = modelId,
                isCancelled = { false },
                onEvent = {}
            )
        }

        val root = try {
            JSONObject(responseBody)
        } catch (e: Exception) {
            throw MalformedApiResponseException("Invalid JSON response from provider: ${e.message}", e)
        }

        val citations = extractCitations(root)
        val modelUsed = root.optString("model", modelId).ifBlank { modelId }
        val usage = parseOpenAiUsage(root.optJSONObject("usage"))

        val choices = root.optJSONArray("choices")
        if (choices != null && choices.length() > 0) {
            val choice0 = choices.optJSONObject(0) ?: JSONObject()
            val finishReason = choice0.optString("finish_reason", "").takeIf { it.isNotBlank() && it != "null" }
            val message = choice0.optJSONObject("message")
            if (message != null) {
                var content = when {
                    message.isNull("content") -> ""
                    message.opt("content") is JSONArray -> {
                        val arr = message.getJSONArray("content")
                        buildString {
                            for (i in 0 until arr.length()) {
                                val part = arr.optJSONObject(i)
                                if (part != null) {
                                    val text = part.optString("text", "")
                                    if (text.isNotEmpty()) append(text)
                                } else if (arr.opt(i) is String) {
                                    append(arr.optString(i))
                                }
                            }
                        }
                    }
                    else -> message.optString("content", "")
                }
                if (content.isBlank() && message.has("text") && !message.isNull("text")) {
                    content = message.optString("text", "")
                }
                val reasoning = extractReasoningFromJson(message).takeIf { it.isNotBlank() }
                val explicitToolCalls = parseToolCallsArray(message.optJSONArray("tool_calls"))
                val rawParsedDsml = if (explicitToolCalls.isEmpty() && com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.hasPotentialMarkup(content)) {
                    com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.parse(content)
                } else null
                val rawReasoningDsml = if (explicitToolCalls.isEmpty() && (rawParsedDsml == null || rawParsedDsml.toolCalls.isEmpty()) &&
                    !reasoning.isNullOrBlank() && com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.hasPotentialMarkup(reasoning)
                ) {
                    com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.parse(reasoning)
                } else null
                val toolCalls = explicitToolCalls
                    .ifEmpty { rawParsedDsml?.toolCalls.orEmpty() }
                    .ifEmpty { extractInlineToolCalls(content) }
                    .ifEmpty { rawReasoningDsml?.toolCalls.orEmpty() }
                val finalContent = stripToolCallMarkup(rawParsedDsml?.takeIf { it.hadRawMarkup }?.cleanedText ?: content)
                val finalReasoning = if (rawReasoningDsml?.hadRawMarkup == true) {
                    rawReasoningDsml.cleanedText.takeIf { it.isNotBlank() }
                } else reasoning
                return UnifiedChatResponse(
                    text = finalContent,
                    reasoningText = finalReasoning,
                    toolCalls = toolCalls,
                    citations = citations,
                    finishReason = finishReason,
                    modelUsed = modelUsed,
                    usage = usage
                )
            }
            val legacyText = choice0.optString("text", "")
            return UnifiedChatResponse(
                text = legacyText,
                citations = citations,
                finishReason = finishReason,
                modelUsed = modelUsed,
                usage = usage
            )
        }

        // Check Responses API output format: {"output": [{"type": "message", "content": [{"type": "output_text", "text": "..."}]}]}
        val outputArr = root.optJSONArray("output")
        if (outputArr != null && outputArr.length() > 0) {
            val fullOutText = StringBuilder()
            val fullReasoningText = StringBuilder()
            val toolCalls = mutableListOf<ToolCall>()

            for (i in 0 until outputArr.length()) {
                val item = outputArr.optJSONObject(i) ?: continue
                val itemType = item.optString("type", "")
                if (itemType == "reasoning") {
                    val summaryArr = item.optJSONArray("summary")
                    if (summaryArr != null) {
                        for (j in 0 until summaryArr.length()) {
                            val part = summaryArr.optJSONObject(j)
                            val t = part?.optString("text", "") ?: summaryArr.optString(j, "")
                            if (t.isNotEmpty()) fullReasoningText.append(t)
                        }
                    }
                    val contentArr = item.optJSONArray("content")
                    if (contentArr != null) {
                        for (j in 0 until contentArr.length()) {
                            val part = contentArr.optJSONObject(j)
                            val t = part?.optString("text", "") ?: contentArr.optString(j, "")
                            if (t.isNotEmpty()) fullReasoningText.append(t)
                        }
                    }
                } else if (itemType == "message") {
                    val content = item.opt("content")
                    if (content is JSONArray) {
                        for (j in 0 until content.length()) {
                            val part = content.optJSONObject(j)
                            if (part != null) {
                                val partType = part.optString("type", "")
                                if (partType == "output_text" || partType == "text") {
                                    fullOutText.append(part.optString("text", ""))
                                } else if (partType == "reasoning_text" || partType == "summary_text") {
                                    fullReasoningText.append(part.optString("text", ""))
                                }
                            } else if (content.opt(j) is String) {
                                fullOutText.append(content.optString(j))
                            }
                        }
                    } else if (content is String) {
                        fullOutText.append(content)
                    }
                } else if (itemType == "function_call") {
                    toolCalls.add(
                        ToolCall(
                            id = item.optString("call_id", item.optString("id", "call_$i")),
                            name = item.optString("name", ""),
                            argumentsJson = item.optString("arguments", "{}")
                        )
                    )
                }
            }

            if (fullOutText.isNotEmpty() || fullReasoningText.isNotEmpty() || toolCalls.isNotEmpty()) {
                return UnifiedChatResponse(
                    text = fullOutText.toString(),
                    reasoningText = fullReasoningText.toString().takeIf { it.isNotBlank() },
                    toolCalls = toolCalls,
                    citations = citations,
                    finishReason = "stop",
                    modelUsed = modelUsed,
                    usage = usage
                )
            }
        }

        // Check CloudCode PA / Gemini candidates format: {"candidates": [{"content": {"parts": [{"text": "..."}]}}]}
        val candidatesArr = root.optJSONArray("candidates")
            ?: root.optJSONObject("response")?.optJSONArray("candidates")
        if (candidatesArr != null && candidatesArr.length() > 0) {
            val cand0 = candidatesArr.optJSONObject(0)
            val parts = cand0?.optJSONObject("content")?.optJSONArray("parts")
            val fullCandText = StringBuilder()
            val thoughtCandText = StringBuilder()
            val toolCalls = mutableListOf<ToolCall>()
            var lastObservedSig: String? = null
            var thoughtPartSig: String? = null
            if (parts != null) {
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    val partSig = part.optString("thoughtSignature").ifBlank {
                        part.optString("thought_signature")
                    }.ifBlank { null }
                    if (!partSig.isNullOrBlank()) {
                        lastObservedSig = partSig
                        if (part.optBoolean("thought", false) && !part.has("functionCall")) {
                            thoughtPartSig = partSig
                        }
                    }
                    val isTh = part.optBoolean("thought", false)
                    val t = part.optString("text", "")
                    if (isTh) {
                        thoughtCandText.append(t)
                    } else if (t.isNotEmpty()) {
                        fullCandText.append(t)
                    }
                    if (part.has("functionCall")) {
                        val fc = part.optJSONObject("functionCall")
                        if (fc != null) {
                            val name = fc.optString("name", "")
                            val rawArgs = fc.opt("args")
                            val args = when (rawArgs) {
                                is JSONObject -> rawArgs.toString()
                                is String -> rawArgs.ifBlank { "{}" }
                                else -> "{}"
                            }
                            val id = fc.optString("id", "call_${toolCalls.size}")
                            val fcSig = fc.optString("thoughtSignature").ifBlank {
                                fc.optString("thought_signature")
                            }.ifBlank { null } ?: partSig ?: lastObservedSig
                            if (name.isNotBlank()) {
                                toolCalls.add(ToolCall(id = id, name = name, argumentsJson = args, thoughtSignature = fcSig))
                            }
                        }
                    }
                }
            }
            val backfilledCalls = if (!lastObservedSig.isNullOrBlank()) {
                toolCalls.map { if (it.thoughtSignature.isNullOrBlank()) it.copy(thoughtSignature = lastObservedSig) else it }
            } else toolCalls
            val finalCandText = fullCandText.toString()
            val usageMeta = root.optJSONObject("usageMetadata")
                ?: root.optJSONObject("response")?.optJSONObject("usageMetadata")
            val candUsage = usageMeta?.let {
                val prompt = it.optInt("promptTokenCount", 0)
                val comp = it.optInt("candidatesTokenCount", 0)
                val thoughts = it.optInt("thoughtsTokenCount", 0).takeIf { t -> t > 0 }
                TokenUsage(
                    promptTokens = prompt,
                    completionTokens = comp,
                    totalTokens = it.optInt("totalTokenCount", prompt + comp),
                    thinkingTokens = thoughts
                )
            }
            val explicitToolCalls = backfilledCalls.ifEmpty { extractInlineToolCalls(finalCandText) }
            return UnifiedChatResponse(
                text = finalCandText,
                reasoningText = thoughtCandText.toString().takeIf { it.isNotBlank() },
                toolCalls = explicitToolCalls,
                citations = citations,
                finishReason = cand0?.optString("finishReason", "stop"),
                modelUsed = modelUsed,
                usage = candUsage ?: usage,
                thoughtSignature = thoughtPartSig ?: lastObservedSig
            )
        }

        // Custom generic fallback shapes: {"response": "..."} or {"content": "..."}
        val genericText = when {
            root.has("response") && !root.isNull("response") -> root.optString("response", "")
            root.has("content") && !root.isNull("content") -> root.optString("content", "")
            root.has("output") && !root.isNull("output") && root.get("output") is String -> root.optString("output", "")
            else -> throw MalformedApiResponseException("Response JSON missing 'choices' or 'output' array")
        }

        return UnifiedChatResponse(
            text = genericText,
            citations = citations,
            modelUsed = modelUsed,
            usage = usage
        )
    }

    override fun parseStreamingResponse(
        reader: BufferedReader,
        modelId: String,
        isCancelled: () -> Boolean,
        onEvent: (StreamEvent) -> Unit
    ): UnifiedChatResponse {
        val fullText = StringBuilder()
        val fullReasoning = StringBuilder()
        val toolCallBuilders = linkedMapOf<Int, MutableToolCall>()
        val citations = mutableListOf<CitationItem>()
        var finishReason: String? = null
        var modelUsed: String = modelId
        var streamUsage: TokenUsage? = null
        var lastDeltaToolCallKey: Int? = null
        var lastCloudThoughtSig: String? = null
        var cloudThoughtPartSig: String? = null

        SseLineParser.parseSseStream(reader, isCancelled) { frame ->
            val obj = try {
                JSONObject(frame.data)
            } catch (_: Exception) {
                return@parseSseStream true
            }

            val m = obj.optString("model", "")
            if (m.isNotBlank() && m != "null") {
                modelUsed = m
            }

            if (obj.has("usage") && !obj.isNull("usage")) {
                val u = parseOpenAiUsage(obj.optJSONObject("usage"))
                if (u != null) {
                    streamUsage = u
                }
            }

            val frameCitations = extractCitations(obj)
            for (c in frameCitations) {
                if (citations.none { it.url == c.url }) {
                    citations.add(c)
                    onEvent(StreamEvent.CitationAdded(c))
                }
            }

            val frameType = obj.optString("type", "").ifBlank { frame.event.orEmpty() }

            // Ignore initial response metadata envelope
            if (frameType == "response.created") {
                return@parseSseStream true
            }

            // 1. Responses API: response.output_text.delta / response.text.delta
            if (frameType == "response.output_text.delta" || frameType == "response.text.delta") {
                val delta = obj.optString("delta", "").ifEmpty { obj.optString("text", "") }
                if (delta.isNotEmpty()) {
                    fullText.append(delta)
                    onEvent(StreamEvent.TextDelta(delta))
                }
                return@parseSseStream true
            }

            // 2. Responses API: response.reasoning_text.delta / response.reasoning_summary_text.delta
            if (frameType == "response.reasoning_text.delta" ||
                frameType == "response.reasoning_summary_text.delta" ||
                frameType == "response.reasoning.delta"
            ) {
                val delta = obj.optString("delta", "").ifEmpty { obj.optString("text", "") }
                if (delta.isNotEmpty()) {
                    fullReasoning.append(delta)
                    onEvent(StreamEvent.ThinkingDelta(delta))
                }
                return@parseSseStream true
            }

            // 3. Responses API: response.output_item.added (function_call initialization)
            if (frameType == "response.output_item.added") {
                val item = obj.optJSONObject("item")
                val outIdx = obj.optInt("output_index", 0)
                if (item != null && item.optString("type") == "function_call") {
                    val callId = item.optString("call_id", item.optString("id", ""))
                    val name = item.optString("name", "")
                    val args = item.optString("arguments", "")
                    val b = toolCallBuilders.getOrPut(outIdx) { MutableToolCall() }
                    if (callId.isNotBlank()) b.id = callId
                    if (name.isNotBlank()) b.name.append(name)
                    if (args.isNotBlank()) b.arguments.append(args)
                }
                return@parseSseStream true
            }

            // 4. Responses API: response.function_call_arguments.delta
            if (frameType == "response.function_call_arguments.delta") {
                val outIdx = obj.optInt("output_index", 0)
                val delta = obj.optString("delta", "")
                val b = toolCallBuilders.getOrPut(outIdx) { MutableToolCall() }
                if (delta.isNotEmpty()) {
                    b.arguments.append(delta)
                }
                return@parseSseStream true
            }

            // 5. Responses API: response.output_item.done
            if (frameType == "response.output_item.done") {
                val item = obj.optJSONObject("item")
                val outIdx = obj.optInt("output_index", 0)
                if (item != null && item.optString("type") == "function_call") {
                    val callId = item.optString("call_id", "")
                    val name = item.optString("name", "")
                    val args = item.optString("arguments", "")
                    val b = toolCallBuilders.getOrPut(outIdx) { MutableToolCall() }
                    if (callId.isNotBlank() && b.id.isBlank()) b.id = callId
                    if (name.isNotBlank() && b.name.isEmpty()) b.name.append(name)
                    if (args.isNotBlank() && b.arguments.isEmpty()) b.arguments.append(args)
                } else if (item != null && item.optString("type") == "message" && fullText.isEmpty()) {
                    val content = item.opt("content")
                    if (content is JSONArray) {
                        for (k in 0 until content.length()) {
                            val part = content.optJSONObject(k)
                            if (part != null && (part.optString("type") == "output_text" || part.optString("type") == "text")) {
                                val t = part.optString("text", "")
                                if (t.isNotEmpty()) {
                                    fullText.append(t)
                                    onEvent(StreamEvent.TextDelta(t))
                                }
                            }
                        }
                    }
                }
                return@parseSseStream true
            }

            // 6. Responses API: response.completed / response.done
            if (frameType == "response.completed" || frameType == "response.done") {
                val respObj = obj.optJSONObject("response")
                if (respObj != null) {
                    val u = parseOpenAiUsage(respObj.optJSONObject("usage"))
                    if (u != null) streamUsage = u
                    if (fullText.isEmpty()) {
                        val outputArr = respObj.optJSONArray("output")
                        if (outputArr != null) {
                            for (i in 0 until outputArr.length()) {
                                val item = outputArr.optJSONObject(i) ?: continue
                                if (item.optString("type") == "message") {
                                    val content = item.opt("content")
                                    if (content is JSONArray) {
                                        for (k in 0 until content.length()) {
                                            val part = content.optJSONObject(k) ?: continue
                                            if (part.optString("type") == "output_text" || part.optString("type") == "text") {
                                                val txt = part.optString("text", "")
                                                if (txt.isNotEmpty()) {
                                                    fullText.append(txt)
                                                    onEvent(StreamEvent.TextDelta(txt))
                                                }
                                            }
                                        }
                                    } else if (content is String && content.isNotEmpty()) {
                                        fullText.append(content)
                                        onEvent(StreamEvent.TextDelta(content))
                                    }
                                }
                            }
                        }
                    }
                }
                return@parseSseStream true
            }

            // 7. Responses API: error / response.failed
            if (frameType == "response.failed" || frameType == "error") {
                val errObj = obj.optJSONObject("error") ?: obj.optJSONObject("response")?.optJSONObject("error")
                val errMsg = errObj?.optString("message", "") ?: obj.optString("message", "Responses API error")
                if (errMsg.isNotEmpty()) {
                    onEvent(StreamEvent.StatusUpdate("❌ $errMsg"))
                }
                return@parseSseStream true
            }

            val choices = obj.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val choice0 = choices.optJSONObject(0) ?: return@parseSseStream true
                val fr = choice0.optString("finish_reason", "")
                if (fr.isNotBlank() && fr != "null") {
                    finishReason = fr
                }

                val delta = choice0.optJSONObject("delta")
                if (delta != null) {
                    val reasoningChunk = extractReasoningFromJson(delta)
                    if (reasoningChunk.isNotEmpty()) {
                        fullReasoning.append(reasoningChunk)
                        onEvent(StreamEvent.ThinkingDelta(reasoningChunk))
                    }

                    val chunk = when {
                        delta.isNull("content") -> ""
                        delta.opt("content") is JSONArray -> {
                            val arr = delta.getJSONArray("content")
                            buildString {
                                for (k in 0 until arr.length()) {
                                    val part = arr.optJSONObject(k)
                                    if (part != null) {
                                        val pType = part.optString("type", "")
                                        val text = part.optString("text", "")
                                        if (pType == "reasoning" || pType == "thinking" || pType == "reasoning_text") {
                                            if (text.isNotEmpty()) {
                                                fullReasoning.append(text)
                                                onEvent(StreamEvent.ThinkingDelta(text))
                                            }
                                        } else if (text.isNotEmpty()) {
                                            append(text)
                                        }
                                    } else if (arr.opt(k) is String) {
                                        append(arr.optString(k))
                                    }
                                }
                            }
                        }
                        delta.has("content") -> delta.optString("content", "")
                        delta.has("text") && !delta.isNull("text") -> delta.optString("text", "")
                        else -> ""
                    }
                    if (chunk.isNotEmpty()) {
                        fullText.append(chunk)
                        onEvent(StreamEvent.TextDelta(chunk))
                    }

                    val tcArray = delta.optJSONArray("tool_calls")
                    if (tcArray != null) {
                        for (i in 0 until tcArray.length()) {
                            val tcObj = tcArray.optJSONObject(i) ?: continue
                            val id = tcObj.optString("id", "").takeIf { it.isNotBlank() && it != "null" }
                            val fn = tcObj.optJSONObject("function")
                            val fnName = fn?.optString("name", "")?.takeIf { it.isNotBlank() && it != "null" }
                            val hasExplicitIdx = tcObj.has("index") && !tcObj.isNull("index")
                            val key = when {
                                hasExplicitIdx -> tcObj.optInt("index")
                                id != null -> toolCallBuilders.entries.firstOrNull { it.value.id == id }?.key
                                    ?: ((toolCallBuilders.keys.maxOrNull() ?: -1) + 1)
                                else -> {
                                    val prevKey = lastDeltaToolCallKey ?: i
                                    val prev = toolCallBuilders[prevKey]
                                    if (fnName != null && prev != null && prev.name.isNotEmpty() && prev.arguments.isNotEmpty()) {
                                        (toolCallBuilders.keys.maxOrNull() ?: -1) + 1
                                    } else {
                                        prevKey
                                    }
                                }
                            }
                            lastDeltaToolCallKey = key
                            val builder = toolCallBuilders.getOrPut(key) { MutableToolCall() }

                            if (id != null) {
                                builder.id = id
                            }
                            val tcSig = tcObj.optString("thoughtSignature").ifBlank {
                                tcObj.optString("thought_signature")
                            }.ifBlank {
                                tcObj.optJSONObject("extra_content")
                                    ?.optJSONObject("google")
                                    ?.optString("thought_signature", "")
                                    .orEmpty()
                            }.ifBlank { null }
                            if (!tcSig.isNullOrBlank()) {
                                builder.thoughtSignature = tcSig
                            }
                            if (fn != null) {
                                if (fnName != null) {
                                    if (builder.name.isEmpty()) {
                                        builder.name.append(fnName)
                                    }
                                }
                                if (fn.has("arguments") && !fn.isNull("arguments")) {
                                    val rawArgs = fn.opt("arguments")
                                    val argStr = when (rawArgs) {
                                        is JSONObject -> rawArgs.toString()
                                        is String -> rawArgs
                                        else -> rawArgs?.toString().orEmpty()
                                    }
                                    if (argStr.isNotEmpty()) {
                                        builder.arguments.append(argStr)
                                    }
                                }
                            }
                        }
                    } else if (delta.has("function_call") && !delta.isNull("function_call")) {
                        val fn = delta.optJSONObject("function_call")
                        if (fn != null) {
                            val builder = toolCallBuilders.getOrPut(0) { MutableToolCall(id = "call_0") }
                            val fnName = fn.optString("name", "")
                            if (fnName.isNotBlank() && builder.name.isEmpty()) builder.name.append(fnName)
                            if (fn.has("arguments") && !fn.isNull("arguments")) {
                                builder.arguments.append(fn.optString("arguments", ""))
                            }
                        }
                    }
                } else if (choice0.has("message")) {
                    // Server returned a full non-streaming JSON object on a stream request
                    val msg = choice0.optJSONObject("message")
                    if (msg != null) {
                        val reasoningMsg = extractReasoningFromJson(msg)
                        if (reasoningMsg.isNotEmpty()) {
                            fullReasoning.append(reasoningMsg)
                            onEvent(StreamEvent.ThinkingDelta(reasoningMsg))
                        }
                        val content = when {
                            msg.isNull("content") -> ""
                            msg.opt("content") is JSONArray -> {
                                val arr = msg.getJSONArray("content")
                                buildString {
                                    for (k in 0 until arr.length()) {
                                        val part = arr.optJSONObject(k)
                                        if (part != null) {
                                            val text = part.optString("text", "")
                                            if (text.isNotEmpty()) append(text)
                                        } else if (arr.opt(k) is String) {
                                            append(arr.optString(k))
                                        }
                                    }
                                }
                            }
                            else -> msg.optString("content", "")
                        }
                        val textStr = content.ifBlank { msg.optString("text", "") }
                        if (textStr.isNotEmpty()) {
                            fullText.append(textStr)
                            onEvent(StreamEvent.TextDelta(textStr))
                        }
                        val tcs = parseToolCallsArray(msg.optJSONArray("tool_calls"))
                        tcs.forEachIndexed { idx, tc ->
                            toolCallBuilders[idx] = MutableToolCall(
                                id = tc.id,
                                name = StringBuilder(tc.name),
                                arguments = StringBuilder(tc.argumentsJson)
                            )
                        }
                    }
                } else if (choice0.has("text") && !choice0.isNull("text")) {
                    val legacyChunk = choice0.optString("text", "")
                    if (legacyChunk.isNotEmpty()) {
                        fullText.append(legacyChunk)
                        onEvent(StreamEvent.TextDelta(legacyChunk))
                    }
                }
            } else if (obj.opt("response") is String) {
                val chunk = obj.optString("response", "")
                if (chunk.isNotEmpty()) {
                    fullText.append(chunk)
                    onEvent(StreamEvent.TextDelta(chunk))
                }
            }

            // 8. CloudCode SSE: candidates / response.candidates
            val cloudCandidates = obj.optJSONArray("candidates")
                ?: obj.optJSONObject("response")?.optJSONArray("candidates")
            if (cloudCandidates != null && cloudCandidates.length() > 0) {
                val cand0 = cloudCandidates.optJSONObject(0)
                val fr = cand0?.optString("finishReason", "")
                if (fr != null && fr.isNotBlank() && fr != "null") {
                    finishReason = fr
                }
                val parts = cand0?.optJSONObject("content")?.optJSONArray("parts")
                if (parts != null) {
                    for (pIdx in 0 until parts.length()) {
                        val part = parts.optJSONObject(pIdx) ?: continue
                        val streamSig = part.optString("thoughtSignature").ifBlank {
                            part.optString("thought_signature")
                        }.ifBlank { null }
                        if (!streamSig.isNullOrBlank()) {
                            lastCloudThoughtSig = streamSig
                            if (part.optBoolean("thought", false) && !part.has("functionCall")) {
                                cloudThoughtPartSig = streamSig
                            }
                        }
                        val isThought = part.optBoolean("thought", false)
                        val txt = part.optString("text", "")
                        if (txt.isNotEmpty()) {
                            if (isThought) {
                                fullReasoning.append(txt)
                                onEvent(StreamEvent.ThinkingDelta(txt))
                            } else {
                                fullText.append(txt)
                                onEvent(StreamEvent.TextDelta(txt))
                            }
                        }
                        if (part.has("functionCall")) {
                            val fc = part.optJSONObject("functionCall")
                            if (fc != null) {
                                val name = fc.optString("name", "").trim()
                                val rawArgs = fc.opt("args")
                                val args = when (rawArgs) {
                                    is JSONObject -> rawArgs.toString()
                                    is String -> rawArgs.ifBlank { "{}" }
                                    else -> "{}"
                                }
                                val callId = fc.optString("id", "").trim()
                                val fcSig = fc.optString("thoughtSignature").ifBlank {
                                    fc.optString("thought_signature")
                                }.ifBlank { null } ?: streamSig ?: lastCloudThoughtSig
                                if (name.isNotBlank()) {
                                    val existingIdx = toolCallBuilders.entries.firstOrNull { (_, b) ->
                                        (callId.isNotBlank() && b.id == callId) ||
                                            (callId.isBlank() && b.name.toString() == name && b.arguments.toString() == args)
                                    }?.key ?: ((toolCallBuilders.keys.maxOrNull() ?: -1) + 1)
                                    val b = toolCallBuilders.getOrPut(existingIdx) { MutableToolCall() }
                                    if (callId.isNotBlank()) b.id = callId else if (b.id.isBlank()) b.id = "call_$existingIdx"
                                    b.name.setLength(0)
                                    b.name.append(name)
                                    b.arguments.setLength(0)
                                    b.arguments.append(args)
                                    if (!fcSig.isNullOrBlank()) {
                                        b.thoughtSignature = fcSig
                                    }
                                }
                            }
                        }
                    }
                }
                val candUsage = obj.optJSONObject("usageMetadata")
                    ?: obj.optJSONObject("response")?.optJSONObject("usageMetadata")
                if (candUsage != null) {
                    val prompt = candUsage.optInt("promptTokenCount", 0)
                    val output = candUsage.optInt("candidatesTokenCount", 0)
                    val total = candUsage.optInt("totalTokenCount", prompt + output)
                    val thoughts = candUsage.optInt("thoughtsTokenCount", 0).takeIf { t -> t > 0 }
                    streamUsage = TokenUsage(
                        promptTokens = prompt,
                        completionTokens = output,
                        totalTokens = total,
                        thinkingTokens = thoughts
                    )
                }
            }
            true
        }

        val completedToolCalls = toolCallBuilders.entries.mapIndexed { idx, entry ->
            val b = entry.value
            val sig = b.thoughtSignature?.takeIf { it.isNotBlank() } ?: lastCloudThoughtSig
            val tc = ToolCall(
                id = b.id.ifBlank { "call_$idx" },
                name = b.name.toString().trim(),
                argumentsJson = b.arguments.toString().trim().ifBlank { "{}" },
                thoughtSignature = sig
            )
            onEvent(StreamEvent.ToolCallCompleted(tc))
            tc
        }.filter { it.name.isNotEmpty() }

        val rawFullText = fullText.toString()
        val rawFullReasoning = fullReasoning.toString()
        val rawParsedDsml = if (completedToolCalls.isEmpty() && com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.hasPotentialMarkup(rawFullText)) {
            com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.parse(rawFullText)
        } else null
        val rawReasoningDsml = if (completedToolCalls.isEmpty() && (rawParsedDsml == null || rawParsedDsml.toolCalls.isEmpty()) &&
            rawFullReasoning.isNotBlank() && com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.hasPotentialMarkup(rawFullReasoning)
        ) {
            com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser.parse(rawFullReasoning)
        } else null
        val effectiveToolCalls = completedToolCalls.ifEmpty {
            val recovered = rawParsedDsml?.toolCalls.orEmpty()
                .ifEmpty { extractInlineToolCalls(rawFullText) }
                .ifEmpty { rawReasoningDsml?.toolCalls.orEmpty() }
            recovered.forEach { onEvent(StreamEvent.ToolCallCompleted(it)) }
            recovered
        }

        val cleanedFullText = stripToolCallMarkup(rawParsedDsml?.takeIf { it.hadRawMarkup }?.cleanedText ?: rawFullText)
        val cleanedReasoning = if (rawReasoningDsml?.hadRawMarkup == true) {
            rawReasoningDsml.cleanedText.takeIf { it.isNotBlank() }
        } else rawFullReasoning.takeIf { it.isNotBlank() }

        if (effectiveToolCalls.isEmpty() && com.tom.rv2ide.BuildConfig.DEBUG) {
            val suspectText = rawFullText.contains('<') ||
                rawFullText.contains("invoke", ignoreCase = true) ||
                rawFullText.contains("DSML", ignoreCase = true) ||
                rawFullText.contains("tool_call", ignoreCase = true)
            val suspectReason = rawFullReasoning.contains('<') ||
                rawFullReasoning.contains("invoke", ignoreCase = true) ||
                rawFullReasoning.contains("DSML", ignoreCase = true)
            if (suspectText || suspectReason) {
                val tagSig = Regex("""<[^\s>]{1,32}""").findAll(rawFullText + " " + rawFullReasoning)
                    .map { it.value }.distinct().take(6).joinToString(",")
                try {
                    android.util.Log.d(
                        "OpenAICompatAdapter",
                        "Zero toolCalls with markup clue (model=$modelUsed, finish=$finishReason, textLen=${rawFullText.length}, reasonLen=${rawFullReasoning.length}, dsmlText=${rawParsedDsml?.hadRawMarkup}, dsmlReason=${rawReasoningDsml?.hadRawMarkup}, tags=[$tagSig])"
                    )
                } catch (_: Throwable) {}
            }
        }
        if (cleanedFullText.isBlank() && effectiveToolCalls.isEmpty()) {
            try {
                android.util.Log.w(
                    "OpenAICompatAdapter",
                    "Empty streaming response (model=$modelUsed, finishReason=$finishReason, hasReasoning=${!cleanedReasoning.isNullOrBlank()})"
                )
            } catch (_: Throwable) {}
        }

        val response = UnifiedChatResponse(
            text = cleanedFullText,
            reasoningText = cleanedReasoning,
            toolCalls = effectiveToolCalls,
            citations = citations,
            finishReason = finishReason,
            modelUsed = modelUsed,
            usage = streamUsage,
            thoughtSignature = cloudThoughtPartSig ?: lastCloudThoughtSig
        )
        onEvent(StreamEvent.Completed(response))
        return response
    }

    private fun extractReasoningFromJson(obj: JSONObject): String {
        val stringKeys = listOf("reasoning_content", "reasoning", "reasoning_text", "summary_text", "thought")
        for (key in stringKeys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val raw = obj.opt(key)
                if (raw is String && raw.isNotEmpty()) return raw
            }
        }
        val details = obj.optJSONArray("reasoning_details")
        if (details != null && details.length() > 0) {
            val sb = StringBuilder()
            for (i in 0 until details.length()) {
                val item = details.optJSONObject(i) ?: continue
                val txt = when {
                    item.has("text") && !item.isNull("text") -> item.optString("text", "")
                    item.has("summary") && !item.isNull("summary") -> item.optString("summary", "")
                    item.has("content") && !item.isNull("content") -> item.optString("content", "")
                    else -> ""
                }
                if (txt.isNotEmpty()) sb.append(txt)
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        return ""
    }

    private fun parseOpenAiUsage(obj: JSONObject?): TokenUsage? {
        if (obj == null) return null
        val promptTokens = obj.optInt("prompt_tokens", 0)
        val completionTokens = obj.optInt("completion_tokens", 0)
        val totalTokens = obj.optInt("total_tokens", promptTokens + completionTokens)

        val promptDetails = obj.optJSONObject("prompt_tokens_details")
        val cached = promptDetails?.optInt("cached_tokens", 0)?.takeIf { it > 0 }
            ?: obj.optInt("cached_prompt_tokens", 0).takeIf { it > 0 }

        val completionDetails = obj.optJSONObject("completion_tokens_details")
        val reasoning = completionDetails?.optInt("reasoning_tokens", 0)?.takeIf { it > 0 }
            ?: obj.optInt("reasoning_tokens", 0).takeIf { it > 0 }

        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = totalTokens,
            thinkingTokens = reasoning,
            cachedPromptTokens = cached,
            isEstimated = false
        )
    }

    private fun parseToolCallsArray(tcArray: JSONArray?): List<ToolCall> {
        if (tcArray == null) return emptyList()
        val result = mutableListOf<ToolCall>()
        for (i in 0 until tcArray.length()) {
            val tcObj = tcArray.optJSONObject(i) ?: continue
            val id = tcObj.optString("id", "call_$i")
            val fn = tcObj.optJSONObject("function") ?: continue
            val name = fn.optString("name", "").trim()
            if (name.isEmpty()) continue
            val args = if (fn.isNull("arguments")) "{}" else fn.optString("arguments", "{}")
            val sig = tcObj.optString("thoughtSignature").ifBlank {
                tcObj.optString("thought_signature")
            }.ifBlank {
                tcObj.optJSONObject("extra_content")
                    ?.optJSONObject("google")
                    ?.optString("thought_signature", "")
                    .orEmpty()
            }.ifBlank { null }
            result.add(ToolCall(id = id, name = name, argumentsJson = args, thoughtSignature = sig))
        }
        return result
    }

    private fun extractCitations(root: JSONObject): List<CitationItem> {
        val result = mutableListOf<CitationItem>()
        val citationsArr = root.optJSONArray("citations")
        if (citationsArr != null) {
            for (i in 0 until citationsArr.length()) {
                val item = citationsArr.opt(i)
                when (item) {
                    is String -> if (item.startsWith("http")) {
                        result.add(CitationItem(title = item, url = item, sourceType = "provider_citation"))
                    }
                    is JSONObject -> {
                        val url = item.optString("url", item.optString("uri", ""))
                        val title = item.optString("title", url)
                        if (url.isNotBlank()) {
                            result.add(
                                CitationItem(
                                    title = title.ifBlank { url },
                                    url = url,
                                    snippet = item.optString("snippet", ""),
                                    sourceType = "provider_citation"
                                )
                            )
                        }
                    }
                }
            }
        }

        val groundingMeta = root.optJSONObject("groundingMetadata")
            ?: root.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("groundingMetadata")
            ?: root.optJSONObject("response")?.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("groundingMetadata")
        val groundingChunks = groundingMeta?.optJSONArray("groundingChunks")
        if (groundingChunks != null) {
            for (i in 0 until groundingChunks.length()) {
                val chunk = groundingChunks.optJSONObject(i) ?: continue
                val web = chunk.optJSONObject("web")
                if (web != null) {
                    val uri = web.optString("uri", "")
                    val title = web.optString("title", uri)
                    if (uri.isNotBlank()) {
                        result.add(
                            CitationItem(
                                title = title.ifBlank { uri },
                                url = uri,
                                snippet = "",
                                sourceType = "google_grounding"
                            )
                        )
                    }
                }
            }
        }

        return result
    }

    companion object {
        fun stripToolCallMarkup(text: String): String {
            if (text.isBlank()) return text
            var cleaned = text
            cleaned = cleaned.replace(Regex("""(?s)<tool_calls(?::[a-zA-Z0-9_\-]+)?>[\s\S]*?(?:</tool_calls(?::[a-zA-Z0-9_\-]+)?>|$)"""), "")
            cleaned = cleaned.replace(Regex("""(?s)<tool_call(?::[a-zA-Z0-9_\-]+)?>[\s\S]*?(?:</tool_call(?::[a-zA-Z0-9_\-]+)?>|$)"""), "")
            cleaned = cleaned.replace(Regex("""(?s)<\|tool_call\|>[\s\S]*?(?:<\|/tool_call\|>|$)"""), "")
            cleaned = cleaned.replace(Regex("""(?s)\[TOOL_CALLS\][\s\S]*?(?:\[/TOOL_CALLS\]|$)"""), "")
            cleaned = cleaned.replace(Regex("""</?tool_calls(?::[a-zA-Z0-9_\-]+)?>"""), "")
            cleaned = cleaned.replace(Regex("""</?tool_call(?::[a-zA-Z0-9_\-]+)?>"""), "")
            cleaned = cleaned.replace(Regex("""</?\|tool_call\|>"""), "")
            cleaned = cleaned.replace(Regex("""\[/?TOOL_CALLS\]"""), "")
            return cleaned.trim()
        }
    }

    private fun extractInlineToolCalls(text: String): List<ToolCall> {
        if (text.isBlank()) return emptyList()
        val list = mutableListOf<ToolCall>()
        var idx = 0

        fun parseCandidateJson(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) {
                try {
                    val arr = JSONArray(trimmed)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val name = item.optString("name", item.optJSONObject("function")?.optString("name", "")).trim()
                        if (name.isNotEmpty()) {
                            val args = when {
                                item.has("arguments") -> {
                                    val a = item.get("arguments")
                                    if (a is JSONObject) a.toString() else a.toString()
                                }
                                item.has("parameters") -> {
                                    val p = item.get("parameters")
                                    if (p is JSONObject) p.toString() else p.toString()
                                }
                                item.optJSONObject("function")?.has("arguments") == true -> {
                                    val a = item.getJSONObject("function").get("arguments")
                                    if (a is JSONObject) a.toString() else a.toString()
                                }
                                else -> "{}"
                            }
                            val callId = item.optString("id", "inline_call_${idx++}")
                            list.add(ToolCall(id = callId, name = name, argumentsJson = args))
                        }
                    }
                } catch (_: Exception) {}
            } else if (trimmed.startsWith("{")) {
                try {
                    val obj = JSONObject(trimmed)
                    val tcArr = obj.optJSONArray("tool_calls")
                    if (tcArr != null) {
                        for (i in 0 until tcArr.length()) {
                            val item = tcArr.optJSONObject(i) ?: continue
                            val name = item.optString("name", item.optJSONObject("function")?.optString("name", "")).trim()
                            if (name.isNotEmpty()) {
                                val args = when {
                                    item.has("arguments") -> item.get("arguments").toString()
                                    item.optJSONObject("function")?.has("arguments") == true -> item.getJSONObject("function").get("arguments").toString()
                                    else -> "{}"
                                }
                                val callId = item.optString("id", "inline_call_${idx++}")
                                list.add(ToolCall(id = callId, name = name, argumentsJson = args))
                            }
                        }
                        return
                    }
                    val name = obj.optString("name", obj.optJSONObject("function")?.optString("name", "")).trim()
                    if (name.isNotEmpty()) {
                        val args = when {
                            obj.has("arguments") -> {
                                val a = obj.get("arguments")
                                if (a is JSONObject) a.toString() else a.toString()
                            }
                            obj.has("parameters") -> {
                                val p = obj.get("parameters")
                                if (p is JSONObject) p.toString() else p.toString()
                            }
                            obj.optJSONObject("function")?.has("arguments") == true -> {
                                val a = obj.getJSONObject("function").get("arguments")
                                if (a is JSONObject) a.toString() else a.toString()
                            }
                            else -> "{}"
                        }
                        val callId = obj.optString("id", "inline_call_${idx++}")
                        list.add(ToolCall(id = callId, name = name, argumentsJson = args))
                    }
                } catch (_: Exception) {}
            }
        }

        // Format 1: <tool_calls:ID>...</tool_calls:ID> or <tool_calls>...</tool_calls>
        val toolCallsBlockRegex = Regex("""(?s)<tool_calls(?::[a-zA-Z0-9_\-]+)?>([\s\S]*?)</tool_calls(?::[a-zA-Z0-9_\-]+)?>""")
        toolCallsBlockRegex.findAll(text).forEach { m ->
            val inner = m.groupValues[1].trim()
            val innerCallRegex = Regex("""(?s)<tool_call(?::[a-zA-Z0-9_\-]+)?>([\s\S]*?)</tool_call(?::[a-zA-Z0-9_\-]+)?>""")
            val subMatches = innerCallRegex.findAll(inner).toList()
            if (subMatches.isNotEmpty()) {
                subMatches.forEach { sm -> parseCandidateJson(sm.groupValues[1]) }
            } else {
                parseCandidateJson(inner)
            }
        }

        // Format 2: <tool_call:ID>...</tool_call:ID> or <tool_call>...</tool_call>
        if (list.isEmpty()) {
            val singleCallRegex = Regex("""(?s)<tool_call(?::[a-zA-Z0-9_\-]+)?>([\s\S]*?)</tool_call(?::[a-zA-Z0-9_\-]+)?>""")
            singleCallRegex.findAll(text).forEach { m ->
                parseCandidateJson(m.groupValues[1])
            }
        }

        // Format 3: <|tool_call|>...</|tool_call|>
        if (list.isEmpty()) {
            val specialTagRegex = Regex("""(?s)<\|tool_call\|>([\s\S]*?)<\|/tool_call\|>""")
            specialTagRegex.findAll(text).forEach { m ->
                parseCandidateJson(m.groupValues[1])
            }
        }

        // Format 4: [TOOL_CALLS] [...] [/TOOL_CALLS]
        if (list.isEmpty()) {
            val bracketRegex = Regex("""(?s)\[TOOL_CALLS\]([\s\S]*?)\[/TOOL_CALLS\]""")
            bracketRegex.findAll(text).forEach { m ->
                parseCandidateJson(m.groupValues[1])
            }
        }

        // Format 5: ```json\n{"name": "...", "arguments": {...}}\n```
        if (list.isEmpty()) {
            val blockRegex = Regex("""```(?:json)?\s*(\{\s*"name"\s*:\s*".*?"\s*,\s*"arguments"\s*:\s*\{.*?\}\s*\})\s*```""", RegexOption.DOT_MATCHES_ALL)
            blockRegex.findAll(text).forEach { m ->
                parseCandidateJson(m.groupValues[1])
            }
        }

        return list
    }

    private class MutableToolCall(
        var id: String = "",
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder(),
        var thoughtSignature: String? = null
    )
}
