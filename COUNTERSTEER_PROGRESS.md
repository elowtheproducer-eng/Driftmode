# Counter-steer assist rework — progress

**Zips are cumulative:** each one contains every file changed so far in its latest version. Paste only the newest zip over the repo.

Scope: **Assist → Counter-steer only** style exclusively. Angle Hold and Hold Wheel are left untouched.

## Section 1 — Logging + log analysis (DONE, this zip)

### Changed files
- `telemetry/ForzaPacket.kt` — parses Forza AccelerationX/Y/Z (offsets 20/24/28, car-local m/s²) into `accX/accY/accZ`. Zeroed for F1/DiRT packets.
- `assist/TelemetryLogger.kt` — 22 new CSV columns appended (old columns unchanged, old tests still valid):
  - `race_on`, `g_lat`, `g_vert`, `g_long`, `g_horiz`, `impact` (1 when horizontal g > 3.0), `game_steer_norm` (in-game steering −1..1)
  - Settings in force on every row: `assist_style` (0 Angle Hold, 1 Counter-steer only), `strength`, `smoothness`, `kff`, `kp`, `kd`, `engage_deg`, `max_angle_deg`, `max_lock`, `stick_deadzone`, `output_scale`, `output_gamma`, `output_inner_dz`
  - `settings_seq` (increments per real change) and `settings_changed` (1 on the first row after a change)
- `input/DriftInputLoop.kt` — detects settings changes (reference + equality compare, allocation-free) and passes tuning to the logger.
- `tools/analyze_log.py` (new) — `python tools/analyze_log.py <log.csv> [last_seconds]` prints the timeline of mode/style/setting changes (with old → new values), likely wall hits with what the stick/app/game were doing 0.5 s before, and the game's steering response curve.

### What your current log showed (last ~400 s, Assist mode from 509.9 s)
1. **The log can't tell styles apart** (v1 had no style/settings column). Inferred: last segment behaves like Counter-steer only (adapt_gain stuck at 1.0, output ≈ stick + 0.89·strength·beta). New log fixes this.
2. **Forza has a ~0.25 stick deadzone on what the app sends.** Sent 0.0–0.24 → in-game steering 0. Sent 0.3 → 0.05, 0.5 → 0.31, 0.9 → 0.85. The game follows ~16 ms after we send (corr 0.99).
   - While latched with the stick centred, the app sent a mean of 0.30 but the in-game wheel was at **exactly 0 for 30 % of that time**. A large part of the assist's small counter-steer corrections were swallowed, then it jumped once past 0.25 — that is a lot of the "over-input / lumpy" feel.
   - Quick win before section 2: set Forza's *Steering Axis Deadzone Inside* to 0, or set the app's Output inner deadzone to ~0.25.
3. **Full stick drops the assist:** latched drifts at full lock show `a = 0.21` (= override 0.3 × strength 0.7). Crossing 85 % deflection triggers the user-override, so the assist backs off exactly when you are at full counter-lock.
4. **Wall hits:** 28 sudden stops in the last 400 s. Most go to exactly 0 m/s within 0.25 s every ~6 s or ~30 s, which looks more like rewinds/resets than walls; without g-forces/race_on it can't be confirmed. Several real-looking ones (e.g. 529.6 s, 704.1 s, 824.2 s, 830.2 s, 864.1 s) happened at 20–45° with the app sending 0.2–0.27, i.e. inside the game deadzone — the car got no counter-steer at all. The next log will separate impacts (g) from rewinds (race_on/speed).
5. Max output was 0.91 → max lock is 0.9.

**Please record a new session with this build** (switch styles and change settings freely — it's all logged now). I'll use it to verify section 2.

## Section 2 — In-game steering feedback (DONE)

Applies only in **Assist + Counter-steer only** with *Use game steering position* on (default on).

### New / changed files (zip contains everything changed so far, sections 1 + 2)
- `assist/GameSteerModel.kt` (new) — learns the game's steering response from Forza's `Steer` field:
  `game = gain × (|sent| − deadzone)`. A linear fit on your log gives deadzone ≈ 0.20, gain ≈ 1.2; those are the
  start values and it relearns live (recursive least squares, ~250 clean samples to full trust).
  - **Inverse map:** the assist's output is now treated as *the in-game wheel position wanted*, and the app sends
    whatever lands there. 0.10 of counter-steer is now 0.10 in game instead of nothing.
  - **Closed loop:** compares wanted vs the game's reported steer (16 ms later) and integrates a small trim (±0.20)
    so leftover mismatch is corrected from what the game actually did.
  - **Safety:** if steer telemetry is missing (big sends, steer stuck at 0 for 2 s) or stale, confidence → 0 and it
    falls back to the old output curve. It doesn't learn or trim at game full lock, or against the wrong side.
- `assist/AssistTuning.kt` — settings saved per preset: `csGameFeedback` (on), `csFeedbackStrength` (0–100 %,
  default 50 %), `csGameDelayMs` (0–80 ms, default 16 — measured on your log).
- `ui/AssistPanels.kt` — when Counter-steer only is selected: *Use game steering position*, *Feedback correction*,
  *Game steer delay*.
- `input/DriftInputLoop.kt` — routes Counter-steer output through the model (handles Invert output).
- `assist/TelemetryLogger.kt` — new columns: `gs_deadzone, gs_gain, gs_conf, gs_trim, gs_wanted_at_pkt, gs_alive,
  cs_set_feedback, cs_set_fb_strength, cs_set_delay_ms`.
- `tools/analyze_log.py` — prints the learned curve and wanted-vs-actual in-game steering error.
- `test/.../GameSteerModelTest.kt` (new) — learns a fake game's deadzone/gain, inverse lands on target, dead-telemetry fallback.

### What you'll feel / should set
- Set Forza's own steering deadzone back to default if you changed it after section 1; the app now handles it
  either way (it learns whatever deadzone is there). Leave the app's *Output inner deadzone* at 0.
- Small stick movements now reach the car — the first ~20 % of stick used to do nothing in game. The first
  ~250 packets (a few seconds of steering) blend from the old curve to the learned one.
- If it feels like it "hunts" around a position, lower *Feedback correction*; if the in-game wheel lags your
  intent, raise it. *Game steer delay* only needs changing if your network setup changes.

## Section 3 — Stick-centre idle decay (DONE)

Counter-steer only, active only while the assist is latched on a drift.

- `assist/CsIdleDecay.kt` (new). When the stick goes inside the centre threshold:
  1. **Hold:** the wheel stays where your stick had it. It takes the largest value from the last 100 ms, because a thumb flicking off reaches centre in a few ms. It holds for *Hold before centring*.
  2. **Self-centre:** the held wheel returns to centre at *Self-centre speed* with the chosen *Centring curve*. At the same time the assist's own counter-steer (kff × slip angle) fades to *Assist kept hands-off* at *Assist fade speed*. 0 % lets the wheel come fully to centre; 100 % lets the assist keep catching the slide.
  3. **Re-grab:** when you push the stick again, the held wheel fades out over *Re-grab blend*. On the same side it never double-counts (it takes the larger value), so there is no jump.
- `assist/AssistController.kt` — Counter-steer path uses the idle-decayed stick and scales the assist term. Angle Hold is unchanged.
- `assist/AssistTuning.kt` — new saved settings with defaults:

| Setting | Default | Range |
|---|---|---|
| Idle decay (stick centred) | on | on/off |
| Centre threshold | 12 % | 2–40 % |
| Hold before centring | 250 ms | 0–1500 ms |
| Self-centre speed | 1.5 /s | 0.1–6 /s |
| Centring curve | 50 % soft | linear … fully soft |
| Assist kept hands-off | 35 % | 0–100 % |
| Assist fade speed | 0.8 /s | 0.1–4 /s |
| Re-grab blend | 80 ms | 0–300 ms |

- `ui/AssistPanels.kt` — sliders for all of the above, under Counter-steer only.
- Log: `cs_idle_state` (0 active, 1 hold, 2 decaying, 3 re-grab), `cs_residual`, `cs_assist_scale`, plus every `cs_set_*` value. The analyser shows the time spent in each state.
- `test/.../CsIdleDecayTest.kt` (new).

Tuning tips: if the wheel straightens too fast when you let go, raise *Hold* or lower *Self-centre speed*. If the car spins when you're hands-off, raise *Assist kept hands-off*. If the centre threshold catches small deliberate inputs, lower it.

## Section 4 — Smart taps + over-input guard (DONE)

- `assist/CsIntent.kt` (new):
  - **Taps → steady lock.** Pushes are followed fast (*Push response* 18/s, so only the very edge of a spike is
    rounded). A partial lift is followed straight down (*Lift response*), with no hold and no delay. Going back to
    centre *between taps* (within *Tap gap*, 180 ms) does not drop the wheel: it sits between your tap peak and how
    much of the time the stick is on, set by *Tap level*. If no tap comes within the gap, idle decay (section 3) takes over.
  - **Over-input guard (not damping).** Your counter-steer passes untouched until the slip angle actually starts
    collapsing (closing > 0.4 rad/s). Only then is counter-steer capped at what the slide will need *Guard look-ahead*
    (200 ms) from now: *Counter-steer needed / rad* × predicted angle + 0.1. Holding full stick (> 88 %) for
    *Switchback hold* (180 ms) releases the cap, so deliberate switchbacks still go through.
- `assist/AssistController.kt` — in Counter-steer only:
  - The intent replaces the generic StickShaper; it also decides "let go" for idle decay.
  - The guard caps the final blended output.
  - **Full stick or a flick no longer triggers the user override.** In your log that override cut the assist to 21 % at full counter-lock. The old behaviour is a toggle.
- Settings (saved per preset, all in the UI): Smart taps, Tap gap, Tap level, Push response, Lift response,
  Over-input guard (70 %, 0 = off), Counter-steer needed / rad (1.4), Guard look-ahead, Switchback hold,
  Full stick pulls assist back (old) — off.
- Log: `cs_intent, cs_tap_holding, cs_guard_cap, cs_guard_active, raw_deadzoned_stick` + all `cs_set_*`.
- `test/.../CsIntentTest.kt` (new).

**Replayed on your last 400 s of stick input:**
- The old StickShaper didn't reduce stick churn at all (total movement 750 → 750); the new tap intent gives 750 → 671, and cuts time at centre from 34 % to 24 %.
- The guard would have acted for only ~4 s out of 221 s of latched drifting, cutting about 0.28 of over-counter-steer each time.

The guard is targeted at snap-back moments, not applied all the time.

Tuning tips:
- Taps feel too sticky: lower *Tap gap* or *Tap level*.
- Taps still drop between presses: raise them.
- Still snapping into the opposite wall: raise *Over-input guard* or lower *Counter-steer needed / rad*.
- The guard feels like it blocks you: lower its strength, or shorten *Switchback hold*.

## Left to do
- **Section 5 — Verification & tuning from a new log.** All features are in. Please drive a session with this build (Counter-steer only; try changing a few sliders mid-session), record a log and send it. I'll run the analyser on it and check:
  - wall hits vs rewinds (g-forces), and what caused each real hit
  - the learned game curve and the wanted vs actual in-game steering error
  - idle-decay and tap behaviour, and guard activity

  Then I'll retune the defaults and fix anything that misbehaves. Also pending: a build/compile check on your side, since I can't compile Kotlin/Android here. Send me any compile errors and I'll fix them first.
