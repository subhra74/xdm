# Third-party ad-blocking data

The ad blocker's data in this folder comes from the projects below, under their own licences.
The filter lists and scriptlet libraries are compiled when the app is built (`<id>.xab`,
`scriptlets.xsl`) from the snapshots in the source tree (`xdm-android/adblock/lists`,
`xdm-android/adblock/scriptlets`); the rules and code themselves are unchanged. How to refresh
everything for a release: `private-docs/docs/android-adblock-updates.md`.

| Compiled file(s) | Source | Licence | Snapshot |
|---|---|---|---|
| `hagezi-light`, `hagezi-popupads`, `hagezi-pro-mini`, `hagezi-pro-plus-mini` | HaGeZi DNS Blocklists, https://github.com/hagezi/dns-blocklists | GPL-3.0 | 16 Dec 2026 |
| `easylist`, `easyprivacy` | EasyList, https://easylist.to | GPL-3.0 or CC BY-SA 3.0 | 16 Dec 2026 |
| `ubo-filters`, `ubo-privacy`, `ubo-badware`, `ubo-unbreak`, `ubo-quick-fixes` | uBlock Origin uAssets, https://github.com/uBlockOrigin/uAssets | GPL-3.0 | 16 Dec 2026 |
| `adguard-mobile`, `adguard-base` | AdGuard Filters (chromium, optimized), https://github.com/AdguardTeam/AdguardFilters | GPL-3.0 | 16 Dec 2026 |
| `scriptlets.xsl` (uBO part) | uBlock Origin scriptlets (`src/js/resources`), https://github.com/gorhill/uBlock, exported by `tools/export-ubo-scriptlets.mjs` | GPL-3.0 | 1.77.4 (commit 107ff911f2c0) |
| `scriptlets.xsl` (AdGuard part) | AdGuard Scriptlets, corelibs build, https://github.com/AdguardTeam/Scriptlets | GPL-3.0 | 3.0.1 |
| `shims/*` except below | uBlock Origin web-accessible resources (`src/web_accessible_resources`), https://github.com/gorhill/uBlock | GPL-3.0 | uBO 1.77.4, 16 Dec 2026 |
| `shims/google-ima.js` | Mozilla webcompat shims, via uBlock Origin | MPL-2.0 | uBO 1.77.4, 16 Dec 2026 |
| `shims/google-ima-dai.js` | AdGuard Scriptlets redirects, via uBlock Origin | GPL-3.0 | uBO 1.77.4, 16 Dec 2026 |
