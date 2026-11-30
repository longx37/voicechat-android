package local.voicechat.android.speech

/** Called under the engine lock. Bound cached stages and close evicted weights before a new load. */
internal class StageSessionCache<T : AutoCloseable>(private val capacity: Int = 3) {
    init { require(capacity > 0) }
    private val sessions = LinkedHashMap<String, T>(capacity, .75f, true)
    fun get(name: String, load: () -> T): T {
        sessions[name]?.let { return it }
        if (sessions.size == capacity) {
            val entry = sessions.entries.iterator().next()
            sessions.remove(entry.key)
            entry.value.close()
        }
        val loaded = load()
        sessions[name] = loaded
        return loaded
    }
    fun clear() {
        val previous = sessions.values.toList()
        sessions.clear()
        previous.forEach { it.close() }
    }
}
