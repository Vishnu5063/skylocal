package com.skylocal.s24

import android.content.Context
import org.json.JSONArray

/** Persistent zero-limit on-device memories and notes stored locally on the S24. */
class LocalMemory(context: Context) {
    private val sp = context.getSharedPreferences("skylocal_memory", Context.MODE_PRIVATE)

    fun addMemory(text: String) {
        val list = getMemories().toMutableList()
        list.add(0, text.trim())
        saveList("memories", list.take(200))
    }

    fun getMemories(): List<String> = readList("memories")

    fun clearMemories() = saveList("memories", emptyList())

    fun addNote(text: String) {
        val list = getNotes().toMutableList()
        list.add(0, text.trim())
        saveList("notes", list.take(200))
    }

    fun getNotes(): List<String> = readList("notes")

    fun clearNotes() = saveList("notes", emptyList())

    private fun readList(key: String): List<String> {
        val raw = sp.getString(key, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveList(key: String, items: List<String>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        sp.edit().putString(key, arr.toString()).apply()
    }
}
