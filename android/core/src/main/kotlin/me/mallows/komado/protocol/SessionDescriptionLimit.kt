package me.mallows.komado.protocol

object SessionDescriptionLimit {
    const val MAX_BYTES = 12_288

    // 複数の回線やアドレスを持つ端末では候補が多く、上限を超えると接続そのものが失敗する。
    // 優先度の低い候補から外して、上限内で最も有望な経路を残す。
    fun fit(sdp: String): String? {
        if (sdp.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) return sdp
        var lines = sdp.split("\r\n")
        val candidates = lines.filter { it.startsWith("a=candidate:") }.distinct()
            .sortedWith(compareBy<String>({ priority(it) ?: 0L }, { it }))
        for (candidate in candidates.dropLast(1)) {
            lines = lines.filter { it != candidate }
            val fitted = lines.joinToString("\r\n")
            if (fitted.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) return fitted
        }
        return null
    }

    private fun priority(line: String): Long? = line.split(' ').getOrNull(3)?.toLongOrNull()
}
