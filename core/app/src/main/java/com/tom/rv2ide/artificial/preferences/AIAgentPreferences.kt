package com.tom.rv2ide.artificial.preferences

import android.content.Context
import com.tom.rv2ide.artificial.models.ReasoningEffort

object AIAgentPreferences {
    const val PREFS_NAME = "ai_agent_prefs"
    const val KEY_REASONING_EFFORT = "ai_agent_reasoning_effort"
    const val KEY_HIDE_TIMELINE = "pref_hide_ai_timeline"
    const val KEY_ACTIVITY_DISPLAY_STYLE = "ai_activity_display_style"
    const val STYLE_INLINE = "inline"
    const val STYLE_COMPACT = "compact"
    const val KEY_BACKUP_PROVIDER_ID = "ai_backup_failover_provider_id"
    const val KEY_BACKUP_MODEL_ID = "ai_backup_failover_model_id"
    const val KEY_VISION_BRIDGE_PROVIDER_ID = "ai_vision_bridge_provider_id"
    const val KEY_VISION_BRIDGE_MODEL_ID = "ai_vision_bridge_model_id"
    const val KEY_VISION_BRIDGE_MASTER_ENABLED = "ai_vision_bridge_master_enabled"
    const val KEY_AUTO_VISION_BRIDGE = "ai_auto_vision_bridge_enabled"
    const val KEY_FORCE_VISION_BRIDGE_ON_VISION_MODELS = "ai_force_vision_bridge_on_vision_models"

    fun getActivityDisplayStyle(context: Context? = null): String {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
        if (ctx == null) return STYLE_INLINE
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return when (pref.getString(KEY_ACTIVITY_DISPLAY_STYLE, STYLE_INLINE)) {
            STYLE_COMPACT -> STYLE_COMPACT
            else -> STYLE_INLINE
        }
    }

    fun isInlineActivityStyle(context: Context? = null): Boolean {
        return getActivityDisplayStyle(context) == STYLE_INLINE
    }

    fun setActivityDisplayStyle(context: Context, style: String) {
        val normalized = if (style == STYLE_COMPACT) STYLE_COMPACT else STYLE_INLINE
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pref.edit().putString(KEY_ACTIVITY_DISPLAY_STYLE, normalized).apply()
    }

    fun isTimelineHidden(context: Context? = null): Boolean {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
        if (ctx == null) return false
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return pref.getBoolean(KEY_HIDE_TIMELINE, false)
    }

    fun setTimelineHidden(context: Context, hidden: Boolean) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pref.edit().putBoolean(KEY_HIDE_TIMELINE, hidden).apply()
    }

    fun getReasoningEffort(context: Context? = null): ReasoningEffort {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
        if (ctx == null) return ReasoningEffort.AUTO
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = pref.getString(KEY_REASONING_EFFORT, ReasoningEffort.AUTO.key)
        return ReasoningEffort.fromKey(key)
    }

    /**
     * Resolves effective reasoning effort:
     * If the model name explicitly declares reasoning effort (e.g. qwen...:low, ...:medium, ...:xhigh),
     * respects and listens to the model's requested effort.
     * Otherwise, falls back to the user's slider setting.
     */
    fun getEffectiveReasoningEffort(context: Context? = null, modelId: String? = null): ReasoningEffort {
        val modelDeclared = ReasoningEffort.detectFromModelId(modelId)
        if (modelDeclared != null) {
            return modelDeclared
        }
        return getReasoningEffort(context)
    }

    fun setReasoningEffort(context: Context, effort: ReasoningEffort) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pref.edit().putString(KEY_REASONING_EFFORT, effort.key).apply()
    }

    fun getBackupModel(context: Context? = null): Pair<String, String>? {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
            ?: return null
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prov = pref.getString(KEY_BACKUP_PROVIDER_ID, "")?.trim().orEmpty()
        val model = pref.getString(KEY_BACKUP_MODEL_ID, "")?.trim().orEmpty()
        return if (prov.isNotEmpty() && model.isNotEmpty()) prov to model else null
    }

    fun setBackupModel(context: Context, providerId: String?, modelId: String?) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val p = providerId?.trim().orEmpty()
        val m = modelId?.trim().orEmpty()
        if (p.isEmpty() || m.isEmpty()) {
            pref.edit().remove(KEY_BACKUP_PROVIDER_ID).remove(KEY_BACKUP_MODEL_ID).apply()
        } else {
            pref.edit().putString(KEY_BACKUP_PROVIDER_ID, p).putString(KEY_BACKUP_MODEL_ID, m).apply()
        }
    }

    fun getVisionBridgeModel(context: Context? = null): Pair<String, String>? {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
            ?: return null
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prov = pref.getString(KEY_VISION_BRIDGE_PROVIDER_ID, "")?.trim().orEmpty()
        val model = pref.getString(KEY_VISION_BRIDGE_MODEL_ID, "")?.trim().orEmpty()
        return if (prov.isNotEmpty() && model.isNotEmpty()) prov to model else null
    }

    fun setVisionBridgeModel(context: Context, providerId: String?, modelId: String?) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val p = providerId?.trim().orEmpty()
        val m = modelId?.trim().orEmpty()
        if (p.isEmpty() || m.isEmpty()) {
            pref.edit().remove(KEY_VISION_BRIDGE_PROVIDER_ID).remove(KEY_VISION_BRIDGE_MODEL_ID).apply()
        } else {
            pref.edit().putString(KEY_VISION_BRIDGE_PROVIDER_ID, p).putString(KEY_VISION_BRIDGE_MODEL_ID, m).apply()
        }
    }

    fun isAutoVisionBridgeEnabled(context: Context? = null): Boolean {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
        if (ctx == null) return true
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return pref.getBoolean(KEY_AUTO_VISION_BRIDGE, true)
    }

    fun setAutoVisionBridgeEnabled(context: Context, enabled: Boolean) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pref.edit().putBoolean(KEY_AUTO_VISION_BRIDGE, enabled).apply()
    }

    fun isVisionBridgeEnabled(context: Context? = null): Boolean {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
        if (ctx == null) return true
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return pref.getBoolean(KEY_VISION_BRIDGE_MASTER_ENABLED, true)
    }

    fun setVisionBridgeEnabled(context: Context, enabled: Boolean) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pref.edit().putBoolean(KEY_VISION_BRIDGE_MASTER_ENABLED, enabled).apply()
    }

    fun isForceVisionBridgeOnVisionModels(context: Context? = null): Boolean {
        val ctx = context?.applicationContext
            ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
        if (ctx == null) return false
        val pref = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return pref.getBoolean(KEY_FORCE_VISION_BRIDGE_ON_VISION_MODELS, false)
    }

    fun setForceVisionBridgeOnVisionModels(context: Context, enabled: Boolean) {
        val pref = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        pref.edit().putBoolean(KEY_FORCE_VISION_BRIDGE_ON_VISION_MODELS, enabled).apply()
    }
}
