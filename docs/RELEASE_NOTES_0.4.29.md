# Nabrio 0.4.29

**Private tracker links from Jackett and Prowlarr, with their cached status.**

## New

- **Private tracker links.** Torrents from private trackers now show up, marked cached when your debrid already has them. An uncached one can be added to TorBox, or to Debrid-Link if you don't use TorBox. Turn it off in the Torznab settings under "Private tracker links".
- **Prowlarr sync.** Indexers you add or remove in Prowlarr are picked up automatically, or straight away with "Refresh from Prowlarr".
- **Where a link came from.** Links through Jackett, Prowlarr and NZBHydra2 name the tracker or indexer behind them, with its logo.

## Fixed

- **Season packs from Jackett and Prowlarr.** They're found even when other trackers have the episode, they show up even when a tracker files them outside TV, and their size counts per episode for your auto-play limit.
- **Slow trackers.** Links from trackers that take a few seconds to answer are no longer left out.
- **Logos.** Cleaner NZBHydra2 and altHUB logos.
