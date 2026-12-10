# Counter-steer rework — round 2 (log 2026-12-10)

Zips are cumulative per round. Paste the newest zip over the repo. Scope: Counter-steer only.

## Findings (244 s log, Counter-steer only)
- Hands-off while latched: wheel output averaged **0.52**; in the "decaying" state still **0.37**, of which the assist's own `kff x beta x scale` was **0.26**. The stick part was centring; the assist term was holding the wheel on (drift-assist feel).
- `cs_assist_scale` only reached ~0.77 on average: fade speed 0.8/s, fade started only after the 250 ms hold, and it snapped back to 1.0 whenever the stick was touched.
- Total delay before any centring: tap gap 180 ms + hold 250 ms = ~430 ms. You pushed decay rate to 6 and hold to 0 mid-session and it still felt slow, because of the assist term above.
- Game deadzone/gain model is healthy (dz 0.23, gain 1.29, error 0.015). Not the cause.
- Guard active 9 % of latched time. Not the cause.

## Section 1 — Fast recentre (DONE, this zip)
- `assist/CsIdleDecay.kt`: assist term fades from the instant of release (not after the hold); regains at 6/s on re-grab; decay speed cap 10/s; assist fade cap 12/s.
- `assist/AssistTuning.kt`: new defaults — hold 60 ms (was 250), self-centre 4.0/s (1.5), curve 30 % (50), assist kept hands-off 10 % (35), assist fade 5/s (0.8), re-grab 60 ms (80), tap gap 110 ms (180), lift response 10/s (6), centre threshold 5 %. `csTuneVersion` = 2: presets saved earlier get these values once; later slider changes are kept.
- `ui/AssistPanels.kt`: self-centre slider up to 10/s, assist fade up to 12/s.
- `test/.../CsIdleDecayTest.kt`: fade-on-release test, old-preset migration test.

Expected: hands-off wheel centred in ~0.3 s instead of ~1.5 s+; assist term ≤10 % hands-off.

## Section 2 — Catch-only assist term (DONE, this zip; includes section 1)
Problem: `kff x beta` was always added on top of your stick, so any held drift got extra wheel (drift-assist feel).
- `assist/CsIntent.kt`: `catchGate()` — assist term is `base` (30 %) in a steady drift. Full term comes in when slip angle is opening (> ~0.2 rad/s, full at 0.8) or the slide is deep (> ~29°, full at ~46°). Opens at 30/s, closes at 2.5/s.
- `assist/AssistController.kt`: Counter-steer term = `kff x beta x idle-scale x catchGate`.
- `assist/AssistTuning.kt` + `ui/AssistPanels.kt`: sliders **Assist always-on share** (0–100 %, default 30; 100 % = old always-on) and **Catch sensitivity** (0.5–3, default 1; higher = full catch earlier).
- `assist/TelemetryLogger.kt`: new columns `cs_catch_gate, cs_set_catch_base, cs_set_catch_sens` (100 columns now).
- `tools/analyze_log.py`: hands-off summary (mean output, catch gate, assist scale).
- Tests: new gate test in `CsIntentTest`; two controller tests pinned to `csCatchBase = 1f` so they still check the full term.

Tuning: car spins when hands-off or in a steady slide → raise *Assist always-on share* or *Catch sensitivity*. Still feels like it steers for you → lower *Assist always-on share*.

## Section 3 — Partly eased stick (DONE, this zip; includes sections 1–2)
Problem: smart taps treated any stick below a fixed 15 % as "between taps" and held the wheel there, while idle decay used 5 %. A stick eased to 5–15 % was held, then stranded instead of following down or recentring.
- `assist/CsIntent.kt`: between-taps zone now = idle-decay *Centre threshold* + 4 % (min 8 %), so both agree. Settling between taps is 0.5 x *Lift response* (was 0.25 x), so the wheel drops to the tap level twice as fast.
- `test/.../CsIntentTest.kt`: eased-to-small-value test.

## To do
- **Section 4 — Verify with a new log.** Drive Counter-steer only with this build, send the CSV. Run `python tools/analyze_log.py <log>`; targets: hands-off mean output < 0.15 after 0.4 s, no new spins, guard active < 10 % of latched time. Then retune defaults from it.
