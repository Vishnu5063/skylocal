package com.skylocal.s24

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("skylocal_s24", Context.MODE_PRIVATE)

    // "on_device" (no PC needed!) | "ollama" | "openai_compat"
    var provider: String
        get() = sp.getString("provider", "on_device") ?: "on_device"
        set(value) = sp.edit().putString("provider", value).apply()

    var localModelPath: String
        get() = sp.getString("local_model_path", "") ?: ""
        set(value) = sp.edit().putString("local_model_path", value.trim()).apply()

    var ollamaUrl: String
        get() = sp.getString("ollama_url", "http://192.168.0.100:11434") ?: "http://192.168.0.100:11434"
        set(value) = sp.edit().putString("ollama_url", value.trim().trimEnd('/')).apply()

    var model: String
        get() = sp.getString("model", "qwen3-vl:2b") ?: "qwen3-vl:2b"
        set(value) = sp.edit().putString("model", value.trim()).apply()

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(value) = sp.edit().putString("api_key", value.trim()).apply()

    // "smart" | "ask" | "guide"
    var approvalMode: String
        get() = sp.getString("approval_mode", "smart") ?: "smart"
        set(value) = sp.edit().putString("approval_mode", value).apply()

    var speakReplies: Boolean
        get() = sp.getBoolean("speak_replies", true)
        set(value) = sp.edit().putBoolean("speak_replies", value).apply()

    var continuousListening: Boolean
        get() = sp.getBoolean("continuous_listening", true)
        set(value) = sp.edit().putBoolean("continuous_listening", value).apply()

    var wakeWordOnly: Boolean
        get() = sp.getBoolean("wake_word_only", false)
        set(value) = sp.edit().putBoolean("wake_word_only", value).apply()

    var visionEnabled: Boolean
        get() = sp.getBoolean("vision_enabled", true)
        set(value) = sp.edit().putBoolean("vision_enabled", value).apply()

    var researchAlertsEnabled: Boolean
        get() = sp.getBoolean("research_alerts_enabled", true)
        set(value) = sp.edit().putBoolean("research_alerts_enabled", value).apply()

    var speculativeEnabled: Boolean
        get() = sp.getBoolean("speculative_enabled", true)
        set(value) = sp.edit().putBoolean("speculative_enabled", value).apply()

    var narrateSteps: Boolean
        get() = sp.getBoolean("narrate_steps", false)
        set(value) = sp.edit().putBoolean("narrate_steps", value).apply()

    var largeOverlay: Boolean
        get() = sp.getBoolean("large_overlay", false)
        set(value) = sp.edit().putBoolean("large_overlay", value).apply()
}
