package com.jarvis.assistant

object Fuzzy {
    fun norm(s: String): String =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(
                    prev[j] + 1, cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
            prev = cur
        }
        return prev[b.length]
    }

    private fun ratio(a: String, b: String): Double {
        val m = maxOf(a.length, b.length)
        return if (m == 0) 1.0 else 1.0 - lev(a, b).toDouble() / m
    }

    /** 0..1 similarity between a spoken query and a candidate name. */
    fun score(query: String, target: String): Double {
        val q = norm(query)
        val t = norm(target)
        if (q.isEmpty() || t.isEmpty()) return 0.0
        if (q == t) return 1.0
        val qt = q.split(" ")
        val tt = t.split(" ")
        if (tt.containsAll(qt)) return 0.9
        if (qt.containsAll(tt)) return 0.85
        if (t.startsWith(q) || t.contains(q)) return 0.8
        val tokens = qt.map { w -> tt.maxOf { ratio(w, it) } }.average() * 0.9
        return maxOf(ratio(q, t), tokens)
    }
}
