package com.tom.rv2ide.artificial.chat

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/**
 * Per-session persistent follow-up message queue backed by SharedPreferences (.apply()).
 * Survives rotation, backgrounding, and session switches. Capped at 20 items per session.
 */
class MessageQueueManager private constructor(appContext: Context) {

    private val prefs: SharedPreferences =
        appContext.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun enqueue(sessionId: String, text: String): Boolean {
        val clean = text.trim()
        if (sessionId.isBlank() || clean.isEmpty()) return false
        synchronized(lock) {
            val current = readListLocked(sessionId).toMutableList()
            if (current.size >= MAX_QUEUE_PER_SESSION) {
                return false
            }
            current.add(clean)
            writeListLocked(sessionId, current)
            return true
        }
    }

    fun dequeueNext(sessionId: String): String? {
        if (sessionId.isBlank()) return null
        synchronized(lock) {
            val current = readListLocked(sessionId).toMutableList()
            if (current.isEmpty()) return null
            val next = current.removeAt(0)
            writeListLocked(sessionId, current)
            return next
        }
    }

    fun removeAt(sessionId: String, index: Int): String? {
        if (sessionId.isBlank() || index < 0) return null
        synchronized(lock) {
            val current = readListLocked(sessionId).toMutableList()
            if (index >= current.size) return null
            val removed = current.removeAt(index)
            writeListLocked(sessionId, current)
            return removed
        }
    }

    fun updateAt(sessionId: String, index: Int, newText: String): Boolean {
        val clean = newText.trim()
        if (sessionId.isBlank() || index < 0 || clean.isEmpty()) return false
        synchronized(lock) {
            val current = readListLocked(sessionId).toMutableList()
            if (index >= current.size) return false
            current[index] = clean
            writeListLocked(sessionId, current)
            return true
        }
    }

    fun prepend(sessionId: String, text: String): Boolean {
        val clean = text.trim()
        if (sessionId.isBlank() || clean.isEmpty()) return false
        synchronized(lock) {
            val current = readListLocked(sessionId).toMutableList()
            if (current.size >= MAX_QUEUE_PER_SESSION) {
                current.removeAt(current.lastIndex)
            }
            current.add(0, clean)
            writeListLocked(sessionId, current)
            return true
        }
    }

    fun clear(sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(lock) {
            prefs.edit().remove(keyFor(sessionId)).apply()
        }
    }

    fun peekAll(sessionId: String): List<String> {
        if (sessionId.isBlank()) return emptyList()
        synchronized(lock) {
            return readListLocked(sessionId)
        }
    }

    fun size(sessionId: String): Int = peekAll(sessionId).size

    private fun keyFor(sessionId: String): String = "q_$sessionId"

    private fun readListLocked(sessionId: String): List<String> {
        val raw = prefs.getString(keyFor(sessionId), null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) {
                    result.add(item)
                }
            }
            result
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeListLocked(sessionId: String, items: List<String>) {
        if (items.isEmpty()) {
            prefs.edit().remove(keyFor(sessionId)).apply()
            return
        }
        val arr = JSONArray()
        for (item in items) {
            arr.put(item)
        }
        prefs.edit().putString(keyFor(sessionId), arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "cursed_message_queue"
        const val MAX_QUEUE_PER_SESSION = 20

        @Volatile
        private var instance: MessageQueueManager? = null

        fun getInstance(context: Context): MessageQueueManager {
            return instance ?: synchronized(this) {
                instance ?: MessageQueueManager(context.applicationContext ?: context).also {
                    instance = it
                }
            }
        }
    }
}
