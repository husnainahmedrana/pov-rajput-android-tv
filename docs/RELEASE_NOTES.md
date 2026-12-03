# Nabrio 0.4.25

**Forced subtitles only, Spanish from Spain first, a Trakt Up Next row, and smarter Usenet searching.**

## New

- **Forced subtitles only.** A new choice in Settings → Subtitles → Language. Nabrio shows only the forced track (signs and foreign-language lines) that matches the audio you are listening to, and keeps subtitles off when there is none. It never falls back to full subtitles.
  - Works with tracks marked forced and tracks named so (Forced, Forzados, Forcés, Erzwungen, Forzati, Geforceerd, Forçadas, Signs). When a file marks the wrong track as forced, the track's name wins.
- **Up Next row on Home.** With Trakt connected, Home shows the next episode of each show you're watching, right under Continue Watching. Turn it off in Settings → Home.
- **Search Usenet in your audio language.** When your audio language isn't English, Nabrio also searches each indexer by the title in your language and the tag releases use for it (castellano, spanish, latino, german, french…). With a TMDB key connected it finds even more. Turn it off in Settings → Usenet. It costs extra API hits on every search.
  - Indexers that label each release's audio language now count: a "MULTi" release the indexer marks as Spanish shows and sorts as Spanish.
  - For other audio languages, Nabrio now reads up to 300 results per indexer instead of 100.
- **Usenet: real names for scrambled posts.** Releases posted with random file names are put in order using the release's own PAR2 index, so more of them play.
- **Usenet: small gaps no longer stop playback.** When a few pieces are missing from every news server, Nabrio fills them with a short glitch instead of failing, and tells you once. Turn it off in Settings → Usenet → Fill missing pieces.

## Changed

- **Spanish means Spain.** With audio set to Spanish, Castellano audio tracks and links come before Latino ones. Choose Spanish (Latin America) to keep Latino first.
- Searching for a title that isn't out yet asks first instead of showing a short message.

## Fixed

- Links with subtitles burned into the picture ("Spanish HC Subs") are no longer treated as Spanish audio.
- Forced only no longer appears in the audio language list.
- A wrong 7z password could produce data mistaken for a video stream; Nabrio now checks more carefully.
- Changing the playback speed no longer shows "This audio can't be played at a different speed" when the speed change worked.
- Phone: while a Usenet video gets ready, the format line ("RAR · 17 parts") no longer pushes the Back hint off the screen.
