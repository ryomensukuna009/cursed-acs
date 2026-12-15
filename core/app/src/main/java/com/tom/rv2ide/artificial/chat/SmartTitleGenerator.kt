package com.tom.rv2ide.artificial.chat

import com.tom.rv2ide.artificial.agents.AIAgent
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.transport.ChatRole
import java.io.File
import java.util.Locale

/**
 * Intelligent conversation title derivation engine.
 * Strips conversational fillers, greetings, code fences, slash directives,
 * task prefixes, numbered lists, and Hindi/Hinglish colloquial fillers
 * to produce clean, concise 3-5 word conversation titles.
 * Prioritizes user intent over generic tool/file fallbacks, and guarantees
 * that generic placeholders ("New Conversation", "hello", "hi", "test")
 * are never permanently kept as the conversation title.
 */
object SmartTitleGenerator {

    private val FILLER_WORDS = setOf(
        "hello", "helo", "hellow", "hi", "hii", "hiii", "hey", "heyy", "heyyy", "hlo", "hloo",
        "hola", "namaste", "namaskar", "greetings", "howdy", "sup", "yo", "there",
        "sun", "suno", "bhai", "bro", "sir", "yaar", "buddy", "boss", "batao", "btao",
        "please", "pls", "plz", "can", "could", "would", "you",
        "i", "want", "need", "help", "me", "to", "how", "kya", "kyun", "kyon", "kyu",
        "ye", "yeh", "wo", "woh", "dekho", "dekh", "ek", "ab", "tell", "explain",
        "karo", "kardo", "krdo", "kr", "kar", "do",
        "pata", "nahi", "ho", "raha", "rahi", "rahe", "hai", "hain", "kaise", "hua",
        "kuch", "mera", "meri", "mere", "wala", "wali", "wale", "thoda", "thodi", "bahut", "bhayankar",
        "test", "testing", "test1", "check", "just", "so", "well",
        "okay", "ok", "yes", "no", "good", "morning", "afternoon", "evening", "night",
        "me", "pe", "se", "ko", "ka", "ki", "ke", "bhi", "par", "waqt",
        "a", "an", "the", "and", "or", "but", "in", "on", "at", "for", "with", "from",
        "up", "down", "out", "off", "over", "under", "then", "when", "where", "why",
        "all", "any", "some", "such", "than", "too", "very", "will", "it", "its", "we", "they", "them",
        "my", "our", "their", "is", "am", "are", "was", "were", "be", "been", "being",
        "have", "has", "had", "does", "did", "doing", "man", "literally", "litterly",
        "sometime", "sometimes", "automatically", "sutomatically",
        "upar", "niche", "krte", "karte", "karta", "karti", "karna", "karenge",
        "jaa", "ja", "apn", "apna", "apne", "apni", "hum", "humare", "hamare",
        "faltu", "chahiye", "bina", "saari", "saara", "saare", "baar",
        "idhar", "udhar", "poori", "poora", "poore", "tarah", "wagera",
        "har", "jis", "jise", "jisko", "abhi", "tak", "sab",
        "tera", "teri", "tere", "uska", "uski", "uske", "unka", "unki", "unke",
        "tha", "thi", "the", "hui", "hue", "pehle", "baad", "de", "dena",
        // Question & generic filler words that produced broken titles ("What", "What Like")
        "what", "whats", "what's", "like", "this", "that", "these", "those",
        "why", "when", "where", "which", "who", "whom", "whose",
        "casual", "simple", "initial", "quick", "general", "question", "inquiry",
        "chatting", "greeting", "conversation", "untitled",
        "hmm", "hmmm", "umm", "uhh", "bruh", "dude", "mate", "friend",
        "something", "anything", "nothing", "everything", "some", "thing", "stuff",
        "actually", "basically", "maybe", "really", "seriously",
        "see", "look", "give", "get", "let", "lets", "go", "make", "try", "know", "think", "say"
    )

    // Words that can form a good 3-5 word title with a target (e.g. "Fix Gradle Build")
    // but must NEVER stand alone as a 1-word title.
    private val SINGLE_WORD_BLOCKLIST = setOf(
        "what", "like", "fix", "make", "create", "update", "check", "help", "test",
        "testing", "error", "bug", "issue", "code", "file", "project", "app",
        "build", "run", "analyze", "analysis", "explain", "show", "tell",
        "please", "thanks", "thank", "sorry", "ok", "okay", "yes", "no", "hi", "hey", "hello"
    )

    private val DIRECTIVE_PREFIX_PATTERNS = listOf(
        Regex("""(?i)^/[a-zA-Z0-9_\-]+\s*"""), // /goal, /fix, /teamwork, /boost, /edit, etc.
        Regex("""(?i)^(?:task|goal|prompt|objective|instruction|instructions|requirement|requirements|issue|bug|problem|fix|feat|feature)\s*[:\-–—]\s*"""),
        Regex("""^\d+[\.\)\-–—:]\s*"""), // 1. , 1 - , 1) , etc.
        Regex("""^[@#][a-zA-Z0-9_\-]+\s*""") // @agent, etc.
    )

    private val GENERIC_TITLE_PATTERNS = listOf(
        Regex("""(?i)^new\s+(conversation|chat|session).*"""),
        Regex("""(?i)^untitled.*"""),
        Regex("""(?i)^h+[e|a]*l+o+.*"""),
        Regex("""(?i)^h+i+.*"""),
        Regex("""(?i)^h+e+y+.*"""),
        Regex("""(?i)^h+l+o+.*"""),
        Regex("""(?i)^there.*"""),
        Regex("""(?i)^good\s+(morning|afternoon|evening|night|day).*"""),
        Regex("""(?i)^how\s+are\s+you.*"""),
        Regex("""(?i)^k[a|e]ise\s+ho.*"""),
        Regex("""(?i)^kya\s+haal.*"""),
        Regex("""(?i)^what'?s\s+up.*"""),
        Regex("""(?i)^test\b.*"""),
        Regex("""(?i)^testing\b.*"""),
        Regex("""(?i)^chat\b.*"""),
        Regex("""(?i)^conversation\b.*"""),
        Regex("""(?i).*discussion$"""),
        Regex("""(?i)^greeting.*"""),
        Regex("""(?i).*\bgreeting(s)?\b.*"""),
        Regex("""(?i)^casual\s+.*"""),
        Regex("""(?i)^simple\s+(greeting|chat|question|hello).*"""),
        Regex("""(?i)^general\s+(inquiry|question|chat|help).*"""),
        Regex("""(?i)^quick\s+(question|chat|check).*"""),
        Regex("""(?i)^what\s+like\b.*"""),
        Regex("""(?i)^active\s+workspace.*"""),
        Regex("""(?i)^workspace\s+task.*""")
    )

    private fun formatTitleText(words: List<String>): String {
        val candidate = words.joinToString(" ") { word ->
            word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        }
        return if (candidate.length <= 36) candidate else candidate.take(33).trimEnd() + "…"
    }

    fun isGenericTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return true
        val trimmed = title.trim()
        if (trimmed.length < 3) return true
        val stripped = trimmed.lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9\s._\-]"""), " ").trim()
        if (stripped in FILLER_WORDS || stripped in SINGLE_WORD_BLOCKLIST) return true
        val words = stripped.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        if (words.all { it in FILLER_WORDS }) return true
        // Reject single-word titles unless it looks like a concrete file/symbol name (has '.', '_', or >= 9 chars not in blocklist)
        if (words.size == 1) {
            val w = words[0]
            val looksLikeIdentifier = w.contains('.') || w.contains('_') || (w.length >= 9 && w !in SINGLE_WORD_BLOCKLIST)
            if (!looksLikeIdentifier) return true
        }
        return GENERIC_TITLE_PATTERNS.any { it.matches(trimmed) || it.matches(stripped) }
    }

    fun generateTitle(message: String): String {
        // Strip code fences, inline backticks, and URLs first
        val withoutCode = message
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""`[^`]+`"""), " ")
            .replace(Regex("""https?://\S+"""), " ")

        val lines = withoutCode.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return "New Conversation"

        // Search through lines for the first line with real intent
        for (line in lines) {
            // Strip command directives, prefixes (/goal, Task:, 1., etc.) iteratively
            var cleanedLine = line
            var changed = true
            while (changed) {
                changed = false
                for (pat in DIRECTIVE_PREFIX_PATTERNS) {
                    if (pat.containsMatchIn(cleanedLine)) {
                        cleanedLine = cleanedLine.replaceFirst(pat, "").trim()
                        changed = true
                    }
                }
            }

            val words = cleanedLine.split(Regex("""[\s\p{Punct}&&[^\-_]]+""")).filter { it.isNotBlank() }
            if (words.isEmpty()) continue

            // Filter conversational greetings/fillers (English and Hindi)
            val meaningful = mutableListOf<String>()
            for (word in words) {
                val lower = word.lowercase(Locale.ROOT)
                if (lower in FILLER_WORDS) {
                    continue
                }
                if (lower.length <= 1 && !word.any { it.isDigit() }) {
                    continue
                }
                meaningful.add(word)
                if (meaningful.size >= 5) break
            }

            if (meaningful.size >= 2) {
                val title = formatTitleText(meaningful)
                if (!isGenericTitle(title)) {
                    return title
                }
            } else if (meaningful.size == 1) {
                // Only use a single meaningful word if paired with non-filler context or concrete file/identifier
                val single = meaningful[0]
                val candidate = formatTitleText(listOf(single))
                if (!isGenericTitle(candidate)) {
                    return candidate
                }
                val nonFillerContext = words.filter { it.lowercase(Locale.ROOT) !in FILLER_WORDS || it.lowercase(Locale.ROOT) in listOf("fix", "build", "error", "app", "project", "file") }.take(4)
                if (nonFillerContext.size >= 2) {
                    val combined = formatTitleText(nonFillerContext)
                    if (!isGenericTitle(combined)) return combined
                }
            }
        }

        return "New Conversation"
    }

    /**
     * Synthesizes a clean, high-signal conversation title across up to the first 3 user messages.
     * Extracts core nouns, action verbs, errors, or module references across messages,
     * skipping conversational fillers and greetings to create a unified 3-5 word summary.
     */
    fun summarizeFirst3UserMessages(userMessages: List<ChatMessageItem>): String {
        // Ignore pure greeting/filler messages so Turn 1 "Hello" never pollutes Turn 2's task title
        val substantive = userMessages.filter { !isGenericTitle(generateTitle(it.content)) }
        val msgs = (if (substantive.isNotEmpty()) substantive else userMessages).take(3)
        if (msgs.isEmpty()) return "New Conversation"

        if (msgs.size == 1) {
            val t = generateTitle(msgs[0].content)
            if (!isGenericTitle(t) && t != "New Conversation") return t
        }

        val perMessageWords = mutableListOf<List<String>>()
        val seenWords = mutableSetOf<String>()

        for (msg in msgs) {
            val withoutCode = msg.content
                .replace(Regex("""```[\s\S]*?```"""), " ")
                .replace(Regex("""`[^`]+`"""), " ")
                .replace(Regex("""https?://\S+"""), " ")

            val msgExtracted = mutableListOf<String>()
            for (line in withoutCode.lines()) {
                var cleaned = line.trim()
                var changed = true
                while (changed) {
                    changed = false
                    for (pat in DIRECTIVE_PREFIX_PATTERNS) {
                        if (pat.containsMatchIn(cleaned)) {
                            cleaned = cleaned.replaceFirst(pat, "").trim()
                            changed = true
                        }
                    }
                }
                val words = cleaned.split(Regex("""[\s\p{Punct}&&[^\-_]]+""")).filter { it.isNotBlank() }
                for (w in words) {
                    val lower = w.lowercase(Locale.ROOT)
                    if (lower in FILLER_WORDS || lower.length <= 1) continue
                    if (seenWords.add(lower)) {
                        msgExtracted.add(w)
                    }
                    if (msgExtracted.size >= 3) break
                }
                if (msgExtracted.size >= 3) break
            }
            if (msgExtracted.isNotEmpty()) {
                perMessageWords.add(msgExtracted)
            }
        }

        val combinedKeyWords = mutableListOf<String>()
        if (perMessageWords.isNotEmpty()) {
            val maxPerMsg = if (perMessageWords.size >= 3) 2 else if (perMessageWords.size == 2) 2 else 4
            for (words in perMessageWords) {
                combinedKeyWords.addAll(words.take(maxPerMsg))
                if (combinedKeyWords.size >= 5) break
            }
        }

        if (combinedKeyWords.isNotEmpty()) {
            val title = formatTitleText(combinedKeyWords.take(5))
            if (!isGenericTitle(title) && title != "New Conversation") {
                return title
            }
        }

        // Fallback to per-message candidates
        for (msg in msgs.asReversed()) {
            val t = generateTitle(msg.content)
            if (!isGenericTitle(t) && t != "New Conversation") return t
        }

        return "New Conversation"
    }

    /**
     * Derives a smart, descriptive title across the conversation history.
     * Summarizes the user's intent across up to their first 3 messages to capture
     * the true task and context rather than an isolated greeting or partial prompt.
     * Only falls back to file modifications or tool actions when all user messages
     * are generic greetings or empty.
     */
    fun deriveFromConversation(messages: List<ChatMessageItem>): String {
        val userMessages = messages.filter { it.role == com.tom.rv2ide.artificial.transport.ChatRole.USER }
        if (userMessages.isNotEmpty()) {
            val smartSummary = summarizeFirst3UserMessages(userMessages)
            if (!isGenericTitle(smartSummary) && smartSummary != "New Conversation") {
                return smartSummary
            }
        }

        // Fallback to per-message inspection forwards
        for (userMsg in userMessages) {
            val title = generateTitle(userMsg.content)
            if (!isGenericTitle(title) && title != "New Conversation") {
                return title
            }
        }

        // Try latest user message backwards
        for (userMsg in userMessages.asReversed()) {
            val title = generateTitle(userMsg.content)
            if (!isGenericTitle(title) && title != "New Conversation") {
                return title
            }
        }

        // 3. Fallback to file modifications across the conversation if user messages were generic
        val modifiedFiles = messages.flatMap { it.fileModifications }
        if (modifiedFiles.isNotEmpty()) {
            val primaryFile = File(modifiedFiles.first().filePath).name
            return if (primaryFile.isNotBlank()) "Edit $primaryFile" else "Project Code Changes"
        }

        // 4. Fallback to executed tool actions if user messages were generic
        val toolCalls = messages.flatMap { it.toolCalls }
        if (toolCalls.isNotEmpty()) {
            val primaryTool = toolCalls.first().name
            val actionName = when {
                primaryTool.contains("build", ignoreCase = true) -> "Project Build"
                primaryTool.contains("test", ignoreCase = true) -> "Run Unit Tests"
                primaryTool.contains("grep", ignoreCase = true) || primaryTool.contains("search", ignoreCase = true) -> "Codebase Search"
                primaryTool.contains("file", ignoreCase = true) -> "File Operations"
                else -> primaryTool.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            }
            return actionName
        }

        // 5. Inspect assistant messages for main task mentions (e.g. "I will fix...", "Creating...")
        val assistantMessages = messages.filter { it.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT }
        for (assistantMsg in assistantMessages) {
            val firstLine = assistantMsg.content.lineSequence().firstOrNull { it.isNotBlank() } ?: continue
            val title = generateTitle(firstLine)
            if (!isGenericTitle(title) && title != "New Conversation") {
                return title
            }
        }

        return "New Conversation"
    }

    /**
     * Queries the AI model to generate a crisp 3-5 word title summarizing
     * the conversation context. Falls back gracefully to heuristic derivation if
     * offline, uninitialized, or upon network failure.
     */
    suspend fun generateAiTitle(
        conversation: ChatConversation,
        agent: AIAgent?
    ): String? {
        val heuristic = deriveFromConversation(conversation.messages)
        if (agent == null || !agent.isInitialized()) {
            return heuristic
        }
        return try {
            // Only send substantive user prompts to AI title generator — never ask AI to title "Hello"
            val userMessages = conversation.messages
                .filter { it.role == ChatRole.USER && !isGenericTitle(generateTitle(it.content)) }
                .take(3)
            if (userMessages.isEmpty()) return heuristic
            val conversationSnippet = userMessages.joinToString("\n") { "User: ${it.content.take(180)}" }

            val prompt = "Summarize the user's concrete coding/app task below into a 3 to 5 word title (e.g. 'Analyze Mod Menu Project', 'Fix Gradle Linker Error'). Return ONLY the title text, no quotes, no markdown, no punctuation:\n\n$conversationSnippet"

            val rawText = if (agent is com.tom.rv2ide.artificial.agents.UniversalProviderAgent) {
                agent.generateQuickTitle(prompt)?.trim()
            } else {
                agent.generateCode(
                    prompt = prompt,
                    context = null,
                    language = "text",
                    projectStructure = null
                ).getOrNull()?.trim()
            }

            if (!rawText.isNullOrBlank()) {
                val clean = rawText
                    .replace(Regex("""^["'`]+|["'`]+$"""), "")
                    .replace(Regex("""^Title:\s*""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""[.!?:;]+$"""), "")
                    .lineSequence()
                    .firstOrNull { it.isNotBlank() }
                    ?.trim() ?: ""

                val words = clean.split(Regex("""\s+""")).take(5).joinToString(" ")
                val formatted = words.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
                if (formatted.length in 4..40 && !isGenericTitle(formatted)) {
                    return formatted
                }
            }
            heuristic
        } catch (_: Throwable) {
            heuristic
        }
    }

    suspend fun generateAiTitleWithFallback(
        conversation: ChatConversation,
        agentManager: AIAgentManager?
    ): String {
        val agent = agentManager?.getCurrentAgent()
        return generateAiTitle(conversation, agent) ?: deriveFromConversation(conversation.messages)
    }
}

