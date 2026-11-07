// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * The 64-bit hash that keys every compiled lookup table (hosts, tokens, domains, scriptlet names).
 * FNV-1a over the chars, then a final avalanche mix so sorted tables spread evenly. It must never
 * change without bumping the compiled formats ([CompiledList.FORMAT], [ScriptletTable.FORMAT]).
 *
 * With ~300k keys, a lookup of a key that isn't there matches one that is with a chance of
 * about 1 in 10^13.
 */
object Hash64 {
    private const val OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
    private const val PRIME = 0x100000001b3L

    fun of(s: CharSequence, start: Int = 0, end: Int = s.length): Long {
        var h = OFFSET
        for (i in start until end) {
            h = h xor s[i].code.toLong()
            h *= PRIME
        }
        // MurmurHash3's fmix64.
        h = h xor (h ushr 33)
        h *= -0xae502812aa7333L
        h = h xor (h ushr 33)
        h *= -0x3b314601e57a13adL
        return h xor (h ushr 33)
    }

    /** Hashes of [host] and each parent domain, longest first (a.b.example.com, b.example.com, ...). */
    fun suffixes(host: String): LongArray {
        if (host.isEmpty()) return LongArray(0)
        var count = 1
        for (c in host) if (c == '.') count++
        val out = LongArray(count)
        var start = 0
        var i = 0
        while (true) {
            out[i++] = of(host, start, host.length)
            val dot = host.indexOf('.', start)
            if (dot < 0) return out
            start = dot + 1
        }
    }
}
