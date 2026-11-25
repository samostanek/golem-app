# Conductor status and log tailing: read-only command reference

For an agent observing the GOLEM Conductor on **tG (192.168.2.231)** as user `golem`.
Everything was verified live on 2026-11-25 (production Shift 2012, Session 4809,
shots up to 55092, a pump-down running and the remote queue paused). Everything
listed as read-only here touches no hardware, takes no lock and writes nothing,
so it is safe to run during a discharge. The one exception is section 9, which
is read-only but reads devices.

A ready-made snapshot script that runs most of this is
`snapshot.sh` next to this file.

---

## 0. Ground rules

- **Checkout:** `/tG/Conductor`. It is pull-only: never edit, commit or pull it.
- **Installation root:** `/tG`.
- **Production data:** `/tG/data/production`.
- **Always pass `--target production`.** Without `--target`, `Cn` addresses
  *simulation*, which is the default. Its records live in `/tG/data/simulation`,
  so it answers "No shift is open" about the wrong machine.
- `./Cn` and `./Conductor.sh` are the same entry point. Run them from
  `/tG/Conductor`.
- **Time zones:** every record timestamp is **UTC**. tG's clock and the file
  mtimes are **CET (UTC+1)**.
- An empty result, an error, or a nonzero exit status means the state is
  **unknown**. Never fill the gap from memory or from `docs/HANDOFF.md`.
- **Privacy:** `remote.shots` contains `email` and `ip` columns. Do not select
  or print them. Never print `/tG/production/psql_password`.
- Do not `tmux attach` to operator sessions. A stray keystroke goes into a live
  process such as a pump-down, a glow discharge or a shot. Use
  `tmux capture-pane` instead (section 6).

---

## 1. One-shot snapshot

```sh
bash snapshot.sh        # the script beside this file; read-only
```

It prints:
- Shift, Session, the last published discharge and the official shot counter.
- Whether a discharge is in progress (three independent signals).
- Running Conductor processes and held flocks.
- The discharge hold.
- The remote-queue control word, daemon and last log lines.
- The last 12 Shift events.
- The latest chamber sample.
- `tmux ls`.

---

## 2. `Cn` commands that do no device I/O (production target)

Run these from `/tG/Conductor`:

| Command | Answers | Example output (2026-11-25) |
|---|---|---|
| `./Cn --target production shift status` | Is a Shift open? Number, state, since when | `Open PRODUCTION shift: 2012 [open] (since 2026-11-25T13:36:40…+00:00)` / `No shift is open.` |
| `./Cn --target production shift log` | All events of the latest Shift, including after it closes | full event list |
| `./Cn --target production shift log --module infrastructure.probe_position` | Events for one module (filtered by `details.module`, role or kind prefix) | |
| `./Cn --target production shift log --id <uuid>` | An older Shift's events | |
| `./Cn --target production shift profile` | Path and raw YAML of the active Shift profile | |
| `./Cn --target production session status --summary` | Is a Session open? One line | `Open PRODUCTION session: 4809 [on Shift 2012; readiness verified]` / `No Session is open.` |
| `./Cn --target production session status` | Full open-Session record (JSON, includes the setup document) | |
| `./Cn --target production session plan` | Modules in the selected setup and whether each has a binding | |
| `./Cn --target production session setup` | Selected setup's name, path and raw content | |
| `./Cn --target production discharge status` | **Last published** discharge (JSON: `number`, `outcome`, `started_at`, `completed_at`, `comment`, `parameters`, `evidence`) | |
| `./Cn --target production discharge shot-number` | Official GOLEM shot counter. It is shared with the legacy Dirigent and is read without taking a number | `The official GOLEM series stands at shot 55092 … next … 55093.` |
| `./Cn --target production discharge preflight` | Can an official shot be taken at all? Checks the number authority, public archive and bindings | |
| `./Cn --target production discharge trigger-preview` | Trigger sequence and the program it *would* upload. Touches no hardware | |
| `./Cn --target production chamber pumping-policy` | Validated pumping limits and timing | |
| `./Cn --target production wall-conditioning status` | Which conditioning roles are bound. Touches nothing | |
| `./Cn --target production announce list` | Hall announcements and whether this target plays them | |
| `./Cn --target production legacy show <shot>` | What is cached locally for one archived shot | |
| `./Cn --target production legacy history` | Counts of past Shifts and Sessions from the legacy databases | |

Useful `jq` one-liners on the `discharge status` JSON:

```sh
./Cn --target production discharge status | jq '{number, outcome, started_at, completed_at, comment}'
```

**Pitfall:** `discharge status` shows the last discharge that was *published*.
It never shows one in progress. Use section 4 for that.

---

## 3. Live state files (read with `cat`, `jq`, `tail`)

The root is `/tG/data/production/live/`. These files are the current state,
rewritten at each transition.

| File | Contents |
|---|---|
| `shift/shift.json` | `number`, `status` (`open` / `open_degraded` / closed), `opened_at`, `closed_at`, `last_event_sequence`, `sample_count`, `latest_sample` |
| `shift/events.jsonl` | **The Shift's audit log**, one JSON object per line: `sequence`, `timestamp`, `kind`, `details` |
| `shift/samples.jsonl` | Chamber monitoring samples, about every 2.5 s: chamber pressure, backing pressure, chamber temperature, each with `validity`. The file can be large (MBs); use `tail` |
| `shift/chamber-collector.json` | Monitoring collector `pid` and `state` (`running` …) |
| `shift/chamber-collector.log` | The collector's stdout and stderr |
| `shift/chamber-readiness.json`, `shift/chamber-power.json` | Shift-opening readiness and rack-power verification |
| `shift/shift-profile.json` | Profile snapshot |
| `session/session.json` | Open Session: `number`, `status`, `opened_at`, `shift_number`, `setup`, `setup_document` |
| `discharge/discharge.json` | Last published discharge (the same as `discharge status`) |
| `discharge/modules/<domain>/<module>/` | Per-module evidence of the last discharge |
| `*/web/index.html` | Rendered pages |

```sh
L=/tG/data/production/live
jq '{number,status,opened_at,closed_at}' $L/shift/shift.json
jq '{number,status,opened_at,setup}'     $L/session/session.json
jq '{number,outcome,completed_at,comment}' $L/discharge/discharge.json
```

Other read-only state in `/tG/data/production/state/`:

| Path | Meaning |
|---|---|
| `discharge-hold` | **If this exists, a hold is set** (its content is the reason). The remote queue and console refuse to fire. `discharge-hold.lifted-*` files are history |
| `open-session.json`, `selected-setup.json` | Session state as the lifecycle sees it |
| `<domain>-operation.lock` | Advisory **flock** files. The JSON inside (`pid`, `operation`) names the **last** holder and stays after release. Whether a lock is held right now is decided only by `lslocks` (below) |
| `wall-conditioning-baking.json`, `wall-conditioning-glow-discharge.json` | Snapshots of the last bake and glow discharge |
| `announcements.log` | Every hall announcement played |
| `modules/diagnostics.fasxcam/arming.log` | FasXCam arming log |
| `shifts.sqlite3` | The durable record (tables `shifts`, `events`, `chamber_samples`, `chamber_observations`). Open read-only only (section 8) |

Per-record directories:
- `/tG/data/production/shifts/<shift>/` (same layout as `live/shift/`)
- `/tG/data/production/sessions/<session>/session.json`
- `/tG/data/production/discharges/<shot>/discharge.json`
- The public shot tree is `/tG/database/operation/shots/<shot>/`, also reachable as `/golem/shots/<shot>`.

---

## 4. Is a discharge in progress, and in which phase?

Use several signals. Each one alone has gaps.

1. **A `discharge run` process exists.** Anchor the pattern so that `pgrep` does
   not match your own shell:
   ```sh
   pgrep -af '^/tG/Conductor/.venv/bin/python -m conductor .*discharge run'
   ```
   The command line shows `--mode real|dummy`, `--comment` and `--param …`.
2. **The Session lifecycle lock is held.** A running discharge holds it, and so
   does a Session open or close.
   ```sh
   lslocks -n -o COMMAND,PID,MODE,PATH | grep /tG/data/production/state/session-lifecycle.lock
   ```
3. **Events.** Compare the last allocated number with the last completed one:
   ```sh
   EV=/tG/data/production/live/shift/events.jsonl
   jq -r 'select(.kind=="shot_number_allocated")|.details.shot_number' $EV | tail -1
   jq -r 'select(.kind=="discharge_completed")|.details.number' $EV | tail -1
   ```
   If the allocated number is higher than the completed one, a discharge is
   running, or it ended without a `discharge_completed` event (an abort).
   Check signal 1 to tell these apart.

**Event sequence of one real shot** (observed, typically 4 to 5 minutes):

1. `discharge_requested`
2. `shot_number_allocated` (about 10 s later)
3. `announcement_played id=discharge.charging`
4. `announcement_played id=discharge.countdown` (about 50 s later; the trigger follows the countdown)
5. About 3 minutes of collecting and analysis
6. `legacy_tree_built`, then `shot_archived`, then `discharge_completed {number, outcome}`
7. `announcement_played id=discharge.published`
8. `announcement_played id=discharge.completed`

A warning such as `fast_cameras.stale_files` can appear among these.

**Phase detail** (NUMBERING, PREPARING, ARMING, EXECUTING, FIRING/COLLECTING,
SECURING, SECURED, PUBLISHING, then "Discharge complete.") is printed only to
the stdout of the process, as `WORKFLOW: …` lines. It is not in the events.
Where to find it depends on how the shot was started:

- **tmux `shot`:**
  ```sh
  tmux capture-pane -p -t shot -S -400 | grep -E 'WORKFLOW|ABORT|SECUR|Cn:' | tail
  ```
- **Remote queue:** the newest `/tG/data/production/remote-queue-*.log`.
- **Ad-hoc logs:** `/tG/data/production/discharge-*.log`.
- A shot started from an agent's shell or from OperatorPanel may have no
  captured stdout at all. Then only signals 1 to 3 are available.

A held `capacitor-charging-operation.lock` (seen in `lslocks`) means charging or
bank securing is under way at this moment.

---

## 5. Background operations: running or not?

```sh
pgrep -af '^/tG/Conductor/.venv/bin/python -m (conductor|modules[.]|operation[.])'
lslocks -n -o COMMAND,PID,MODE,PATH | grep /tG/data/
tmux ls
```

| Operation | Process / lock | Log |
|---|---|---|
| Chamber monitoring (Shift collector) | `python -m modules.infrastructure.chamber.collector`; `live/shift/chamber-collector.json` | `live/shift/chamber-collector.log` |
| Pump-down | `python -m conductor --target production chamber dual-pumpdown`; holds `vacuum-operation.lock` in **both** production and commissioning (ADR-040). tmux `pumpdown` | `/tG/data/production/pumpdown-YYYYMMDD.log` (`WORKFLOW: Pumping N s: chamber … Pa; backing … Pa.`) |
| Baking | `… wall-conditioning bake`; tmux `baking` | `/tG/data/production/baking-YYYYMMDD.log`; events `wall_conditioning_baking_started/_finished` |
| Glow discharge | `… wall-conditioning glow-discharge`; tmux `glow` | `/tG/data/production/glow-YYYYMMDD.log`; events `wall_conditioning_glow_discharge_*` |
| Remote queue daemon | `bash -c … ./RemoteQueue.sh` + `python -m operation.remote.queue`; tmux `remote` | newest `/tG/data/production/remote-queue-*.log` |
| Remote discharge console (ttyd :7681) | `pgrep -af ttyd` | `/tG/data/production/remote-console.log` |
| Watchdogs (not in Git, may be stale) | `cli_watchdog.py`, `queue_watchdog.py` | `cli-watchdog.log`, `queue-watchdog.log` |
| Records web service (ADR-030, optional) | tmux `records-production`, port 8767 (not running on 2026-11-25) | `records-service.log` |

A tmux session can exist after its command has ended. Confirm with `pgrep` or
`lslocks`, or with the last lines of `capture-pane`.

---

## 6. Tailing logs

```sh
P=/tG/data/production

# Shift audit log, live and readable (the main feed)
tail -F $P/live/shift/events.jsonl | jq -r --unbuffered \
  '"\(.sequence) \(.timestamp[11:19])Z \(.kind) \(.details|tostring|.[0:140])"'

# Only discharge milestones
tail -F $P/live/shift/events.jsonl | jq -r --unbuffered \
  'select(.kind|test("discharge|shot_|session_|shift_")) | "\(.timestamp[11:19])Z \(.kind) \(.details|tostring|.[0:140])"'

# Chamber pressure and temperature, live
tail -F $P/live/shift/samples.jsonl | jq -r --unbuffered \
  '.collected_at[11:19] as $t | [.channels[] | "\(.role // "")=\(.value) \(.unit) \(.validity)"] | "\($t)Z " + join("  ")'

# Background operations
tail -F $P/pumpdown-$(date +%Y%m%d).log
tail -F $P/baking-$(date +%Y%m%d).log
tail -F $P/glow-$(date +%Y%m%d).log
tail -F "$(ls -t $P/remote-queue-*.log | head -1)"
tail -F $P/state/announcements.log
tail -F $P/live/shift/chamber-collector.log

# Process stdout that lives only in tmux (read-only snapshot, no attach)
tmux capture-pane -p -t shot     -S -200
tmux capture-pane -p -t pumpdown -S -50
tmux capture-pane -p -t remote   -S -100
```

`tail -F` never ends. In a non-interactive agent shell, use `tail -n N` (or
`timeout 60 tail -F …`) instead.

**Waiting for the queue:** `operation/remote/watch_queue.sh [N] [LOG]` is
read-only. It blocks until N more queue requests finish or the queue pauses,
then prints what happened.

**Waiting for a discharge to finish:** poll `events.jsonl` for
`discharge_completed` with the expected number, or wait until the
`discharge run` process is gone.

---

## 7. Remote queue (web control-room requests)

```sh
cat /tmp/golemRemoteCommand          # control word: pause | run | runOne | exit
tail -n 5 "$(ls -t /tG/data/production/remote-queue-*.log | head -1)"
```

Log lines to recognise:
- `Remote queue: v<id> -> shot <n>, plasma.` A request was done.
- `Remote queue: waiting for a request.`
- `Remote queue: paused.`
- `not run` / `status 3`: a request was refused, and the queue paused itself.

Request table, read-only SELECT. Do not select `email` or `ip`:

```sh
PGPASSWORD="$(cat /tG/production/psql_password)" psql -h 127.0.0.1 -U golem -d golem_database -At -c \
 "SELECT vshotno, status, shotno, plazma, date, identification, comment
    FROM remote.shots WHERE status < 2 ORDER BY date;"
```

Values of `status`:

| Value | Meaning |
|---|---|
| 0 | waiting |
| 1 | running |
| 2 | done (`shotno` filled) |
| 3 | could not be run; the queue paused |
| 4 | parked by the operator for a manual run |

---

## 8. Durable record (SQLite), read-only

```sh
python3 - <<'EOF'
import sqlite3
c = sqlite3.connect('file:/tG/data/production/state/shifts.sqlite3?mode=ro', uri=True)
for r in c.execute("SELECT number,status,opened_at,closed_at FROM shifts ORDER BY opened_at DESC LIMIT 3"): print(r)
for r in c.execute("SELECT sequence,timestamp,kind,substr(details,1,120) FROM events ORDER BY sequence DESC LIMIT 15"): print(r)
EOF
```

Always open it with `mode=ro`. `sqlite3` without `-readonly` can create
journal files.

---

## 9. Read-only, but these read devices

These change no outputs, but they talk to real hardware. Prefer the files above.
Do not run these while a discharge is in progress (devices are shared, and a
query can collide with arming or acquisition):

```sh
./Cn --target production chamber pumping-status        # pumping relay readback
./Cn --target production service vacuum status         # vacuum rack + pumping relays
./Cn --target production working-gas status            # RVC 300 mode and pressure (PRESS = gas flowing, FLOW = closed)
./Cn --target production triggering status             # is the trigger path inhibited?
./Cn --target production service probe-position status
./Cn --target production service probe-bias status
./Cn --target production service probe-position rotation-check
```

---

## 10. Do not run these when you only want to observe

| Command | Why it is not read-only |
|---|---|
| `./RemoteQueue.sh` (any form) | With no argument it **starts a second queue daemon**. With an argument (`run`, `pause`, `runOne`, `exit`) it **writes** the control word, and `run` fires student shots |
| `./Dirigent.sh …`, `./RemoteConsole.sh`, `operation/remote/StartConsole.sh` | Fire shots / (re)start the remote console |
| `Cn shift note|sample|monitor|restart-monitoring|export|sync|open|close|shutdown|confirm-nb-master-off` | Write records or actuate |
| `Cn session open|close|export|wake|prepare|test|validate-trigger|check|dummy-discharge`, `Cn discharge run|legacy-tree|replay` | Write records or actuate |
| `Cn database …`, `Cn legacy-database backfill`, `Cn legacy fetch`, `Cn announce play|sync` | Write databases or caches, or play sound in the hall |
| `Cn chamber *-test|dual-pumpdown`, `Cn wall-conditioning bake|glow-discharge`, `Cn working-gas close|test-setpoint`, `Cn service … set|shutdown|safe-rest|…` | Physical actuation |
| `flock` on any `*-operation.lock` | A `discharge run` or a pump-down that cannot take its lock aborts with `OperationBusy`. Use `lslocks` |
| `touch` or `rm` on `state/discharge-hold`, writing `/tmp/golemRemoteCommand` | Changes operator control |
| `tmux attach`, `tmux send-keys` | Input into live operator processes |
| `Cn` without `--target production` | Not harmful, but it reports simulation, not the machine |
| Any script in `/tG/Dirigent` | Legacy code that may drive the real tokamak |

Physical actions require a separate explicit instruction from the human
operator. Nothing in this document authorizes them.
