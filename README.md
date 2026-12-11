# Nabrio for Android TV and phones

<img src="site/public/img/nabrio-icon.png" alt="Nabrio logo" width="96">

**Nabrio** (formerly **POV Rajput**, renamed in 0.4.0).

### By Rajput

[![Android APKs](https://github.com/husnainahmedrana/pov-rajput-android-tv/actions/workflows/apks.yml/badge.svg)](https://github.com/husnainahmedrana/pov-rajput-android-tv/actions/workflows/apks.yml)
[![Latest release](https://img.shields.io/github/v/release/husnainahmedrana/pov-rajput-android-tv?label=release)](https://github.com/husnainahmedrana/pov-rajput-android-tv/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
![Android TV 8.0+](https://img.shields.io/badge/Android%20TV-8.0%2B-3DDC84)

**A free, open-source streaming app for Android TV and phones: your debrid services, Usenet, Stremio add-ons, IPTV and Live TV, and torrents straight from peers, with a cinematic *Flix* interface, WeTrakr, Trakt or Simkl tracking and a player built for the remote.** Kodi is not required.

![Flix home: a living backdrop, rotating feature and Top 10 shelves](docs/screenshots/tv-home.jpg)

**[⬇ Download the latest APK](https://github.com/husnainahmedrana/pov-rajput-android-tv/releases/latest)** · <img src="docs/downloader.png" alt="Downloader" width="16" height="16" align="top"> Downloader codes: **TV `9523728`** · **Phone `9284921`** · **[Website](https://nabrio.rajput.cc)** · **[Discord](https://discord.gg/dr7PauYM3y)** · [Setup guide](docs/OFFCLOUD.md) · [Release notes](docs/RELEASE_NOTES.md) · [Build and release](docs/BUILD_AND_RELEASE.md)

This is **Rajput's Android TV edition**, forked from [MM-482/pov-android-tv](https://github.com/MM-482/pov-android-tv). The original Android TV port was created by **Mark Mateo**, based on the original POV Kodi add-on by **[kodifitzwell](https://github.com/kodifitzwell/repo)**. Their work, attribution and GPL-3.0 license are preserved.

## Highlights

- **Flix interface** — a living backdrop that follows whatever you focus, title logos, a feature that rotates through the Top 10 every five seconds, numbered Top 10 shelves and a menu that stays hidden until you need it.
- **Smooth on modest TV hardware** — shelves draw only what is on screen, artwork is sized to its card and decoded off the UI thread, and the backdrop is a single pre-shaded image. Measured on an onn 4K box, janky frames fell from 55% to under 10%.
- **Live TV and IPTV** — add an M3U playlist or Xtream login: channels with their logos, a scrolling **TV Guide** (what's on now and next), channel up and down while you watch, favourite channels and categories, and your provider's films and shows as a library and as links.
- **P2P streaming (preview)** — torrents play straight from other peers when no debrid service has them, sorted by live seeder counts, with peers and speed in the player. Off by default; turn it on in Settings → Sources → P2P streaming.
- **Two player engines** — Media3 or mpv, audio passthrough, Dolby Vision on more TVs, or hand any link to your own external player with progress kept.
- **"You're watching" when you pause** — the picture dims and shows the title's logo, the episode, synopsis and cast. With your free MDBList key, ratings show with the IMDb, TMDB, Trakt, Letterboxd and Rotten Tomatoes logos.
- **AI search** — describe what you want to watch in your own words ("the movie where they steal dreams"), with your own Gemini, Claude, ChatGPT or OpenAI-compatible key.
- **More rows on Home** — Up Next, MDBList lists, your add-ons' catalogs and IPTV films and shows, all in the order you choose.
- **Cast from the phone** — cast from the phone app, with a remote for seeking, subtitles and audio.
- **TMDB, Queued Up or Cinemeta catalogs** — Top 10 shelves follow a daily trending chart (TMDB Trending Today with your own free TMDB key, Queued Up's global trending without one), with Latest Releases from Queued Up, *Now Playing in Cinemas* (in your chosen country) and Popular rows. Movies and Shows double as **Discover**: sort by Popular, Top rated or Newest and filter by genre.
- **Your own catalog add-ons and Home order** — add Stremio catalog add-ons such as AIOMetadata as Home rows, and reorder or hide every row after Top 10 in Settings → Home rows. *See all* pages through a row's whole catalog.
- **Play that just works** — Play searches every enabled source provider, checks your debrid caches in parallel and starts the best playable link, resuming where you left off. Continue Watching resumes instantly from the last link (kept 24 hours).
- **A player built for the remote** — one-second precision seeking that accelerates the longer you hold, an *Ends at* clock, a Stremio-style loading splash, a **Streams** panel to switch links mid-movie, one Audio & Subtitles menu with volume boost, playback speed (one press steps 1× → 1.25× → 1.5× → 1.75× → 2×, hold OK for 0.5×–2×; pitch kept) and FFmpeg software decoding for Dolby and DTS audio.
- **Seven languages** — English, Español, Français, Deutsch, Italiano, Português and Nederlands for every menu, setting and message (Settings → Home & appearance → Language, or your device language).
- **Usenet, built in** — stream straight from your own news provider: RAR sets, 7z archives, archives inside archives and whole season packs, with automatic fallback to the next link, a stats page for your providers and indexers, and NZBHydra2-style search order: indexers with the same priority are searched together, the next priority only when the links so far fall short, backups only when nothing was found, with daily search and grab limits for free tiers.
- **Torznab: your own Jackett and Prowlarr** — add Jackett, your Prowlarr's torrent indexers or any Torznab address (such as a Comet or StremThru instance); their torrents join the link list, play through your debrid services and show the Jackett, Prowlarr, Comet or StremThru logo.
- **Sensible defaults** — bold subtitles on a transparent background, 3% above the bottom, English subtitles and audio.
- **Your library as posters** — Offcloud, TorBox and Premiumize downloads appear as artwork cards matched from their filenames.
- **Voice search** — speak a title; the words appear as you talk and results open when you stop.
- **Private by design** — every key and token is entered on your device and stored with Android Keystore encryption. Nothing personal is bundled in the source or APK; the only built-in values are the app's public WeTrakr, Trakt and Simkl Client IDs.

## Screenshots

Captured on an onn 4K box and an Android phone. Every link, file and watch progress here is a made-up example, and so are the TV Guide listings; the catalogs, artwork, cast and channel names are real.

| Links with every service's logo | Player badges |
| --- | --- |
| ![Link list with service and add-on logos, quality, size and bitrate badges](docs/screenshots/tv-links.jpg) | ![Player controls with 4K, size, WEB-DL, HEVC, Dolby Vision and HDR10+ badges](docs/screenshots/tv-player.jpg) |

| Dolby Vision and HDR10+ | Atmos, TrueHD and 7.1 |
| --- | --- |
| ![Player badges for HEVC, Dolby Vision and HDR10+](docs/screenshots/tv-player-hdr.jpg) | ![Player badges for Atmos, TrueHD and 7.1](docs/screenshots/tv-player-audio.jpg) |

| Live TV | TV Guide |
| --- | --- |
| ![Live TV channels as cards with what's on now](docs/screenshots/tv-live.jpg) | ![TV Guide with channel logos and what's on](docs/screenshots/tv-live-guide.jpg) |

| Continue Watching | Movie details with cast |
| --- | --- |
| ![Home with Continue Watching cards](docs/screenshots/tv-home-continue.jpg) | ![Movie details with cast](docs/screenshots/tv-details-movie.jpg) |

| Show details and episodes | Search |
| --- | --- |
| ![Show details with episodes](docs/screenshots/tv-details-show.jpg) | ![Search results](docs/screenshots/tv-search.jpg) |

| "You're watching" when you pause | Settings |
| --- | --- |
| ![You're watching screen over a paused video, with the cast](docs/screenshots/tv-pause.jpg) | ![Settings with section tabs](docs/screenshots/tv-settings.jpg) |

### On a phone

| Home | Links | Movie details | Show details | Search | Live TV |
| --- | --- | --- | --- | --- | --- |
| ![Phone home with Continue Watching](docs/screenshots/phone-home-continue.jpg) | ![Phone link list with logos and badges](docs/screenshots/phone-links.jpg) | ![Phone movie details with cast](docs/screenshots/phone-details-movie.jpg) | ![Phone show details with cast](docs/screenshots/phone-details-show.jpg) | ![Phone search results](docs/screenshots/phone-search.jpg) | ![Phone Live TV channels](docs/screenshots/phone-live.jpg) |

![Phone player in landscape with logos and badges](docs/screenshots/phone-player.jpg)

![Phone "You're watching" screen when paused](docs/screenshots/phone-pause.jpg)

![Animated Nabrio launch splash](docs/screenshots/splash.jpg)

## Getting started

1. Download the APK for your device from [Releases](https://github.com/husnainahmedrana/pov-rajput-android-tv/releases/latest) and sideload it (Android 8.0 or later). The launcher name is **Nabrio**.
   - <img src="docs/downloader.png" alt="Downloader" width="20" height="20" align="top"> **Downloader codes** (in the free [Downloader](https://www.aftvnews.com/downloader/) app by AFTVnews): **TV `9523728`** · **Phone `9284921`**
   - **Android TV / Google TV:** `Nabrio-TV.apk` (package `dev.pov.tv.rajput`). `POV-Rajput-TV.apk` and `POV-Rajput-release.apk` are the same file under its older names.
   - **Phones:** `Nabrio-Mobile.apk` (package `dev.pov.rajput.mobile`; `POV-Rajput-Mobile.apk` is the same file), a separate app with a portrait layout, bottom navigation and a touch player.
2. **Settings → Sources → Debrid services**: connect **Offcloud**, **TorBox** (sign in with a code or paste an API key), **Real-Debrid**, **AllDebrid**, **Premiumize**, **Debrid-Link** or **Torrin** with your own API keys. Real-Debrid, AllDebrid and Debrid-Link have no up-front cache check, so the app tries the first links when you play (3 on Real-Debrid, 7 on the others) and plays the first cached one. Each service has an **On/Off** switch (off keeps the key) and ▲ ▼ to set which plays first; with Real-Debrid above TorBox or Offcloud, a link they have cached gets one try on Real-Debrid first.
3. **Settings → Sources → Source providers**: add your preferred HTTPS Stremio-compatible add-ons, each with a name you choose, and switch each on or off. Without a debrid service, add-ons that return direct links still work.
   *Optional* — **Settings → Sources → Easynews**: sign in with your Easynews username and password to add Usenet results to the link list (experimental; it uses the Easynews members website). Pick a **Download server** (Amsterdam, Virginia or Los Angeles) if another one is faster for you. Easynews caps each download connection, so videos stream over **8 parallel connections** by default; change it under **Connections** (1–16).
   *Optional, experimental* — **Settings → Sources → Usenet**: add your own **news provider** (28 presets such as Newshosting, Easynews and Tweaknews, or any server with its port and SSL on or off) and your own **indexers** (23 Newznab presets, any Newznab address, or your own NZBHydra2 / Prowlarr). Their links show in the list with a **USENET** badge and stream straight from your provider: plain videos, RAR sets, split `.001` parts and **7z archives** (password-protected ones too, when the NZB carries the password); an indexer download is spent only when you play. A **backup** provider fills in articles the main one is missing. **Usenet Fallback** searches your indexers only when nothing else was found.
   *Optional* — **Settings → Sources → IPTV**: add an **M3U playlist** link (with a TV guide link if it has none) or an **Xtream** login. Its channels appear under **Live TV** in the menu, and its films and shows join your links and library.
   *Optional, preview* — **Settings → Sources → P2P streaming**: play torrents straight from other peers when no debrid service has them. Other peers can see your IP address while you watch.
   *Optional* — **Settings → Sources → Torznab**: add **Jackett** (its address and API key: all its indexers are searched together), **Prowlarr** (address and API key: each switched-on torrent indexer is added) or any **Torznab address**. Their torrents show in the link list and play through your debrid services, so connect one first. Indexers have priorities and backups like Usenet's, and **Results per indexer** keeps the best-seeded links. Pasting a Torznab address into Source providers moves it here.
4. *Optional* — **Settings → Home & appearance → TMDB**: paste your free TMDB API key or read-access token from [themoviedb.org](https://www.themoviedb.org/settings/api), then pick a **Cinema country**.
5. *Optional* — **Settings → Tracking**: choose **WeTrakr** or **Simkl**, press **Account**, then scan the QR code (or visit the address shown) and enter the code. No Client ID or setup needed.

No API key, token or account is included in the app. Every value you enter stays encrypted on your device.

## Using the app

### Home and navigation

- The menu is hidden. Press **Left** from the first item of a row (or **Back**) to open it; it stops at its first and last entries.
- From any menu page, **Back** returns to Home with the menu open; **Back** again asks to leave the app.
- **Hold Back for one second** anywhere — even during playback — to open **Settings**.
- Returning to Home from the menu is instant: the page you left is kept for 15 minutes unless something that affects it changes.
- Rows end at **See all**, which opens a four-column grid of the shelf.

### Playing

| Where you start | What happens |
| --- | --- |
| **Continue Watching** on Home | Resumes instantly from the last link, when it is less than 24 hours old |
| **Play** anywhere else (details, feature, any shelf) | Searches fresh links, plays the first playable one and resumes your saved position |
| **Streams** beside Play (details pages) | The full link list to pick by hand; never auto-plays, even with Auto-play on |
| Hold OK on a poster, episode or Continue Watching card | **Play**, **Streams**, **More Info** / **Open Media**, **Mark as watched**, **Remove from Continue Watching** |

Show and anime pages list episodes as a sideways row of wide cards: the header (episode title, synopsis) and the Play and Streams buttons follow the focused episode, and one press Down from the buttons lands on your next episode with the season tabs in view.

Each link shows its badges (quality, size, ≈bitrate, cached or direct, HDR, codec, language), the release name and the name you gave its source. **Hide uncached links** (Settings → Playback) keeps only links that play at once.

With **Auto-play first result** on (Settings → Playback), Play starts the best cached or direct link in your sort order; the list stays open behind it so another link is one Back away. Sources above your TV's decoder limit (for example 8K on a 4K TV) are labelled, moved last and never auto-played.

### Player

- **Skip buttons** — during an intro, recap or end credits a glowing **Skip Intro** / **Skip Recap** / **Skip Credits** button appears above the title row; press OK (or Up from the controls, then OK) to skip it. Once an episode's credits start it becomes **Next Episode**, which plays the following episode. Turn on **Auto-play next episode** (Settings → Playback) for a 10-second countdown that starts it by itself. Times come from [TheIntroDB](https://theintrodb.org) and [SkipDB](https://skipdb.tv) and, for anime, [AniSkip](https://aniskip.com).
- **Seeking** — tap Left/Right for one second. Hold to keep going: one-second steps for the first 10 seconds, then 5 s, 10 s, 20 s and at most 30 s steps. A small card above the seek bar shows the target time and offset, with a thumbnail of the scene from [Seekr](https://seekr.tv) when you've added your free Seekr key (Settings → Playback); the video jumps as soon as you release (to the nearest keyframe, so loaded video plays at once) and the preview stays a moment.
- **Ends at** — the local finish time sits in the top-right corner with the controls.
- **Loading and buffering** — the title's logo pulses over its blurred artwork, like Stremio.
- **Streams** opens the title's other links over the video; pick one and it continues from the same spot without leaving the player. After a failure, **Browse sources** opens the same panel.
- **Back** first shows the controls, then leaves: to the mini player, or stopping the video (progress saved) when **Mini player** is off in Settings → Playback. **Stop** ends playback and returns.
- **Audio, Subtitles and Boost** — choose tracks, subtitle style, size and position, and boost quiet audio.

### Search and voice

Open **Search** from the menu, type with the on-screen keyboard (Enter searches straight away), or choose **Voice search**. Voice search listens inside the app with the TV's speech service, shows your words as you speak and searches when you stop. Android asks for microphone access the first time.

### Library

**Library** shows your Offcloud, TorBox and Premiumize downloads as poster cards, with artwork matched conservatively from each filename. Artwork matches never become tracking identities without your confirmation.

## Cached playback and debrid

All connected debrid services are checked together, with cache lookups batched and run in parallel. A source cached on both uses your **Debrid priority** order; a source cached only on the other service plays through it automatically. Cached failures never silently start an uncached download, and uncached sources always ask before adding a cloud download.

Source cards show quality, provider-reported size and release badges (DV, HDR, WEB-DL, REMUX, codecs). **Source sorting** orders by quality and then size; unknown values appear last.

Offcloud cached sources resolve directly without adding a dashboard entry. TorBox resolves direct links and removes newly created cached entries before playback.

## WeTrakr, Trakt or Simkl

Choose your main tracking service in **Settings → Tracking**. Press Connect, scan the QR code or approve the code at **wetrakr.com/activate**, **auth.trakt.tv/activate** or **simkl.com/pin**, and it supplies Home's Continue Watching (shown instantly from your last visit, then refreshed), watchlists, liked lists and Up Next (Simkl has no list API yet, so its personal and liked lists aren't shown). **Use WeTrakr/Simkl** (off keeps you signed in), **Scrobbling** and **Liked lists on Home** are switches in Settings. Sign in to the other services too and they also receive your plays and watched marks (**Send watch history to …**), and their liked lists can show on Home. Tokens are stored with Android Keystore encryption; library reads are cached and server retry limits are respected. API references: [api.wetrakr.com](https://api.wetrakr.com/), [Trakt API](https://developer.trakt.tv/), [api.simkl.org](https://api.simkl.org/).

## Nabrio account and backup

**Settings → Account** (also offered once on first start): create a free account with your email and a password, and your setup is backed up whenever you leave the app: debrid services, stream and catalog add-ons, TMDB / Easynews / Seekr / Wyzie keys, WeTrakr and Simkl logins, Home rows, preferences and local watch progress. Sign in on any TV or phone and it all comes back. On a TV, **Use phone** shows a QR code so you can type on your phone instead.

- Debrid keys, add-ons and logins are encrypted **on your device** with your password before they are sent. The server cannot open them, and neither can the developer.
- Save the **recovery key** shown when you sign up. If you forget your password, reset it with a code sent to your email: with the recovery key everything comes back; without it your settings come back and you link your debrid services and add-ons again.
- **Several devices on one account:** when another TV or phone saved newer settings, the app offers to **Load** them (it restarts) or **Keep this device's**. A device never overwrites a newer backup from another one without asking.
- The server is open source in [`server/backup`](server/backup), with how it works and how to run your own copy. Point the app at your own server in **Settings → Account → Backup server**.

## Feedback

Found a bug or have an idea? Use **[bug.rajput.cc](https://bug.rajput.cc)** or **[feature.rajput.cc](https://feature.rajput.cc)**, also in the app under **Settings → About**. For help, chat and release news, join the **[Nabrio Discord](https://discord.gg/dr7PauYM3y)**. No account is needed and your email is optional (only for a reply). A bug report opened from the app fills in the app version, device and Android version, shown on the form so you can change or clear it.

## Updates

**Settings → Updates → Check for updates** downloads published stable releases from this repository, verifying the checksum, package, version and signing certificate. Accounts and settings are kept. **Check on startup** is a switch and defaults to off.

## Privacy

- API keys (Offcloud, TorBox, TMDB), your Easynews login (sent only to easynews.com), WeTrakr tokens and source-provider addresses are entered on your device and encrypted with Android Keystore. The app ships Nabrio's public WeTrakr, Trakt and Simkl Client IDs (no client secrets); requests made with your sign-in count against your own WeTrakr or Simkl quota.
- With a Nabrio account, backups go to backup.rajput.cc (or your own server). Credentials are end-to-end encrypted; settings and local watch progress are encrypted with a key the server holds, and your email is kept to send codes. See [server/backup](server/backup).
- Nothing personal is included in the repository or release APKs.
- The microphone is used only while the voice-search screen is open.

See [PRIVACY.md](docs/PRIVACY.md).

## Building and releases

Pushes to `main`, pull requests and manual runs build APKs after unit tests and Android lint. Tags such as `v0.2.14-rajput` publish the **signed release APK**, checksums, update metadata, license and release notes automatically. Signing uses private GitHub Actions secrets; the key is never committed. Developers can install a debug build beside the release with `-PpovAppIdSuffix=.preview`. See [build and release instructions](docs/BUILD_AND_RELEASE.md).

## Source and acknowledgments

**Thank you to Mark Mateo for creating and sharing the standalone Android TV application that makes this fork possible.** His work provides this edition's core TV foundation, remote navigation, catalog and anime browsing, Media3 playback and the original TorBox and Trakt integrations. Rajput's edition builds on that foundation; it does not claim authorship of the original Android TV application.

- **Rajput** — this edition: the Flix interface, performance work, Offcloud, WeTrakr and TMDB integrations, playback and subtitle improvements, branding and release automation.
- **Mark Mateo / MM-482** — original standalone Android TV application. [Upstream source](https://github.com/MM-482/pov-android-tv); fork base [`c5a64e9`](https://github.com/MM-482/pov-android-tv/commit/c5a64e92232fa90889507114721e736c37450f2d), with upstream history retained.
- **kodifitzwell** — original POV Kodi add-on and POV visual identity. [Original project](https://github.com/kodifitzwell/repo).
- **[WeTrakr](https://wetrakr.com/) and [alberdev](https://www.reddit.com/user/alberdev/), its developer** — tracking service, API, official logo and developer access that made this integration possible.
- **[TMDB](https://www.themoviedb.org/)** — this product uses the TMDB API but is not endorsed or certified by TMDB.
- **[Trakt](https://trakt.tv/)** — Nabrio uses Trakt but is not endorsed or certified by Trakt.
- **[Queued Up](https://queued-up.app/)** — the free community Stremio catalog add-on behind the Latest Releases rows, and the Top 10 and Newest lists without a TMDB key.
- **[TheIntroDB](https://theintrodb.org)**, **[SkipDB](https://skipdb.tv)** and **[AniSkip](https://aniskip.com)** — community intro, recap and credits timestamps behind the skip buttons (anime matched through Kitsu's MyAnimeList mappings). SkipDB data is available under the [ODbL 1.0](https://opendatacommons.org/licenses/odbl/1-0/).
- **[Seekr](https://seekr.tv)** — ready-made seek preview thumbnails, with your own free key from [seekr.tv/join](https://seekr.tv/join). If it works well for you, consider [supporting Seekr](https://buymeacoffee.com/seekrtvdev).
- **[OpenSubtitles](https://www.opensubtitles.org/)** — subtitles found online when a video has none in your language (via its free Stremio add-on), plus **[Wyzie Subs](https://sub.wyzie.io/)** with your own key.
- **[FFmpeg](https://ffmpeg.org/)** and **[Jellyfin](https://github.com/jellyfin/jellyfin-androidx-media)** — software audio decoding through Jellyfin's prebuilt Media3 FFmpeg decoder.
- **[mpv](https://mpv.io/)** and **[Abdallah Mehiz](https://github.com/abdallahmehiz/mpv-android)** — the second player engine, through his mpv Android library.
- **[Jackett](https://github.com/Jackett/Jackett)** and **[Prowlarr](https://prowlarr.com/)** — the self-hosted indexer managers behind the Torznab sources; their logos mark their links.
- **Cinemeta**, **Kitsu**, **Android Open Source Project / AndroidX Media3** and **JetBrains / Kotlin**.

This project is not endorsed by Offcloud, TorBox, Easynews, WeTrakr, Simkl, TMDB, Trakt, Kodi or the upstream authors. Product names and artwork remain with their respective owners. See the in-app open-source notices and the [original project documentation](docs/UPSTREAM_README.md).

## License

GNU General Public License version 3. See [LICENSE](LICENSE). Source accompanies each release through this repository and GitHub's source archives. Original notices and credits are retained.
