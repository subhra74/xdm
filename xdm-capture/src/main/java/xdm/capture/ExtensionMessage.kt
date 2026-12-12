// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.capture

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * One captured request: what the desktop extension posts to `/download`, `/media` and the tab
 * messages, and what the Android browser builds from its own hooks.
 */
@Serializable
data class ExtensionMessage(
    val url: String? = null,
    val cookie: String? = null,
    val requestHeaders: MutableMap<String, List<String>>? = null,
    val responseHeaders: MutableMap<String, List<SafeStr>>? = null,
    val filename: String? = null,
    val file: String? = null,
    val method: String? = null,
    val userAgent: String? = null,
    val tabUrl: String? = null,
    val tabId: String? = null,
    val tabTitle: String? = null,
    val referer: String? = null,
    val fileSize: Long? = null,
    val mimeType: String? = null,
    val vid: Long? = null,
    /** webRequest's resource type for a captured `/media` request ("media", "xmlhttprequest", ...); null from older extensions. */
    val resourceType: String? = null,
    /** `/download`: the link the browser was redirected from to [url], when it was; null otherwise. */
    val sourceUrl: String? = null,
    /** `/download`: the cookies of [sourceUrl]'s host. */
    val sourceCookie: String? = null,
    /**
     * `/media`: the HLS playlist text the page's player received for [url], when the extension could
     * read it. Some CDNs sign a playlist link for a single request, so XDM's own fetch would only get
     * a 403. Null from older extensions and whenever the extension did not see the body.
     */
    val manifestBody: String? = null,
)

@Serializable
@JvmInline // Required for inline classes in JVM
value class SafeStr(@Serializable(with = IntAsStringSerializer::class) val value: String)

object IntAsStringSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("IntAsString", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: String) {
        encoder.encodeString(value)
    }

    override fun deserialize(decoder: Decoder): String {
        return when (val value = decoder.decodeSerializableValue(JsonElement.serializer())) {
            is JsonPrimitive -> value.content  // Handles both int and string input
            else -> throw SerializationException("Expected primitive for string value")
        }
    }
}

/**
 * `/track`: the subtitle tracks a page's player has, read from its `<track>` elements. It gives what
 * the requests alone do not: each track's label and language, and the text of a track the page
 * built itself (a `blob:` or `data:` source that XDM cannot fetch).
 */
@Serializable
data class PageTrackMessage(
    val tabId: String? = null,
    val tabUrl: String? = null,
    val tabTitle: String? = null,
    /** The frame the tracks are in (logged only: a track is never fetched from it). */
    val frameUrl: String? = null,
    val tracks: List<PageTrack> = emptyList(),
)

@Serializable
data class PageTrack(
    /** The track's source: an http(s) URL, a `blob:` URL, or `data:` with a hash in place of the data. */
    val url: String? = null,
    /** The player's name for it (`<track label>`), e.g. "English (Forced)". */
    val label: String? = null,
    /** `<track srclang>`: usually a language tag (`en`), sometimes a name (`english`). */
    val language: String? = null,
    /** `<track kind>`: `subtitles` or `captions`. */
    val kind: String? = null,
    /** The track's text as the player loaded it; absent when the player hasn't loaded it. */
    val body: String? = null,
)
