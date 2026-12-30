package com.tudichtruyen.lite

import java.util.LinkedHashMap

/**
 * Bộ nhớ đệm LRU 350 câu giúp các câu thoại lặp lại hiển thị tức thì,
 * tiết kiệm CPU/pin trên Samsung Galaxy A13.
 */
class TranslationCache(private val maxEntries: Int = 350) {

    private val map = object : LinkedHashMap<String, String>(maxEntries + 16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun get(key: String): String? = map[key]

    @Synchronized
    fun put(key: String, value: String) {
        if (key.isNotBlank() && value.isNotBlank()) {
            map[key] = value
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size
}
