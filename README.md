# GOLEM widget

Android home-screen widget (Kotlin + Jetpack Glance) showing the latest discharge of the
[GOLEM tokamak](https://golem.fjfi.cvut.cz).

- **Every size:** shot number, status badge (plasma / no plasma / aborted / analysing… / no analysis),
  time since the shot, operator comment.
- **Wide, 1 row tall:** absolute time plus Ip max, plasma duration, Bt and U_loop on one line.
- **Wide, 2+ rows tall:** a grid that fills the space. It has 2–4 columns by width, and as many rows as
  fit while the plot keeps ~70 dp. Values in priority order: Ip max, Bt, plasma duration, U_loop,
  ne (line-averaged, plasma shots only), gas + pre-discharge pressure, plasma span, flat-top span,
  U_Bt, U_CD, t_Bt, t_CD.
- **Tall sizes (≥ 3×2):** Ip(t) and U_loop(t) for the plasma window, drawn on the phone from data.
  Ip is a filled curve in the Material You accent colour and U_loop a thin line in the tertiary colour.
  Each trace has its own vertical scale, and both share one zero line. Dashed lines mark plasma start and end.
- Tap opens the shot page. ↻ refreshes. Background refresh runs every 15 min (WorkManager).

## Data source

Plain-text values from `https://golem.fjfi.cvut.cz/shotdir/` (see `GolemApi.kt` for the paths).
`shotdir/0/shot_no` gives the latest shot. A 404 on an analysis file means "not available yet".
For unanalysed shots, the widget reads only the first ~96 kB of `conductor/discharge.json`
(a Range request) to detect aborted discharges.

The plot needs `Results/Ip.csv` and `Results/U_loop.csv`. Each is 0.7–1.6 MB, with one row per µs over a
40–55 ms record, and the server sends them uncompressed. The plot window runs from t_start − 2 ms to
t_end + 5 ms, clipped to the record. For each signal, once per new shot, the widget makes four HTTP Range requests (~85 kB total):

1. The first and last rows, which give the record's time span and the file size.
2. 31 rows spread through the file. These calibrate the mapping between byte offset and time,
   which isn't linear because rows differ in length.
3. Two multi-range requests of 199 small ranges each, aimed at 398 evenly spaced times in the window.
   The widget keeps the first whole row of each range. Apache's default `MaxRanges` is 200, and above that it returns the whole file.

If the server ignores ranges, the widget crops and downsamples the full file instead.

The server's certificate chains to *HARICA TLS RSA Root CA 2021*, which older Android releases
don't trust. The app bundles that root (`res/raw`) for `golem.fjfi.cvut.cz` only
(`res/xml/network_security_config.xml`).

## Build & install

Requires JDK 17 and the Android SDK (platform 35).

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Live check against the real server: `GOLEM_LIVE=1 ./gradlew testDebugUnitTest --tests '*LiveServerTest*' -i`.

## v2 ideas

- Notification on a new shot
- Bt(t) or density ne(t) in the plot
