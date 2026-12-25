# SpeedCam scaffold (Android, Kotlin, Jetpack Compose)

Three features:
1. Shows the current speed in km/h from GPS.
2. Warns when a saved camera is ahead within 1 km (beep), and again within 500 m (stronger beep, red screen).
3. One big button saves a camera at your current position.

## Set up
This folder is a complete Android Studio project.
1. Android Studio -> File -> Open -> pick this folder. Wait for Gradle sync.
2. On the phone: Settings -> About phone -> tap Build number 7 times, then Developer options -> USB debugging on.
3. Plug the phone in by USB, tap Allow on the phone, pick it in the device list, press Run.

From a terminal instead: `./gradlew installDebug` (phone plugged in), or copy
`app/build/outputs/apk/debug/app-debug.apk` to the phone and open it.

## Test it
- Tap Start and allow location. Walk or drive outside; speed appears after the first fix.
- Tap "ADD CAMERA HERE" outdoors, walk ~600 m away, then walk back toward it. You should hear the 1 km beep, then the 500 m beep.
- Emulator: Extended controls -> Location -> Routes can replay a moving route.

## Where it is intentionally simple
- Cameras are stored only on the phone (Room/SQLite). No sync, no seed data yet.
- "Ahead" check uses GPS heading; when you are slower than ~7 km/h all cameras in range count.
- Camera position is where you stand when you tap, so tap as you pass it.

## Voice and speed limits
- `voice/SpeedCallouts.kt` decides what to say. With a posted limit, the speed is said only when above it (repeats every 10 s). With no posted limit (unmapped roads), only above 60 km/h, again every +5. New posted limits are announced.
- `speedlimit/LimitStabilizer.kt` keeps the limit steady: a new sign needs 60 m, and a gap in the map keeps the last sign for 300 m.
- `voice/VoiceAnnouncer.kt` speaks with Android TextToSpeech in Vietnamese if the phone has that voice (Settings -> Text-to-speech -> install Vietnamese), English otherwise. Camera alerts cut in; music is lowered while it talks.
- `speedlimit/` reads an offline file (`speedlimits.db`, built by `tools/build_speedlimits.py`) and matches each GPS fix to the nearest road within 30 m. Only mapped `maxspeed` values are shown; guessed defaults are ignored.

## Buttons
- "Wrong limit": pick what the real sign says. Saved on the phone for that road piece and direction, and used instead of the map. It carries on along the same street (the map splits streets into short pieces) until the map shows a different limit or you turn off (`speedlimit/CorrectionCarrier.kt`). Tap it only when stopped, or let a passenger.
- "Speed voice": turns speed and speed-limit speech off or on. Camera alerts stay on.

## Next steps
- Seed cameras from OpenStreetMap (`highway=speed_camera`, via Overpass or a Geofabrik extract).
- Sync user-added cameras to a FastAPI + PostGIS backend.
- Show the nearest cameras on a MapLibre map.
