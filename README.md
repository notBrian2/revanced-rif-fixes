# revanced-rif-fixes

A small [ReVanced](https://revanced.app) patch bundle for **rif is fun 5.6.22**, the last release of the
discontinued Reddit client: both the free app (`com.andrewshu.android.reddit`) and **rif is fun golden platinum**
(`com.andrewshu.android.redditdonation`). The same bundle and link work for both.

It fixes things that broke after rif was abandoned and that the other rif patches don't cover. Use it
**alongside** the official ReVanced bundle's **Spoof client** patch and
[MojiRS's rif patches](https://github.com/MojiRS/revanced-rif-patches).

## Patches

| Patch | What it fixes |
|-------|---------------|
| **Fix Reddit galleries** | Galleries fail to open: since Oct 2026 Reddit answers rif's `/api/info` requests with "Blocked". rif now loads the post from `/comments` instead. |
| **Fix load more comments** | "Load more comments" spins forever: Reddit blocked `/api/morechildren` too. rif now loads the missing comments from `/comments`. Deep in very large threads Reddit only returns 500 comments per request, so the last few top-level ones may not load; rif then says so instead of spinning. |
| **Fix Redgifs** | Redgifs videos fail to load: Redgifs disabled rif's login, and rif pins `api.redgifs.com` to certificates that have since been replaced. rif now uses Redgifs' anonymous token, and skips the outdated pin for that host only (normal certificate checks still apply). Deleted videos show "This Redgifs video was removed" instead of opening the browser. |
| **Fix imgur album thumbnails** | Thumbnails for imgur albums: rif fetched them through its own server, which is gone. rif now asks imgur directly, with the key rif already sends. |
| **Fix imgur title links** | Album links with the title in them (`imgur.com/a/some-title-AbC123`) fail to load. rif now uses only the album id. |
| **Block ads in browser** | Not a fix, an extra: blocks ads, trackers and ad pop-ups in rif's built-in browser and removes the gaps they leave, with uBlock Origin's filter lists and scripts. On by default; turn it off with **Block ads** in the browser's ⋮ menu. It isn't uBlock Origin itself: a few kinds of rules can't work in an app's browser, and the lists only update with a new version of this bundle. |

Only version 5.6.22 is supported (free or golden platinum). For the free app, MojiRS's bundle also has a
**Disable ads** patch.

## Use with ReVanced Manager

You need your own copy of rif is fun 5.6.22 (free or golden platinum). This project doesn't provide APKs.

1. Open ReVanced Manager, go to **Patches**, tap the **pencil icon** (bottom right), then **Add patches** →
   **Enter URL**, and paste:

   ```
   https://raw.githubusercontent.com/notBrian2/revanced-rif-fixes/main/bundles/stable.json
   ```

   It always points at the newest release, so Manager keeps the bundle up to date. (Manager needs this JSON
   link; a link to the `.rvp` itself doesn't work. You can also download `patches.rvp` from
   [Releases](../../releases) and add it as a local file.)
2. Do the same for [MojiRS's rif patches](https://github.com/MojiRS/revanced-rif-patches):

   ```
   https://raw.githubusercontent.com/MojiRS/revanced-rif-patches/main/bundles/stable.json
   ```

   The official ReVanced patches (for **Spoof client**) come with Manager already.
3. Patch your **original, unpatched** rif 5.6.22 APK, free or golden platinum (pick it from storage, not an
   already-patched install), selecting **Spoof client**, the patches you want from MojiRS's bundle, and the
   patches from this one.
4. Install. If your current rif was patched by the same Manager, it updates in place and keeps your login.

If a patch reports that it couldn't find what it expected, the input APK isn't an untouched rif is fun 5.6.22. Every patch checks the code it changes and stops instead of patching the wrong place.

## Building from source

Requires JDK 17, the Android SDK, and a GitHub token with `read:packages` scope (ReVanced publishes its
Gradle plugin and patcher to GitHub Packages). Either put credentials in `~/.gradle/gradle.properties`:

```properties
gpr.user=<github-username>
gpr.key=<token>
githubPackagesUsername=<github-username>
githubPackagesPassword=<token>
```

or pass them as environment variables (`GITHUB_ACTOR`, `GITHUB_TOKEN`,
`ORG_GRADLE_PROJECT_githubPackagesUsername`, `ORG_GRADLE_PROJECT_githubPackagesPassword`). Then:

```bash
./gradlew buildAndroid
# output: patches/build/libs/patches-<version>.rvp
```

`buildAndroid` is required: plain `./gradlew build` makes a bundle the desktop CLI can load but ReVanced
Manager can't.

After publishing a release (asset named `patches.rvp`), run `python scripts/update_bundle_json.py` and commit
the updated `bundles/*.json`, which the Manager link above points at.

To refresh the ad lists before a release, run `node scripts/update_filter_lists.mjs <folder>` (needs Node.js 22+, `git`
and `curl`)
and commit the updated `AdblockLists.java`, `AdblockPageRules.java`, `AdblockPageScript.java` and
`AdblockResources.java`. The folder keeps the downloads; use an empty one for fresh lists. The script that runs in web
pages is `scripts/adblock-page.js`; run the generator after changing it too.

To see what the ad blocker does, run `adb shell setprop log.tag.rifadblock DEBUG` and restart rif: it logs every
decision (`adb logcat -s rifadblock`) and its pages show up in `chrome://inspect`.

Notes:
- The patch code lives in `app.revanced.patches.riffixes` and the extension in `extensions/riffixes`, so
  nothing clashes with other rif bundles loaded beside it.
- The Java extension (`extensions/riffixes`) holds the logic. The Kotlin patches only hook it into rif.
- rif is R8-obfuscated, and the free and golden platinum builds are obfuscated separately: same code, different
  names. The names each patch needs are in `RIF_BUILDS` (`patches/src/main/kotlin/app/revanced/patches/riffixes/shared/Rif.kt`),
  and the patches work out which app they're patching from its code.

## Disclaimer

Not affiliated with or endorsed by Andrew Shu, rif is fun, Reddit, imgur, Redgifs or ReVanced. This
repository contains no APKs and no code from rif: only original patch code, plus the uBlock Origin code and filter
lists credited below. You are responsible for using your
own legally obtained copy of the app and for following the terms of the services it connects to. Use at your
own risk.

## Filter lists and uBlock Origin code

**Block ads in browser** includes rules from uBlock Origin's default lists:
[uBlock filters](https://github.com/uBlockOrigin/uAssets) (GPLv3),
[EasyList and EasyPrivacy](https://easylist.to/) (GPLv3 / CC BY-SA 3.0) and the
[URLhaus filter](https://gitlab.com/malware-filter/urlhaus-filter) (CC0 / MIT).

It also includes code from [uBlock Origin](https://github.com/gorhill/uBlock) 1.78.2 by Raymond Hill and contributors
(GPLv3): its scriptlets, its engine for procedural rules and its harmless stand-ins for ad scripts, in the generated
`AdblockPageScript.java` and `AdblockResources.java`. The code that matches requests is this project's own.

Not affiliated with any of them.

## License

GNU General Public License v3.0, see [LICENSE](LICENSE).
