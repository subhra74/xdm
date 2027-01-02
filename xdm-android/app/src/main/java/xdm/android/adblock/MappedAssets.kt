// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.content.Context
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Maps an asset straight from the APK into memory: no copy and nothing on the Java heap; the
 * system pages it in as it is read and may drop it again under memory pressure. Only works for
 * assets stored uncompressed (`androidResources.noCompress` in the app's build file).
 */
internal object MappedAssets {
    fun map(context: Context, path: String): ByteBuffer {
        val fd = context.assets.openFd(path)
        // The stream owns the descriptor; the mapping stays valid after it is closed.
        return fd.createInputStream().use { it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.length) }
    }
}
