package com.skylocal.s24

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("skylocal_s24", Context.MODE_PRIVATE)

    var ollamaUrl: String
        get() = sp.getString("ollama_url", "http://192.168.0.100:11434") ?: "http://192.168.0.100:11434"
        set(value) = sp.edit().putString("ollama_url", value.trim().trimEnd('/')).apply()

    var model: String
        get() = sp.getString("model", "qwen3-vl:2b") ?: "qwen3-vl:2b"
        set(value) = sp.edit().putString("model", value.trim()).apply()

    // "ollama" or "openai_compat"
    var provider: String
        get() = sp.getString("provider", "ollama") ?: "ollama"
        set(value) = sp.edit().putString("provider", value).apply()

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
}
