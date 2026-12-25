# SpeedCam v2: technical architecture

Status: **draft for review**. Nothing in this document is built yet.
Date: 2026-12-16.

The day-2 bug (a "Wrong limit" correction stops working on the next road piece) is fixed separately in
`speedlimit/CorrectionCarrier.kt`. See [Appendix A](#appendix-a-day-2-bug-fix).

## 1. Where we are today

```
Laptop                                   Phone (one process)
------                                   -------------------
vietnam-latest.osm.pbf                   MainActivity (Compose) ──reads──► TrackingState (StateFlow)
   │ tools/build_speedlimits.py                                               ▲ writes
   ▼                                                                          │
speedlimits.db ──(copied by hand)──►  files/speedlimits.db ◄── SpeedLimitProvider ◄─ TrackingService
                                       speedcam.db (Room: user cameras) ◄── CameraRepository ◄┘
                                       SharedPreferences: settings + limit corrections
```

Constraints that shape every decision below:

- **No network while driving.** Every lookup on the GPS path reads local files. Downloads happen in the background and are never on the GPS path.
- **The phone cannot build the data.** Building it needs the full OSM extract and osmium, so it must run on a server. The phone only downloads finished files.
- **One file for all of Vietnam is too big to update often.** The current Nha Trang-only file is 0.9 MB for 7,329 roads. A countrywide file is roughly 100× that.
- **Driver safety.** All new UI must work with one tap or by voice, with large targets, and must never need typing while moving.

## 2. Feature summary

| # | Feature | Main parts | Needs a server |
|---|---------|------------|----------------|
| F1 | Delete a camera | Undo after add, "My cameras" screen, hide a map camera | No |
| F2 | Vietnamese / English UI | String resources, per-app language, auto-detect | No |
| F3 | Auto update (on connect + ~1 AM) | WorkManager workers | Yes (static files) |
| F4 | Manual update per province | "Map data" screen | Yes |
| F5 | Update only the most-used provinces | Usage tracking + ranking | No (phone side) |
| F6 | Voice commands | SpeechRecognizer + command parser (+ optional AI) | Only for the AI option |

Suggested order: **F1 → F2 → server pipeline → F5 + F4 → F3 → F6**. F1 and F2 are small and fix daily pain. F3 depends on F4/F5 being in place.

---

## 3. F1: Deleting cameras

### 3.1 User flows

1. **Undo right after adding (the most common mistake).** After "+ ADD CAMERA HERE", show a large snackbar for 8 s: `Camera saved · UNDO`. Tapping UNDO deletes the row. This covers accidental taps without any extra screen.
2. **Delete the camera being announced.** When the alert is for a camera the user saved, the alert banner shows a `Remove` button. When the alert is for a camera from the map file, the button says `Hide`. Show it only when speed is under 10 km/h, or confirm by voice ("xóa camera").
3. **"My cameras" screen.** A list of saved cameras sorted by distance from the current position, showing date added, distance and province. Swipe to delete, with undo. Also a "Hidden map cameras" tab to restore hidden ones.

### 3.2 Data model (Room, version 1 → 2)

```kotlin
@Entity(tableName = "cameras")
data class Camera(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val lat: Double,
    val lon: Double,
    val createdAt: Long = System.currentTimeMillis(),
    val heading: Double? = null,      // NEW: travel direction when added, for one-way alerts later
    val region: String? = null,       // NEW: province code, for the list and for sync
)

/** A camera from the map file the user said is not there. Keyed by OSM id, so it survives data updates. */
@Entity(tableName = "hidden_cameras")
data class HiddenCamera(@PrimaryKey val osmId: Long, val hiddenAt: Long)
```

- Migration 1→2: `ALTER TABLE cameras ADD COLUMN heading REAL`, `... ADD COLUMN region TEXT`, `CREATE TABLE hidden_cameras(...)`. Turn on `exportSchema = true` so future migrations can be tested.
- Delete is a hard delete. The undo keeps the deleted `Camera` in memory and re-inserts it with the same id.
- `TrackingService` filters out `hidden_cameras` when it merges cameras from the file and from Room. It already merges them at `TrackingService.handleLocation`.

### 3.3 Code changes

| File | Change |
|------|--------|
| `data/Camera.kt` | new columns, `HiddenCamera`, `CameraDao.delete/observeAll/hide/unhide` |
| `data/AppDb.kt` | version 2 + `MIGRATION_1_2` |
| `data/CameraRepository.kt` | `addCameraAt` returns the new id (needed for undo), `delete(id)`, `restore(camera)` |
| `ui/CamerasScreen.kt` (new) | list + swipe to delete |
| `MainActivity.kt` | snackbar with undo, a `Remove`/`Hide` action on the alert banner, simple navigation (Main / Cameras / Map data / Settings) |

---

## 4. F2: Vietnamese and English

### 4.1 Approach

- Move every on-screen string into `res/values/strings.xml` (English) and `res/values-vi/strings.xml` (Vietnamese). The UI currently has about 30 hard-coded strings.
- Use Android **per-app language**: `AppCompatDelegate.setApplicationLocales()`, plus `res/xml/locales_config.xml`. On Android 13+, the app also appears under system Settings → App languages. This requires `androidx.appcompat`, and `MainActivity` must extend `AppCompatActivity`.
- Spoken phrases (`voice/Phrases`) follow the **same** setting. Today they are chosen by "is the Vietnamese TTS voice installed". They will be chosen by the language setting, with English as the fallback only when the Vietnamese voice is missing, and the UI will show a one-time hint that links to the TTS settings.

### 4.2 Setting: `Language = Auto | Tiếng Việt | English`

`Auto` resolves in this order:
1. The phone's language is Vietnamese → Vietnamese.
2. Otherwise, use the first GPS fix: **inside Vietnam → Vietnamese**, outside → English. The "inside Vietnam" check is offline. It is a point-in-polygon test against a simplified Vietnam border (about 300 points, under 10 KB) bundled as an asset. No network and no reverse-geocoding API.
3. With no fix yet → the phone's language.

The resolved language changes at most once per app start, so the screen never flips while you drive.

```kotlin
enum class LanguagePref { AUTO, VI, EN }
class LanguageResolver(private val border: Polygon) {
    fun resolve(pref: LanguagePref, systemLocale: Locale, fix: LatLon?): Locale
}
```

---

## 5. Map data on a server (needed by F3, F4, F5)

### 5.1 Why a server, and why a static one

The phone needs fresh per-province files. A tool must build them from OSM. The cheapest reliable setup is a **scheduled job that writes static files to a CDN**. It needs no database server and no API code to maintain.

```
 Geofabrik (updated daily)         Build job (GitHub Actions cron, 22:00 VN time)        Static hosting (Cloudflare R2 / S3 + CDN)
 vietnam-latest.osm.pbf  ───────►  1. download .pbf                             ───────►  /v1/manifest.json
                                   2. osmium extract per province polygon                /v1/regions/<code>-<version>.db.gz
                                   3. build_speedlimits.py → <code>.db (same schema)      /v1/index/tiles-<version>.db.gz
                                   4. tile→province index
                                   5. gzip, sha256, write manifest last
```

- **Provinces.** Vietnam has 34 provincial-level units since the July 2025 merger. Province borders come from OSM `boundary=administrative, admin_level=4`. If OSM still has the old 63 provinces, the job unions them with a fixed lookup table, `tools/province_merge_2025.csv`.
- **Same schema as today.** Each `<code>.db` has `roads`, `road_tiles`, `cameras` and `meta` (plus `region` and `version` in `meta`). `SpeedLimitProvider`'s queries do not change.
- **Border roads.** Roads within 40 m of a province border go in both files, like the existing `MARGIN_M` tile rule, so the limit never drops out at a border.
- **Versions.** The version is the date of the OSM data (`2026-12-15`). A province is uploaded again only if its file's sha256 changed. Most nights, most provinces will not change.
- **The manifest is written last**, so the phone never sees a manifest that points to files not yet uploaded.

```json
{
  "schema": 1,
  "generated_at": "2026-12-15T15:10:00Z",
  "tile_index": { "url": "index/tiles-2026-12-15.db.gz", "sha256": "…", "bytes": 412000 },
  "regions": [
    { "code": "khanh-hoa", "name_vi": "Khánh Hòa", "name_en": "Khanh Hoa",
      "version": "2026-12-15", "url": "regions/khanh-hoa-2026-12-15.db.gz",
      "sha256": "…", "bytes": 3120000, "roads": 48211, "cameras": 37,
      "bbox": [11.4, 108.6, 12.9, 109.5] }
  ]
}
```

### 5.2 Camera data caveat

OSM has very few speed cameras in Vietnam. The current Nha Trang file has **15**. Updating will keep speed limits fresh, but it will not by itself give good camera coverage. Later options, in order of effort:
1. Merge a curated CSV of known fixed cameras (traffic police publish locations of some fixed cameras) into the build job.
2. Opt-in upload of cameras users add, with a server that accepts a camera only after N independent reports. This is the first point where a real API and database are needed (FastAPI + PostGIS, already listed in the README's next steps).

---

## 6. F5 + F4: Regions on the phone

### 6.1 Storage layout

```
files/
  regions/
    index.db                 tile → region code (whole country, about 0.5 MB)
    khanh-hoa.db             one SQLite file per downloaded province
    lam-dong.db
    .staging/                downloads in progress (*.part), never read by the GPS path
  speedcam.db                Room: cameras, hidden_cameras, regions, region_usage
```

`speedlimits.db` from v1 is still read if present, as a fallback "region", so current testers keep working.

### 6.2 Room tables

```kotlin
@Entity(tableName = "regions")
data class RegionEntity(
    @PrimaryKey val code: String,
    val nameVi: String, val nameEn: String,
    val installedVersion: String?,   // null = not downloaded
    val availableVersion: String?,   // from the last manifest check
    val bytes: Long,
    val pinned: Boolean = false,     // user said "always keep this updated"
    val autoUpdate: Boolean = true,  // user can switch it off per province
    val lastCheckedAt: Long?, val lastUpdatedAt: Long?,
)

@Entity(tableName = "region_usage")
data class RegionUsage(
    @PrimaryKey val code: String,
    val score: Double,               // decayed km driven, see 6.3
    val totalKm: Double,
    val lastVisitedAt: Long,
    val visits: Int,                 // number of separate trips that entered it
)
```

### 6.3 Ranking: which provinces are "mine"

`TrackingService` already knows the tile of every fix. Through `index.db` it also knows the province. It adds driven distance to an in-memory counter and writes the counter to `region_usage` once a minute, plus once when tracking stops. That keeps disk writes off the per-fix path.

**Score = kilometres driven, decaying with a 30-day half-life.**

```
on write:  score = score * 0.5^((now - lastVisitedAt) / 30 days) + kmSinceLastWrite
```

Why distance and not "number of times seen": driving 2 km through a province on a highway should not count as much as commuting there every day. The decay lets a holiday trip drop out within a couple of months.

Tiers, from these rules (you asked for 10 and 5):

| Tier | Which | What the app does |
|------|-------|-------------------|
| **Auto-update** | pinned provinces, then the highest scores, **up to 5** | Updated by the worker (F3) |
| **Kept** | ranks 6-10 | Kept on the phone, updated only when you tap Update |
| **Other downloaded** | everything else | Never touched until you ask: not updated, not deleted |

Pinned provinces always count in the top 5. Pinning a 6th unpins nothing: the 5 slots fill with pinned provinces first. If more than 5 are pinned, all pinned ones are updated, and the UI warns about data use.

**First run / unknown province.** On entering a province with no file, the app shows the banner `No speed-limit data for Lâm Đồng · Download (3.1 MB)`. It never downloads on mobile data without asking, unless the setting "Allow mobile data" is on.

```kotlin
object RegionRanking {               // pure, unit-tested
    fun decayed(u: RegionUsage, now: Long, halfLifeDays: Double = 30.0): Double
    fun autoUpdateSet(regions: List<RegionEntity>, usage: List<RegionUsage>, now: Long, limit: Int = 5): Set<String>
    fun keptSet(…, limit: Int = 10): Set<String>
}
```

### 6.4 Reading regions while driving

`SpeedLimitProvider` becomes `RegionStore`, with the same public API (`roadAt`, `camerasNear`, `hasData`):

```kotlin
class RegionStore(context: Context, private val catalog: RegionCatalog) {
    fun roadAt(lat: Double, lon: Double, bearing: Double?): Road?
    fun camerasNear(lat: Double, lon: Double, radiusM: Double): List<SpeedCamera>
    val missingRegion: StateFlow<String?>   // drives the "No data for X · Download" banner
}
```

- tile → region code via `index.db`. The answer is cached the same way the current tile cache works.
- Open SQLite files are kept in a small LRU (maximum 2 files, for driving along a border).
- **Hot swap.** An update writes `.staging/x.db.part`, checks it, then does an atomic `rename()` over `regions/x.db` and increments `RegionCatalog.version`. `RegionStore` notices the new version at the next tile change, closes the old handle and opens the new file. On Linux an open file stays valid after it is replaced, so a swap during a drive is safe.

### 6.5 Limit corrections must survive updates

Corrections are stored by OSM way id (`road_<id>_f`). When OSM splits or merges a way, the id can change, and the correction would be silently lost. To prevent that, move corrections from SharedPreferences to Room and store their geometry too:

```kotlin
@Entity(tableName = "limit_corrections")
data class LimitCorrection(
    @PrimaryKey val roadKey: String,
    val kmh: Int,                    // 0 = no sign
    val lat: Double, val lon: Double, val heading: Double,   // midpoint of the piece + direction
    val mapKmhAtTime: Int?,          // what the map said; if a later map agrees with kmh, drop it
    val createdAt: Long,
)
```

After a region update, a job re-matches each correction to the nearest road piece at its `lat/lon/heading` using the existing `RoadLimits.match()`, and rewrites its key. If the new map already shows the corrected value, the correction is deleted: the map has been fixed.

### 6.6 "Map data" screen (F4)

```
 Map data                                   [Check for updates]
 ─────────────────────────────────────────────────────────────
 ★ Khánh Hòa       15 Dec · 3.1 MB · auto      [Update] [⋮]
 ★ Lâm Đồng         9 Dec · 4.4 MB · auto  ⟳ new 15 Dec
   TP. Hồ Chí Minh  1 Dec · 9.8 MB · kept      [Update] [⋮]
   …
 ─────────────────────────────────────────────────────────────
 Other provinces                                  [Download…]
 ⋮ menu: Pin / Unpin · Auto-update on/off · Delete
 Settings: Update only on Wi-Fi [on] · Night update [on]
```

The screen reads `regions` + `region_usage` as a Flow, so progress and new versions show live. Every button enqueues the same `RegionUpdateWorker` with an explicit list of codes.

---

## 7. F3: Background updates

### 7.1 When

**Assumption:** "whenever connecting" means *when the phone connects to the internet, preferably Wi-Fi*. If you meant something else (for example, connecting to the car's Bluetooth), say so: it changes the trigger, not the rest.

| Trigger | How | Why this way |
|---------|-----|--------------|
| **Nightly ~1 AM** | `PeriodicWorkRequest` every 24 h with a flex window of 01:00-03:00, constraints: Wi-Fi (`UNMETERED`), battery not low, `requiresDeviceIdle` off | WorkManager cannot promise an exact minute. An exact alarm needs the `SCHEDULE_EXACT_ALARM` permission, which Play only allows for alarm and calendar apps. Being 1-2 hours late is fine for map data. |
| **On connecting** | On app start and when tracking stops, enqueue a unique `OneTimeWorkRequest` (policy `KEEP`) with a `CONNECTED`/`UNMETERED` constraint. WorkManager starts it as soon as the network appears. | Since Android 7, apps cannot listen for `CONNECTIVITY_ACTION` in the manifest. A network constraint is the supported replacement. |
| **Manual (F4)** | Expedited `OneTimeWorkRequest` with the chosen codes, any network if the user allows it | The user is waiting for it |

A throttle stops the on-connect trigger from checking more than once every 6 h. Checking means fetching `manifest.json` (a few KB, with `If-None-Match`/ETag), so most checks cost almost nothing.

### 7.2 Worker pipeline

```mermaid
sequenceDiagram
    participant WM as WorkManager
    participant W as RegionUpdateWorker
    participant CDN
    participant DB as Room (regions, usage)
    participant FS as files/regions
    participant RS as RegionStore (driving)

    WM->>W: start (nightly / on-connect / manual)
    W->>CDN: GET manifest.json (If-None-Match)
    CDN-->>W: 304 or new manifest
    W->>DB: save availableVersion for all regions
    W->>DB: targets = manual list OR RegionRanking.autoUpdateSet()
    loop each target with installedVersion != availableVersion
        W->>CDN: GET region .db.gz (resumable, Range)
        W->>FS: .staging/x.db.part → gunzip → sha256 check
        W->>FS: open read-only, PRAGMA quick_check, meta.region == x
        W->>FS: atomic rename → regions/x.db
        W->>DB: installedVersion = new, lastUpdatedAt = now
        W->>DB: re-match limit corrections in x
        W-->>RS: RegionCatalog.version++
    end
```

Rules:
- **Idempotent.** Every step can be re-run. A crash leaves at most a `.part` file, which is deleted on the next start. The file is renamed only after it has passed every check.
- **Never compete with a drive.** If `TrackingState.tracking` is true and the network is metered, the worker returns `Result.retry()`. On Wi-Fi it may continue, because the swap is safe (see 6.4).
- **Storage guard.** Skip a download, and show a notice, if free space would drop under 200 MB.
- **Untouched means untouched.** The worker only updates codes in the target set. It never deletes a file on its own.
- Notification: silent progress while downloading. Nothing at night unless an update fails 3 nights in a row.

### 7.3 New dependencies

`androidx.work:work-runtime-ktx`, `androidx.appcompat`, an HTTP client (`HttpURLConnection` is enough; OkHttp is optional), and `kotlinx-serialization-json` for the manifest.

---

## 8. F6: Voice commands

### 8.1 Recommendation: no AI for the core commands

The commands a driver needs are a small, fixed set. Android's built-in speech recognizer turns speech into text, and a simple rule-based matcher handles Vietnamese and English reliably. This is offline, instant and free. An LLM only adds something for open-ended requests, so it is an **optional later layer**, not the base.

| Option | Offline | Latency | Cost | Accuracy for our commands | Verdict |
|--------|---------|---------|------|---------------------------|---------|
| **A. Android `SpeechRecognizer` + rule matcher** | Yes, on Android 13+ with the `vi-VN` on-device pack (`createOnDeviceSpeechRecognizer`) | < 1 s | Free | High (small fixed vocabulary) | **Build this** |
| B. Vosk (open-source, on-device, grammar-limited) | Yes | < 1 s | Free, +50 MB model | High with a grammar | Fallback for phones without on-device Vietnamese |
| C. LLM (Claude Haiku 5.5 through your backend, tool use) | No | 1-2 s | Per request | Best for free-form requests | Optional phase 2, only when A cannot match |
| D. On-device LLM (Gemini Nano / AICore) | Yes | ~1 s | Free | Good | Only on a few flagship phones; skip for now |

### 8.2 How to start listening (the hard part in a car)

Always-on listening with a wake word costs battery and needs a licensed engine (Picovoice Porcupine for a custom "Ê SpeedCam"). Start with options that need no hotword:
1. **Steering-wheel / headset media button.** Use `MediaSessionCompat` with `onMediaButtonEvent`. A long-press of play/pause starts listening. This is the safest, because your hands stay on the wheel.
2. **Tap anywhere on the speed number** (a whole-screen target).
3. Later: a wake word with Porcupine, only while tracking and only when the phone is charging.

The app plays a short "ding" when it starts listening. Listening times out after 5 s.

### 8.3 Commands (version 1)

| Intent | Vietnamese examples | English examples | Action | Confirmation spoken |
|--------|---------------------|------------------|--------|--------------------|
| `AddCamera` | "thêm camera" | "add camera" | `addCameraAt` | "Đã lưu camera. Nói 'bỏ' để hủy." |
| `RemoveCamera` | "xóa camera" | "remove camera" | delete/hide the nearest one ahead within 300 m | "Đã xóa camera." |
| `Undo` | "bỏ" | "undo" | undo the last change | "Đã bỏ." |
| `SetLimit(n)` | "giới hạn sáu mươi", "biển báo 60" | "limit sixty" | `setCorrection(current road, n)` | "Giới hạn 60." |
| `NoSign` | "không có biển báo" | "no sign" | correction 0 | … |
| `UseMap` | "dùng bản đồ" | "use the map" | remove correction | … |
| `VoiceOff/On` | "tắt giọng nói" / "bật giọng nói" | "voice off/on" | `speedVoiceOn` | … |
| `WhatLimit` | "giới hạn bao nhiêu" | "what's the limit" | speak the current limit | "Giới hạn 60." |
| `UpdateData` | "cập nhật dữ liệu" | "update data" | enqueue update for current province | "Đang cập nhật Khánh Hòa." |

### 8.4 Architecture

```kotlin
sealed interface VoiceCommand {
    data object AddCamera : VoiceCommand
    data object RemoveCamera : VoiceCommand
    data object Undo : VoiceCommand
    data class SetLimit(val kmh: Int) : VoiceCommand
    data object NoSign : VoiceCommand
    data object UseMap : VoiceCommand
    data class SpeedVoice(val on: Boolean) : VoiceCommand
    data object WhatLimit : VoiceCommand
    data object UpdateData : VoiceCommand
}

interface CommandParser { suspend fun parse(text: String, locale: Locale): VoiceCommand? }

class RuleParser : CommandParser          // pure; strips accents, then matches keywords; parses Vietnamese numbers ("sáu mươi" → 60)
class LlmParser(api: CommandApi) : CommandParser   // phase 2, tool-use JSON → VoiceCommand; same sealed type
class ChainParser(vararg parsers: CommandParser)   // RuleParser first; LlmParser only if online and enabled

class VoiceControl(                        // lives in TrackingService
    private val listener: SpeechListener,  // wraps SpeechRecognizer / Vosk
    private val parser: CommandParser,
    private val executor: CommandExecutor, // calls repo / prefs / WorkManager; returns phrase to speak
    private val announcer: VoiceAnnouncer,
)
```

- `RuleParser` is pure Kotlin and gets a table-driven unit test with about 100 real phrasings, recorded from you and other drivers on test days.
- Accent-insensitive matching (`"xoa camera"` matches `"xóa camera"`) covers recognizer spelling noise.
- Each command that changes something is spoken back and can be undone ("bỏ"). Nothing destructive happens without a spoken confirmation.
- **AI phase (optional).** The phone never holds an API key. It calls a small backend endpoint `/v1/voice/parse`, which calls Claude (`claude-haiku-5-5`) with the `VoiceCommand` list as tools and returns one command or none. It runs only when `RuleParser` returns null and the phone is online. It is off by default and has a setting to switch it on.

---

## 9. Package layout after v2

```
com.example.speedcam
  ui/            MainScreen, CamerasScreen, MapDataScreen, SettingsScreen, Nav
  service/       TrackingService (+ usage counter, voice control hookup)
  speedlimit/    RoadLimits, LimitStabilizer, CorrectionCarrier, RegionStore
  regions/       RegionCatalog, RegionRanking, RegionUpdateWorker, ManifestClient, TileIndex
  data/          AppDb (v3), Camera, HiddenCamera, RegionEntity, RegionUsage, LimitCorrection, DAOs
  i18n/          LanguagePref, LanguageResolver, VietnamBorder
  voice/         VoiceAnnouncer, Phrases, SpeedCallouts, VoiceControl, RuleParser, SpeechListener
tools/
  build_speedlimits.py      (unchanged schema)
  build_regions.py          NEW: per-province extract + index + manifest
  .github/workflows/data.yml NEW: nightly job
```

## 10. Delivery phases

Each phase ships as a working app you can test on the road.

| Phase | Contents | Rough size | Test on the road |
|-------|----------|-----------|------------------|
| 1 | F1 delete/undo/hide + F2 strings and language | 2-3 days | Add and undo a camera, switch language |
| 2 | Server job + `build_regions.py` + manifest on a CDN | 2-3 days | Manifest has 34 provinces, files open |
| 3 | `RegionStore`, Room v3, usage ranking, "Map data" screen (F4, F5) | 4-5 days | Drive across a province border, download a province |
| 4 | Workers: nightly + on-connect (F3), corrections re-match | 2-3 days | Leave the phone on Wi-Fi overnight; check `lastUpdatedAt` |
| 5 | Voice v1: media button + `RuleParser` (F6) | 3-4 days | All commands in the table, with music playing |
| 6 (opt.) | LLM fallback via backend | 2 days | Free-form phrases |

## 11. Open questions for you

1. "Update whenever connecting": internet / Wi-Fi (assumed here), or the car's Bluetooth?
2. Hosting: is a GitHub repository + Cloudflare R2 (free tier is enough) acceptable for the nightly data job?
3. Allow updates on mobile data for the top-5 provinces, or Wi-Fi only (assumed here)?
4. Voice: is a steering-wheel/headset button OK as the first way to start listening, with a wake word later?

---

## Appendix A: day-2 bug fix

**Symptom.** After choosing "Wrong limit" → 60, the old limit (for example 50) was soon shown again and spoken again.

**Cause.** A correction was saved for exactly one OSM road piece, in one direction. In your data, half of the road pieces with a posted limit are shorter than 300 m (median 233 m). On the next piece the map's wrong 50 came back. `LimitStabilizer` accepted it after 60 m, and `SpeedCallouts` announced it.

**Fix.** `speedlimit/CorrectionCarrier.kt` carries the correction to the next pieces of the same street. A piece counts as the same street when it starts where the last one ended and turns less than 45°. The carry stops when the map shows a different posted limit, when you turn off, or after 60 m off the street. Carried pieces are not saved, so "Use the map again" on the corrected piece undoes the whole street. A changed correction restarts the carry (`Prefs.correctionEdits`).

**Tests.** `app/src/test/.../CorrectionCarrierTest.kt`. One test reproduces the old behaviour. The others cover carrying along the street, a new map sign, a turn, a brief mismatch at a junction, and undo. Run them with `./gradlew testDebugUnitTest`.
