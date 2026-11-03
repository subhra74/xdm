# Third-party ad-blocking data

The ad blocker's data files in this folder come from the projects below, unchanged, under their
own licences. Filter lists are refreshed on the device from the same sources; the snapshots here
are only used until the first update. How to refresh everything for a release:
`private-docs/docs/android-adblock-updates.md`.

| Files | Source | Licence | Snapshot |
|---|---|---|---|
| `hagezi-light.txt`, `hagezi-popupads.txt` | HaGeZi DNS Blocklists, https://github.com/hagezi/dns-blocklists | GPL-3.0 | 2 Nov 2026 |
| `ubo-quick-fixes.txt`, `ubo-scriptlets.txt` (scriptlet rules of uBlock filters) | uBlock Origin uAssets, https://github.com/uBlockOrigin/uAssets | GPL-3.0 | 2 Nov 2026 |
| `easylist-site-block.txt`, `easylist-site-hide.txt`, `easylist-adult-block.txt`, `easylist-adult-hide.txt` | EasyList, https://github.com/easylist/easylist | GPL-3.0 or CC BY-SA 3.0 | 3 Nov 2026 |
| `adguard-mobile.txt` | AdGuard Mobile Ads filter (optimized), https://github.com/AdguardTeam/AdguardFilters | GPL-3.0 | 2.0.73.17 |
| `scriptlets/ubo.json` | uBlock Origin scriptlets (`src/js/resources`), https://github.com/gorhill/uBlock, exported by `tools/export-ubo-scriptlets.mjs` | GPL-3.0 | commit 9859477ebc64 |
| `scriptlets/adguard.json` | AdGuard Scriptlets, corelibs build, https://github.com/AdguardTeam/Scriptlets | GPL-3.0 | 2.5.1 |
| `shims/*` except below | uBlock Origin web-accessible resources (`src/web_accessible_resources`), https://github.com/gorhill/uBlock | GPL-3.0 | 2 Nov 2026 |
| `shims/google-ima.js` | Mozilla webcompat shims, via uBlock Origin | MPL-2.0 | 2 Nov 2026 |
| `shims/google-ima-dai.js` | AdGuard Scriptlets redirects, via uBlock Origin | GPL-3.0 | 2 Nov 2026 |

Downloaded on demand, not bundled: HaGeZi Multi Pro mini and Pro++ mini (GPL-3.0), AdGuard Base
filter (GPL-3.0), StevenBlack hosts (MIT, https://github.com/StevenBlack/hosts), used only when
HaGeZi's lists go stale.
