# StreamAhead TV

A fork of [Wholphin](https://github.com/damontecres/Wholphin) with UK streaming service pages and an episode picker backed by StreamAhead. It installs beside Wholphin under its own name and app ID (`uk.streamahead.tv`).

Based on Wholphin's `main` branch at `0c2b871a` (20 December 2026), which targets Jellyfin 12.

## What is different

| Change | Where |
| --- | --- |
| **Services** in the side menu, listing the main UK services | `ui/providers/ServicesPage.kt`, `services/streamahead/UkServices.kt` |
| A page for each service: popular, new series, highly rated, crime, drama, comedy, documentaries | `ui/providers/ProviderPage.kt`, `ProviderRow.kt` |
| **Get episode 1** and **Start from…** on a show's request page | `ui/detail/discover/StartEpisodeDialog.kt`, `services/streamahead/` |
| Streaming availability and age ratings use the UK, not the US | `DiscoverFilter.kt`, `FilterOptionCache.kt` |
| "View more" keeps the filter it was opened with | `DiscoverRequestGrid.kt` |
| Built-in updater turned off, because it would offer the original app | `app/build.gradle.kts` |

For a show already in the library, open it and choose **Discover** (magnifying glass) to reach **Start from…**.

## Building

The `StreamAhead TV build` workflow builds the app on every push to `streamahead-uk`. Download the APKs from the workflow run.

Set these under **Settings > Secrets and variables > Actions**:

| Name | Type | Needed for |
| --- | --- | --- |
| `STREAMAHEAD_URL` | Variable | The episode buttons, for example `http://media-host:8794`. Without it they stay hidden |
| `EXTENSIONS_USERNAME`, `EXTENSIONS_PASSWORD` | Secrets | MPV and the extra audio and video decoders. Use your GitHub user name and a classic token with only `read:packages`. Without them, choosing MPV fails |
| `SIGNING_KEY`, `KEY_ALIAS`, `KEY_PASSWORD`, `KEY_STORE_PASSWORD` | Secrets | A release build that can be updated in place. `SIGNING_KEY` is the keystore file in base64 |

A debug build is signed with a throwaway key on each run, so a new one will not install over the last. Use it for the first test, then add your own key:

```bash
keytool -genkeypair -v -keystore streamahead.jks -alias streamahead -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 streamahead.jks
```

Keep a backup of the keystore. If it is lost, every TV needs a fresh install.

To build locally: `./gradlew assembleDefaultDebug -PstreamAheadUrl=http://media-host:8794`

## The StreamAhead endpoint

The app needs one endpoint, which StreamAhead does not have yet.

```
POST /api/v1/series/{tmdbId}/start
Authorization: MediaBrowser Client="…", Device="…", DeviceId="…", Version="…", Token="…"
Content-Type: application/json

{"season": 3, "episode": 4}
```

| Response | Meaning |
| --- | --- |
| Any 2xx, normally `202` | Accepted. The app shows "Getting S03E04" |
| `401` | Jellyfin does not recognise the token |
| `404` | The show or episode is unknown |
| `409` | Refused, for example excluded or children's content |

For errors, return `{"message": "…"}`. The app shows that text on the TV.

StreamAhead should:

1. Send the same `Authorization` header to Jellyfin's `GET /Users/Me`. Reject the call if that fails. The reply says which person asked.
2. Find the show's TVDB ID, and refuse children's or excluded shows.
3. Add the show to the general Sonarr instance if it is missing, with nothing monitored.
4. Save the season and episode as that person's starting point.
5. Want the chosen episode. If it is not the first episode of the show, want the next one too. Do not fetch anything earlier.
6. Return the same result if the call is repeated.

The token gives access to the user's Jellyfin account and is sent over plain HTTP on a local address. Never log it, and use HTTPS if the traffic leaves your network.

## Updating from upstream

```bash
git fetch upstream --tags
git merge v1.2.0   # or a later release tag
```

Expect conflicts only in the upstream files listed above, plus `NavDrawer.kt`, `NavDrawerService.kt`, `Destination.kt`, `DestinationContent.kt`, `DiscoverSeriesDetails.kt` and `ExpandableDiscoverButtons.kt`.

The first commit fixes a bug in the original app and can be offered to the project unchanged.

## License

GPL version 2, the same as Wholphin. Anyone you give the app to is entitled to this source.
