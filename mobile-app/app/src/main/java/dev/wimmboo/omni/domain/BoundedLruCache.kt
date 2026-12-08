package dev.wimmboo.omni.domain

/**
 * Pure-Kotlin, thread-safe, size-bounded LRU cache usable in both Android runtime
 * and pure-JVM unit tests (no android.util.LruCache SDK dependency).
 */
class BoundedLruCache<K : Any, V : Any>(
    private val maxSize: Int,
    private val sizeOf: (K, V) -> Int = { _, _ -> 1 },
) {
    init {
        require(maxSize > 0) { "maxSize must be > 0" }
    }

    private val map = LinkedHashMap<K, V>(32, 0.75f, true)
    private var currentSize = 0

    fun get(key: K): V? = synchronized(this) { map[key] }

    fun put(key: K, value: V): V? = synchronized(this) {
        val entrySize = sizeOf(key, value).coerceAtLeast(1)
        val previous = map.put(key, value)
        if (previous != null) {
            currentSize -= sizeOf(key, previous).coerceAtLeast(1)
        }
        currentSize += entrySize
        trimToSize()
        previous
    }

    fun getOrPut(key: K, compute: () -> V): V {
        get(key)?.let { return it }
        val computed = compute()
        put(key, computed)
        return computed
    }

    fun clear() = synchronized(this) {
        map.clear()
        currentSize = 0
    }

    fun size(): Int = synchronized(this) { currentSize }

    private fun trimToSize() {
        val it = map.entries.iterator()
        while (currentSize > maxSize && it.hasNext()) {
            val eldest = it.next()
            currentSize -= sizeOf(eldest.key, eldest.value).coerceAtLeast(1)
            it.remove()
        }
        if (map.isEmpty()) currentSize = 0
    }
}
