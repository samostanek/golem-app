# GOLEM app

Android app (Kotlin + Jetpack Compose) for the [GOLEM tokamak](https://golem.fjfi.cvut.cz). Use it to
browse current and past discharges, read the data and logs of every Conductor module, and keep a
home-screen widget showing the latest shot.

Personal sideload build. The work is done in milestones:

| Milestone | Status | Contents |
|---|---|---|
| M1 browse | ✅ | Latest dashboard, shot list, shot page, generic module pages, folder browser, text viewer, widget |
| M2 data | ✅ | Interactive plots (pinch-zoom/pan, denser rows on zoom, cursor readout, overlays, column picker), viewers for images/HTML/notebooks/PDF, offline cache with size display and clearing, favourites, custom handlers for basic diagnostics, plasma detection and interferometry |
| M3 live | ✅ | Live monitor over SSH (status, discharge phase, event log, chamber charts, background operations, remote queue) with a fixed read-only command allowlist, jump host, host-key trust on first use, encrypted password; public `/live` fallback; Conductor log on shot and module pages |
| M4 background | ✅ | Notifications for session started, every new shot and module errors (each switchable; error rules chosen in Settings); 15-minute background check; foreground watcher while a shift/session is open |
| More modules | ✅ | Plots of the series Conductor records (e.g. capacitor charging, bank voltages, the DAS preview), programmed waveforms plotted with linear interpolation, Conductor's scope screenshots in Figures, a machine setup card (requested → reached) on the shot page |
| Stabilization | ✅ | Own pages for current and position stabilization (waveforms in V over Ip and the plasma window, what each generator loaded) and the real-time PID (mode, Ki, setpoint plateau and tracking, FPGA bitstream, plasma current vs setpoint, actuator; full-resolution scope CSVs) |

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
- `core/live/`: the SSH client (JSch), the read-only command allowlist (`ReadOnlyCommands`) and parsers for tG's live files and the public shift page.
- `docs/CONDUCTOR-STATUS-READONLY.md`: read-only commands for observing Conductor on tG (basis for M3).

## Live monitor and SSH

The app talks to tG only through `ReadOnlyCommands`: five fixed commands that read files, list processes and
locks, or run a read-only SELECT. `SshConnection` accepts nothing else (the command type has a private
constructor), and a unit test rejects redirections, `rm`, `flock`, `tmux attach/send-keys`, `Cn`, SQL writes and
the queue's e-mail/IP columns. Settings → Live monitor lists every command verbatim.
The status and operations commands there have a **Show output** button that runs them once and shows the raw
text, to check what tG really returns when the parsers disagree with it.

Seen on the real tG (2026-11-25): with no shift open, `shift.json` and `session.json` don't exist and there is no
live event log or sample file. The app then reports "No shift open", shows the last shift's events and chamber
samples from the public page (labelled as such), shows the hold as reason + time, and doesn't take a phase from
the tmux `shot` pane, which still holds lines of an earlier discharge.

A discharge prints its phase (`WORKFLOW: ARMING …`) only to its own output, which lands in the tmux `shot` pane,
the newest `remote-queue-*.log` or a `discharge-*.log`, depending on how it was started. The status command reads
all three with the time each last changed, and the app takes the phase from the one that changed after the
`discharge_requested` event. If none did (a shot started from a shell), the phase comes from the Shift events
(requested, preparing, charging, countdown, publishing), and the Status tab says so.

Host keys are trusted on first use after you compare the fingerprint; a changed key is refused. Passwords are
encrypted with an Android Keystore key. Without SSH, the live card and monitor read the public shift page
(`/shifts/0/`): shift status, chamber pressure and the event log.

To try the monitor without GOLEM, run a fake tG on this computer and point the emulator at `10.0.2.2:2222`
(credentials in `FakeTgServer.kt`; they only work for the fake):

```bash
FAKE_TG=1 ./gradlew :core:test --tests '*FakeTgServer*' -i
```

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

### Conductor's own data (`EvidenceSeries`, `MachineSetupReader`)

Also without per-module code, a module page shows:

- **Recorded by Conductor:** every array of at least 3 records with a time key (`t_s`, `t_ms`,
  `t_us`, `time_s`, …) anywhere in a step record becomes a plot. Units come from a sibling
  `signal_units`/`units` object, else from the column suffix (`bank_v` → V, `ramp_v_s` → V/s).
  The card shows up to four columns of the commonest unit, on one scale when their sizes are
  similar, and fits the scale to the data when it stays far from zero. Records nested deeper (for
  example one per bank disconnect) are listed as rows. Tap for the interactive plot with a chip per
  column.
- **Programmed waveforms:** any string `"t,v;t,v;…"` in the settings or step records. Times are
  taken as µs (as Conductor's `loaded.times_us` shows) unless the last one is under 1000, which
  means ms (the real-time PID writes its setpoint that way); plotted in ms. Values between set
  points are interpolated linearly, so the cursor reads the programmed value at any time.
- **Figures:** images Conductor saved for the module (e.g. a scope's `screenshot.bmp`). Any step
  key ending in `capture_file` or `screenshot` names a file (e.g. `stabilization_capture_file`).

Every plot (CSV files and Conductor's series alike) opens in one plot page. Its **+** lists every time
trace of the same module (analysis CSVs, Conductor's capture files, recorded series, programmed
waveforms), the basic diagnostics and CSVs in the same folder. Traces of one unit share a scale when
their sizes are similar; kA next to A is shown in A. A custom handler names the series its cards already
plot (`ModuleHandler.shownSeries`), and the generic sections leave them out.

The shot page's **Machine setup** card reads the infrastructure modules: bank voltage requested →
held (with the charge tolerance), working gas requested → before the shot, the stabilization
switches and waveforms (V), the real-time PID (setpoint plateau, Ki, tracking, bitstream), and the
trigger sequence on a time line. Fields that are
missing are left out, so older or newer records give fewer lines rather than errors.

## Data use

Settings → **Use mobile data** (off by default): when off, the app goes online only on unmetered networks (Wi-Fi). On mobile
data, every HTTP request is answered from the cache or fails with "Not on Wi-Fi". The live monitor and the
background watcher pause, and the 15-minute job waits for Wi-Fi.

What keeps the traffic down:
- Revalidation by ETag ("max-age=0", not "no-cache"), so an unchanged file costs a 304. The server's
  mod_deflate tags compressed answers `<etag>-gzip` but only matches the plain tag; the app strips the suffix.
  Before that, the 130 kB shift page was downloaded in full on every poll.
- Range answers (sampled plot rows, the head of `discharge.json`) of published shots are kept on disk
  (`RangeCache`, 50 MB). OkHttp never caches partial responses.
- The live monitor runs only while the app is on screen. The background watcher follows just the event log, and
  polls status and the public page every 30 s, with no chamber samples or operations. SSH uses zlib compression.
- The widget job doesn't re-read a shot whose status is final.

`discharge.json` (≈ 690 kB, which the server doesn't compress) is still read once per shot you open. It's
cached afterwards.

## Data access notes

- `shotdir/0/shot_no` is the latest shot, published when the discharge completes. It is never read
  from the cache.
- Signals are sampled with HTTP multi-range requests: about 400 rows out of a 1–6 MB CSV, about
  85 kB in all. When a plot is zoomed in far enough that the window holds ≤ 1600 rows, those rows
  are read in one range at full resolution. See `CsvSource`.
- The server's certificate chains to *HARICA TLS RSA Root CA 2021*, which older Android releases
  don't trust. The app bundles that root (`res/raw`) for `golem.fjfi.cvut.cz` only.

## Notifications

Three channels: **Session started**, **New shots**, **Module errors**. Each can be switched off in Settings. A shot counts
as having module errors under the rules you pick there (`ErrorRule`):
- a Conductor step failed, or a record nested in a step did (e.g. a scope capture that never triggered) (on by default);
- a Python traceback appears in `jup-nb_stderr.log`;
- the analysis folder has no results or signals. This rule can be noisy.

Errors are checked about 3 minutes after the shot is published, once its analyses have usually finished.

Two things feed the notifications:
- `RefreshWorker` runs every 15 minutes. It refreshes the widget and then runs `Watcher.periodic`, which checks the
  latest shot number and the public shift page.
- `LiveWatchService` is a foreground service with an ongoing "Watching GOLEM" notification. It runs while a shift or
  session is open, follows the live state (SSH or the public page), notifies as soon as something happens, and stops
  10 minutes after nothing is open.

Android only lets the 15-minute job start that service when the app is exempt from battery optimisation; Settings
offers this. Opening the app during a session also starts it. `WatchPrefs` remembers what was already announced, so
the service and the job never notify the same thing twice.

## Build & install

Requires JDK 17 and the Android SDK (platform 35).

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew :core:test assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To check against the real server: `GOLEM_LIVE=1 ./gradlew :core:test --tests '*LiveServerTest*' -i`.
