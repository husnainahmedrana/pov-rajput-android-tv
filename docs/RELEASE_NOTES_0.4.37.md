# Nabrio 0.4.37

**A new Info screen, links that seek, and dozens of fixes.**

## New

- **Info screen in the player.** Press Info for the source, how the video plays (player, video and audio decoder, hardware or software), video, audio, subtitles, the full file name, and live buffer and dropped frames.
- **Subtitle sync by line.** In Subtitle sync, press Down, pick the line you just heard and press OK as it is spoken. Fixes any offset in one press.
- **Hide links that can't seek** (Settings → Playback → Links & sorting), on by default. Hides links from servers that always send the whole file.

## Changed

- **Subtitle sync** now reaches up to 5 minutes either way.

## Fixed

- **Seeking in some MKV files** that could not seek at all, on direct links and Usenet.
- **Anime, Movies and Shows grids:** rows no longer disappear when moving past the first row.
- **Search:** Back now leaves the search box straight away.
- **Live TV and TV Guide:** long channel lists, hidden channels, retrying failed pages, the guide's clock and next programme.
- **Home:** Top 10 rows, row Retry, focus on duplicate cards and grid paging.
- **Episodes:** future-only seasons, the Play target and add-on resume points.
- **Player:** mpv speed and automatic tracks, resume with a shorter stream, Start over, subtitle sync and volume boost.
- **Sources:** one broken add-on or provider no longer hides the rest; AIOStreams and AltMount library paging.

**Thanks** to jamescordrey-ops (couchcommandercord on Discord) for finding and fixing dozens of bugs across Live TV, Home, the player and sources.
