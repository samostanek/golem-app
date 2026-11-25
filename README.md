# GOLEM app

Android app (Kotlin + Jetpack Compose) for the [GOLEM tokamak](https://golem.fjfi.cvut.cz). Use it to
browse current and past discharges, read the data and logs of every Conductor module, and keep a
home-screen widget showing the latest shot.

Personal sideload build. The work is done in milestones:

| Milestone | Status | Contents |
|---|---|---|
| M1 browse | ✅ | Latest dashboard, shot list, shot page, generic module pages, folder browser, text viewer, widget |
| M2 data | ✅ | Interactive plots (pinch-zoom/pan, denser rows on zoom, cursor readout, overlays, column picker), viewers for images/HTML/notebooks/PDF, offline cache with size display and clearing, favourites, custom handlers for basic diagnostics, plasma detection and interferometry |
| M3 live | — | SSH live monitor of the running shift/session (fixed read-only command allowlist), public `/live` fallback, Conductor log on shot pages |
| M4 background | — | Session/new-shot/module-error notifications, foreground watcher while a session is open |

## Layout

- `core/`: pure Kotlin/JVM data layer, unit-tested against real shot fixtures.
  - `GolemApi`: shot summaries, folder listings, multi-range CSV sampling.
  - `DischargeManifest`: Conductor's `discharge.json`.
  - `ModuleCatalog`: generic module discovery.
- `core/CsvSource`: windowed reading of any "t, v1, v2…" CSV. See "Data access notes".
- `core/Notebook`: Jupyter notebook parser.
- `app/`:
  - `modules/`: custom module handlers (`ModuleHandler`). They are optional; add one to give a module its own cards and units.
  - `ui/`: Compose screens.
  - `data/`: OkHttp with a disk cache, and in-memory caches.
  - `plot/`: plot rendering.
  - `widget/`: Glance widget plus its WorkManager refresh.
- `docs/CONDUCTOR-STATUS-READONLY.md`: read-only commands for observing Conductor on tG (basis for M3).

## How modules are discovered (no per-module code needed)

For shot `N`, the module list merges two trees on `https://golem.fjfi.cvut.cz/shotdir/N/`:

1. **Conductor record:** `conductor/discharge.json`. It gives:
   - `modules_participating` and `plan.modules` (variant, device roles);
   - `parameters` (requested settings);
   - `quantities` (description and unit of every quantity);
   - `evidence.modules.<id>.<step>` (the outcome, time, errors and files of each step).

   A module's status is the worst of its steps. Files Conductor saved for a module are served from
   `conductor/modules/<category>/<name>/`, which can't be listed, so the app takes their names from
   the evidence.
2. **Analysis tree:** `Diagnostics/<CamelCase>/` (Apache directory listing). It holds:
   - `Results/` (single-value files and `t_ms,value` CSVs);
   - notebooks, `analysis.html`, figures and `jup-nb_std{out,err}.log`.

   A Conductor module `diagnostics.fast_cameras` is matched to `Diagnostics/FastCameras/`. Exceptions
   go in `ModuleCatalog.FOLDER_OVERRIDES`. Analysis folders without a Conductor module (e.g.
   `PlasmaDetection`, or everything before shot 54649) appear as "analysis only" modules.

A module Conductor adds tomorrow shows up with its steps, errors, settings, quantities, results,
signals, logs and files, without an app update.

## Data access notes

- `shotdir/0/shot_no` is the latest shot, published when the discharge completes. It is never read
  from the cache.
- Signals are sampled with HTTP multi-range requests: about 400 rows out of a 1–6 MB CSV, about
  85 kB in all. When a plot is zoomed in far enough that the window holds ≤ 1600 rows, those rows
  are read in one range at full resolution. See `CsvSource`.
- The server's certificate chains to *HARICA TLS RSA Root CA 2021*, which older Android releases
  don't trust. The app bundles that root (`res/raw`) for `golem.fjfi.cvut.cz` only.

## Build & install

Requires JDK 17 and the Android SDK (platform 35).

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew :core:test assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To check against the real server: `GOLEM_LIVE=1 ./gradlew :core:test --tests '*LiveServerTest*' -i`.
