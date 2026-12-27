<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/media/logo-dark.svg">
    <img src=".github/media/logo-light.svg" alt="Aduster" width="72" height="72">
  </picture>
</p>

<h1 align="center">Aduster</h1>

<p align="center">
  Free ad and tracker blocker for Android.<br>
  DNS filtering for every app, plus in-page filtering for Chromium browsers.<br>
  Runs on your phone: no root, no account, no Aduster server.
</p>

<p align="center">
  <a href="https://github.com/TheWrathRF/aduster/releases/latest"><strong>Download APK</strong></a>
  &nbsp;&nbsp;|&nbsp;&nbsp;
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22app.aduster%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FTheWrathRF%2Faduster%22%2C%22author%22%3A%22TheWrathRF%22%2C%22name%22%3A%22Aduster%22%7D">Obtainium</a>
  &nbsp;&nbsp;|&nbsp;&nbsp;
  <a href="https://github.com/TheWrathRF/aduster/releases">All releases</a>
</p>

<p align="center">
  <a href="https://github.com/TheWrathRF/aduster/actions/workflows/ci.yml">
    <img src="https://github.com/TheWrathRF/aduster/actions/workflows/ci.yml/badge.svg" alt="CI status">
  </a>
</p>

<p align="center"><sub>Android 13 or later, 64-bit ARM</sub></p>

<br>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/media/page-dark.png">
    <img src=".github/media/page-light.png" alt="techradar.com loaded twice on the same phone. Left, with DNS filtering only: an anti-adblock wall covers the page asking to allow ads. Right, with Aduster page filtering on: the wall and ad slots are gone and the articles load cleanly." width="620">
  </picture>
</p>

<p align="center">
  Anti-adblock walls: DNS filtering alone triggers a wall asking to allow ads. Aduster bypasses it and removes the ad strips.
</p>

<br>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/media/slots-dark.png">
    <img src=".github/media/slots-light.png" alt="The same page loaded twice on one phone. Left, with DNS filtering only: a cookie consent window covers the article and a leftover empty ad strip, outlined in red, sits at the bottom. Right, with Aduster page filtering on: the consent prompt and empty ad box are gone." width="620">
  </picture>
</p>

<p align="center">
  Cookie notices and empty ad boxes: DNS filtering blocks the ad servers, but leaves consent popups and empty ad strips (outlined in red). Aduster hides both before the page paints.
</p>

## What it does

| Layer | What Aduster handles |
|---|---|
| Every app (DNS) | Blocks ad and tracker domains with `0.0.0.0` / `::`, catches CNAME-cloaked trackers, supports plain DNS, DoH and DoT, stops apps from bypassing the filter with their own DNS, and offers an IPv4-only answer mode. |
| Chromium browsers (Pages) | Filters subresources with AdGuard and uBlock Origin lists, bypasses anti-adblock walls, dismisses cookie banners, and hides empty ad boxes before first paint. Learned fixes are remembered per site and back off automatically if a fix misbehaves. Also covers Custom Tabs opened inside other apps. |
| Never decrypted | Government domains, the banking, payment, sign-in and CAPTCHA sites on the built-in and AdGuard exclusion lists, any site you add, local network addresses, Firefox, and every app that is not a supported browser. DNS filtering still covers the names they look up, except in apps you exclude. Sites with bad certificates show the browser's own warning. |

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/media/home-dark.png">
    <img src=".github/media/home-light.png" alt="Aduster Home screen showing Protected status, the animated robot mascot, daily blocked request count, 7-day chart, and shortcuts to Filter lists, DNS server, and Excluded apps." width="300">
  </picture>
</p>

## How it compares

| | Every app | Cleans up web pages |
|---|---|---|
| Aduster | Yes | In Chromium browsers |
| DNS blockers | Yes | No |
| Browser blockers | No | In one browser |

DNS blockers include apps such as RethinkDNS and personalDNSfilter, or Android's Private DNS setting. Browser blockers include uBlock Origin in Firefox and Brave's built-in blocking. You can test Aduster on your own phone with [adblock.turtlecute.org](https://adblock.turtlecute.org/).

## Install

1. Download the APK from the [latest release](https://github.com/TheWrathRF/aduster/releases/latest) and install it (allow installs from your browser or file manager if asked; choose Install anyway if Play Protect warns about an app outside the Play Store).
2. Open Aduster, tap Turn on, and accept Android's local VPN prompt.
3. For browser page filtering, open Settings › Page filtering and follow its three steps: save the certificate, install it in Android Settings, and enable page filtering.

Two Android settings can get in the way: set Private DNS to Automatic or Off, and leave Block connections without VPN off for Aduster (its tunnel carries DNS only). Home warns if either is on. To start on boot, enable Always-on VPN for Aduster in Android Settings › VPN. Aduster has no built-in updater; use Obtainium (linked above) to track releases.

<details>
<summary>Verify the download</summary>

Compare the APK's SHA-256 hash against the `.sha256` file on the release page:

```sh
sha256sum aduster-X.Y.Z.apk                  # Linux
shasum -a 256 aduster-X.Y.Z.apk              # macOS
certutil -hashfile aduster-X.Y.Z.apk SHA256  # Windows
```

</details>

<details>
<summary>Uninstall</summary>

Uninstall the app normally. If you enabled page filtering, remove its certificate in Android Settings › User credentials › Aduster › Remove (its private key was inside the app and is already gone).

</details>

## Privacy and architecture

- Android's VPN carries DNS lookups only. While page filtering is off, all other traffic goes straight to the network.
- While page filtering is on, Android also offers a proxy that runs on the phone (`127.0.0.1`) to every app you have not excluded. Aduster decrypts connections only from supported browsers that trust its certificate, and relays those of other apps without decrypting them.
- Sites on the never-decrypt lists stay encrypted in the browser too. Other sites you open there are decrypted and filtered on the phone, including sign-in pages that no list names. You can add any site under Settings › Page filtering › Never decrypted.
- Every upstream certificate is verified against the Chrome Root Store and Certificate Transparency logs. Aduster generates its page-filtering certificate on your device, and the private key never leaves the app.
- There is no Aduster server. Beyond the sites you visit, the phone contacts only your chosen DNS server and the filter-list hosts.
- This repository holds the Android app (Kotlin, Jetpack Compose), DNS engine, rule matcher, and native bridge (Rust in `core/crates/`). The page-filtering engine is private Rust code included in release APKs; `core/crates/proxy` here is an API stub, so building this repo alone produces a complete DNS blocker.
- Source is published for inspection under [`LICENSE`](LICENSE) (all rights reserved; release APKs are free to use). Third-party lists and libraries keep their own licences in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and Settings › About › Open-source licences.

## Lightweight and optimized

Aduster is built to stay out of the way of your battery, memory, and network speed:

- Native Rust core compiled for 64-bit ARM with runtime LSE atomics (`+outline-atomics`) and 16 KB memory-page alignment.
- DNS filter lists are compiled once on the phone into a binary hash table and memory-mapped straight into the engine, avoiding startup parsing and keeping background memory low.
- Only DNS lookups enter Android's local VPN interface. While page filtering is off, all other traffic goes straight to the network.
- Browser pages are rewritten in bounded streaming slices with per-response CSP nonces so empty ad boxes are hidden before first paint without buffering full pages in memory.
- Encrypted DNS (DoH and DoT) races a fresh socket after 1 second of silence on a dead connection instead of stalling for a 5-second timeout, closes idle connections after 30 seconds, and closes sockets cleanly while the screen is off.
- Zero wakelocks and zero periodic wake-up timers while idle; filter lists update in one daily system job.

Measured on one test phone in October 2026 loading eight web pages without and with Aduster; results vary by device and active lists.

| Metric | Without Aduster | With Aduster |
|---|---|---|
| Browser CPU time loading pages | 128.8 s | 53.6 s |
| Browser CPU time in the background | 4.9 s | 0.9 s |

With protection always on, Aduster accounted for 0.36% of battery use and 0.2 s of CPU time per five idle minutes.

## FAQ

<details>
<summary><strong>Why does page filtering need a certificate?</strong></summary>
<br>
Cleaning ads, anti-adblock walls, and cookie banners inside an HTTPS page requires reading the page locally, which a browser allows only for a certificate you explicitly trust. The certificate is generated on your phone during setup, its private key never leaves the app, and it is used only for browsers. Without it, Aduster still filters every app by DNS.
</details>

<details>
<summary><strong>What if a site breaks?</strong></summary>
<br>
Open <strong>Filters › Custom › Fix a site</strong> to see what Aduster did and allow the site or add it to Never decrypt. You can also share a page from your browser to Aduster to pause filtering on that site for 15 minutes, tap a row in the Log to allow it, or pause protection from Home.
</details>

<details>
<summary><strong>Why isn't Aduster on the Play Store?</strong></summary>
<br>
Google Play's policies prohibit apps that block ads in other apps. Official signed APKs are published here on GitHub Releases (and can be tracked automatically with Obtainium), signed with the same release key so updates install cleanly over earlier versions without losing your settings.
</details>

<details>
<summary><strong>Will it affect my banking or payment apps?</strong></summary>
<br>
Banking and payment apps are never decrypted; they only get DNS filtering, like every other app. An app you want completely untouched can be added under <strong>Settings › Excluded apps</strong>. In the browser, government domains and the banking, payment, and sign-in sites on the exclusion lists are never decrypted. The lists cannot name every site, so if yours is missing, add it under <strong>Settings › Page filtering › Never decrypted</strong>.
</details>

<details>
<summary><strong>Does it drain battery or slow down downloads?</strong></summary>
<br>
Android's local VPN carries DNS lookups only, so while page filtering is off, file downloads, video streams, and games go straight to the network. While it is on, browsers and apps that follow the phone's proxy setting connect through Aduster on the phone, which filters pages in supported browsers and relays everything else without decrypting it. Common video and app-download servers are set to skip the proxy. Aduster holds no wakelocks or periodic wake-up timers while idle, and measured 0.36% of battery use with protection always on.
</details>

<details>
<summary><strong>Which browsers support page filtering?</strong></summary>
<br>
Page filtering targets Chromium browsers (including Custom Tabs opened inside other apps) and is verified in Google's browser and Brave. Other Chromium browsers (Edge, Samsung Internet, Opera, Vivaldi) are expected to work and automatically fall back to DNS filtering if they do not trust the certificate. Firefox receives DNS filtering only by design.
</details>

<details>
<summary><strong>Can I use Aduster alongside another VPN?</strong></summary>
<br>
No. Android allows only one active VPN app at a time, so Aduster's local DNS VPN cannot run simultaneously with another VPN.
</details>

<details>
<summary><strong>Does it work on IPv6 networks?</strong></summary>
<br>
Dual-stack IPv6 networks are tested and supported. IPv6-only networks (NAT64 and 464XLAT) are implemented and unit-tested, though not yet verified on a live carrier network. If your network has broken IPv6, you can enable <strong>IPv4-only answers</strong> in Settings › DNS server › Advanced DNS settings.
</details>

<details>
<summary><strong>Technical notes and edge cases</strong></summary>
<br>
<ul>
  <li>DNS answers larger than the payload size a client advertised are forwarded intact rather than truncated, and TCP retries of such lookups are reset. Ordinary lookups stay well below this threshold.</li>
  <li>Over plain HTTP (not HTTPS), a public page can still embed a local network device such as a router admin page in a frame; Aduster cannot reliably distinguish that frame from a clicked link without breaking legitimate local links.</li>
</ul>
</details>

## Build the public part

<details>
<summary><strong>Requirements and commands</strong></summary>
<br>
Builds the app and DNS engine without the private page-filtering engine. Requires JDK 17, Android SDK (`ANDROID_HOME` or `local.properties`) with platform 37 and NDK `30.0.16248370`, `rustup` (toolchain pinned in `core/rust-toolchain.toml`), and `cargo-ndk`:

```sh
cargo install cargo-ndk
git clone https://github.com/TheWrathRF/aduster.git
cd aduster
(cd core && rustup toolchain install)
./gradlew :app:assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk` (installs as Aduster DEV, beside a release). Checks:

```sh
(cd core && cargo test --workspace && cargo clippy --workspace --all-targets -- -D warnings)
./gradlew :app:testDebugUnitTest :app:lintDebug
```

</details>

## Contact

Email arda@aduster.site. For security reports, see [`SECURITY.md`](SECURITY.md).

Copyright 2026 Arda Başal. All rights reserved.
