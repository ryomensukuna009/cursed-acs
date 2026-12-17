/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  High-FPS in-memory cached VectorDrawable provider/model logo helper.
 */

package com.tom.rv2ide.artificial.chat

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import com.tom.rv2ide.R
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object ProviderIconHelper {

    private val constantStateCache = ConcurrentHashMap<Int, Drawable.ConstantState>()
    private val drawableCache = ConcurrentHashMap<Int, Drawable>()

    @DrawableRes
    fun resolveLogoRes(providerId: String?, modelId: String?): Int {
        val model = modelId.orEmpty().lowercase(Locale.ROOT)
        val prov = providerId.orEmpty().lowercase(Locale.ROOT)

        // 1. Model-family specificity first (e.g. Claude / GPT / Qwen / DeepSeek hosted via Antigravity or OpenRouter)
        when {
            model.contains("claude") || model.contains("sonnet") || model.contains("opus") || model.contains("haiku") ->
                return R.drawable.ic_logo_anthropic
            model.contains("gpt") || model.contains("chatgpt") || model.contains("codex") ||
                model.startsWith("o1") || model.startsWith("o3") || model.startsWith("o4") ||
                model.contains("/o1") || model.contains("/o3") || model.contains("/o4") ->
                return R.drawable.ic_logo_openai
            model.contains("gemini") || model.contains("argon") || model.contains("hydrogen") || model.contains("gemma") ->
                return R.drawable.ic_logo_gemini
            model.contains("deepseek") ->
                return R.drawable.ic_logo_deepseek
            model.contains("qwen") || model.contains("qwq") ->
                return R.drawable.ic_logo_qwen
            model.contains("grok") ->
                return R.drawable.ic_logo_grok
            model.contains("llama") || model.contains("meta") ->
                return R.drawable.ic_logo_meta
            model.contains("mistral") || model.contains("mixtral") || model.contains("codestral") || model.contains("devstral") || model.contains("pixtral") ->
                return R.drawable.ic_logo_mistral
            model.contains("sonar") || model.contains("perplexity") ->
                return R.drawable.ic_logo_perplexity
            model.contains("command") || model.contains("cohere") || model.contains("aya") ->
                return R.drawable.ic_logo_cohere
            model.contains("nemotron") || model.contains("nvidia") ->
                return R.drawable.ic_logo_nvidia
            model.contains("kimi") || model.contains("moonshot") ->
                return R.drawable.ic_logo_kimi
            model.contains("glm") || model.contains("zhipu") || model.contains("chatglm") ->
                return R.drawable.ic_logo_zhipu
            model.contains("minimax") || model.contains("abab") ->
                return R.drawable.ic_logo_minimax
            model.contains("huggingface") || model.contains("smollm") || model.contains("starcoder") ->
                return R.drawable.ic_logo_huggingface
            model.contains("kilo") ->
                return R.drawable.ic_logo_kilo
        }

        // 2. Provider fallback
        return when {
            prov.contains("antigravity") || prov == "agy" -> R.drawable.ic_logo_antigravity
            prov.contains("openai") || prov.contains("chatgpt") || prov.contains("codex") -> R.drawable.ic_logo_openai
            prov.contains("anthropic") || prov.contains("claude") -> R.drawable.ic_logo_anthropic
            prov.contains("gemini") || prov.contains("google") -> R.drawable.ic_logo_gemini
            prov.contains("openrouter") -> R.drawable.ic_logo_openrouter
            prov.contains("deepseek") -> R.drawable.ic_logo_deepseek
            prov.contains("qwen") || prov.contains("alibaba") || prov.contains("dashscope") -> R.drawable.ic_logo_qwen
            prov.contains("opencode") -> R.drawable.ic_logo_opencode
            prov.contains("cerebras") -> R.drawable.ic_logo_cerebras
            prov.contains("grok") || prov.contains("xai") -> R.drawable.ic_logo_grok
            prov.contains("ollama") || prov.contains("local") || prov.contains("lmstudio") -> R.drawable.ic_logo_ollama
            prov.contains("llama") || prov.contains("meta") -> R.drawable.ic_logo_meta
            prov.contains("mistral") -> R.drawable.ic_logo_mistral
            prov.contains("groq") -> R.drawable.ic_logo_groq
            prov.contains("perplexity") -> R.drawable.ic_logo_perplexity
            prov.contains("cohere") -> R.drawable.ic_logo_cohere
            prov.contains("nvidia") -> R.drawable.ic_logo_nvidia
            prov.contains("sambanova") -> R.drawable.ic_logo_ai_default
            prov.contains("huggingface") || prov == "hf" -> R.drawable.ic_logo_huggingface
            prov.contains("kilo") -> R.drawable.ic_logo_kilo
            prov.contains("kimi") || prov.contains("moonshot") -> R.drawable.ic_logo_kimi
            prov.contains("zhipu") || prov.contains("glm") || prov.contains("bigmodel") -> R.drawable.ic_logo_zhipu
            prov.contains("minimax") -> R.drawable.ic_logo_minimax
            else -> R.drawable.ic_logo_ai_default
        }
    }

    fun resolveBrandAccentColor(providerId: String?, modelId: String?): Int {
        if (providerId?.contains("sambanova", ignoreCase = true) == true) {
            return Color.parseColor("#FF6B00")
        }
        return when (resolveLogoRes(providerId, modelId)) {
            R.drawable.ic_logo_openai -> Color.parseColor("#10A37F")
            R.drawable.ic_logo_anthropic -> Color.parseColor("#D97757")
            R.drawable.ic_logo_gemini -> Color.parseColor("#4285F4")
            R.drawable.ic_logo_antigravity -> Color.parseColor("#4285F4")
            R.drawable.ic_logo_openrouter -> Color.parseColor("#6366F1")
            R.drawable.ic_logo_deepseek -> Color.parseColor("#4D6BFE")
            R.drawable.ic_logo_qwen -> Color.parseColor("#615CED")
            R.drawable.ic_logo_opencode -> Color.parseColor("#38BDF8")
            R.drawable.ic_logo_cerebras -> Color.parseColor("#F97316")
            R.drawable.ic_logo_grok -> Color.parseColor("#F1F3F5")
            R.drawable.ic_logo_ollama -> Color.parseColor("#F1F3F5")
            R.drawable.ic_logo_meta -> Color.parseColor("#0082FB")
            R.drawable.ic_logo_mistral -> Color.parseColor("#FF8205")
            R.drawable.ic_logo_groq -> Color.parseColor("#F55036")
            R.drawable.ic_logo_perplexity -> Color.parseColor("#20B8CD")
            R.drawable.ic_logo_cohere -> Color.parseColor("#D18EE2")
            R.drawable.ic_logo_nvidia -> Color.parseColor("#76B900")
            R.drawable.ic_logo_huggingface -> Color.parseColor("#FFD21E")
            R.drawable.ic_logo_kilo -> Color.parseColor("#F59E0B")
            R.drawable.ic_logo_kimi -> Color.parseColor("#38BDF8")
            R.drawable.ic_logo_zhipu -> Color.parseColor("#3B82F6")
            R.drawable.ic_logo_minimax -> Color.parseColor("#F43F5E")
            else -> Color.parseColor("#9AA3B2")
        }
    }

    /**
     * Returns a lightweight cached VectorDrawable (backed by pre-cached ConstantState so XML is
     * inflated at most once per process and zero bitmaps are ever decoded).
     */
    fun getCachedDrawable(context: Context, providerId: String?, modelId: String?): Drawable? {
        val resId = resolveLogoRes(providerId, modelId)
        return getCachedDrawableByRes(context, resId)
    }

    fun getCachedDrawableByRes(context: Context, @DrawableRes resId: Int): Drawable? {
        val appCtx = context.applicationContext ?: context
        val state = constantStateCache[resId]
        val instance = if (state != null) {
            state.newDrawable(appCtx.resources)
        } else {
            val base = drawableCache[resId] ?: AppCompatResources.getDrawable(appCtx, resId)?.also {
                drawableCache.putIfAbsent(resId, it)
                it.constantState?.let { cs -> constantStateCache.putIfAbsent(resId, cs) }
            }
            base?.constantState?.newDrawable(appCtx.resources) ?: base
        }
        return instance?.mutate()?.also {
            DrawableCompat.setTintList(it, null)
            it.clearColorFilter()
        }
    }

    fun bindLogo(imageView: ImageView, providerId: String?, modelId: String?) {
        ImageViewCompat.setImageTintList(imageView, null)
        imageView.imageTintList = null
        imageView.clearColorFilter()
        val drawable = getCachedDrawable(imageView.context, providerId, modelId)
        if (drawable != null) {
            imageView.setImageDrawable(drawable)
        } else {
            imageView.setImageResource(resolveLogoRes(providerId, modelId))
        }
        ImageViewCompat.setImageTintList(imageView, null)
        imageView.clearColorFilter()
    }

    fun bindTextStartLogo(textView: TextView, providerId: String?, modelId: String?, sizePx: Int) {
        TextViewCompat.setCompoundDrawableTintList(textView, null)
        val drawable = getCachedDrawable(textView.context, providerId, modelId)?.apply {
            setBounds(0, 0, sizePx, sizePx)
        }
        textView.setCompoundDrawablesRelative(drawable, null, null, null)
        TextViewCompat.setCompoundDrawableTintList(textView, null)
    }

    fun clearCache() {
        constantStateCache.clear()
        drawableCache.clear()
    }
}
