// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * A filter list compiled into the APK. The build fetches [url] into `adblock/lists/<id>.txt`
 * (by hand, as a release step) and compiles it to `assets/adblock/<id>.xab`.
 */
class BuiltInList(
    val id: String,
    val title: String,
    val url: String,
    /** On until the user switches it off. */
    val defaultOn: Boolean,
) {
    /** uBO's and AdGuard's own lists may run `trusted-*` scriptlets; EasyList, HaGeZi and custom lists may not. */
    val trusted: Boolean get() = id.startsWith("ubo-") || id.startsWith("adguard-")
}

/** The lists XDM ships, in the order Filter lists shows them. */
object BuiltInLists {
    private const val HAGEZI = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock/"
    private const val EASYLIST = "https://easylist.to/easylist/"
    private const val UBO = "https://ublockorigin.github.io/uAssets/filters/"

    /** AdGuard's lists in their own syntax ("chromium" flavour), so AdGuard's scriptlets run. */
    private const val ADGUARD = "https://filters.adtidy.org/extension/chromium/filters/"

    val ALL: List<BuiltInList> = listOf(
        BuiltInList("hagezi-light", "HaGeZi Multi Light", HAGEZI + "light.txt", true),
        BuiltInList("hagezi-popupads", "HaGeZi Pop-Up Ads", HAGEZI + "popupads.txt", true),
        BuiltInList("easylist", "EasyList", EASYLIST + "easylist.txt", true),
        BuiltInList("easyprivacy", "EasyPrivacy", EASYLIST + "easyprivacy.txt", true),
        BuiltInList("ubo-filters", "uBlock filters", UBO + "filters.txt", true),
        BuiltInList("ubo-privacy", "uBlock filters – Privacy", UBO + "privacy.txt", true),
        BuiltInList("ubo-badware", "uBlock filters – Badware risks", UBO + "badware.txt", true),
        BuiltInList("ubo-unbreak", "uBlock filters – Unbreak", UBO + "unbreak.txt", true),
        BuiltInList("ubo-quick-fixes", "uBlock filters – Quick fixes", UBO + "quick-fixes.txt", true),
        BuiltInList("adguard-mobile", "AdGuard Mobile Ads", ADGUARD + "11_optimized.txt", true),
        // Already contains EasyList: an alternative to it rather than an addition.
        BuiltInList("adguard-base", "AdGuard Base", ADGUARD + "2_optimized.txt", false),
        BuiltInList("hagezi-pro-mini", "HaGeZi Multi Pro mini", HAGEZI + "pro.mini.txt", false),
        BuiltInList("hagezi-pro-plus-mini", "HaGeZi Multi Pro++ mini", HAGEZI + "pro.plus.mini.txt", false),
    )
}
