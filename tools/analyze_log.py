#!/usr/bin/env python3
"""DriftMode log analyser. Usage: python tools/analyze_log.py driftmode_telemetry_XXXX.csv [last_seconds]

Prints: mode / style / settings changes with the values that changed, likely wall hits (from g-forces
when the log has them, otherwise from sudden speed loss), and how the game's own steering position
responded to what the app sent (game deadzone, gain, delay). Works on old (v1) and new (v2) logs.
"""
import sys
import numpy as np
import pandas as pd

STYLES = {0: "ANGLE_HOLD", 1: "COUNTERSTEER_ONLY"}
SETTING_COLS = ["assist_style", "strength", "smoothness", "kff", "kp", "kd", "engage_deg", "max_angle_deg",
                "max_lock", "stick_deadzone", "output_scale", "output_gamma", "output_inner_dz"]
# later sections append counter-steer / idle-decay settings; any column starting with cs_ is treated as a setting
def setting_cols(d):
    return [c for c in d.columns if c in SETTING_COLS or c.startswith("cs_set_")]

def main():
    path = sys.argv[1]
    last = float(sys.argv[2]) if len(sys.argv) > 2 else None
    d = pd.read_csv(path)
    d["t"] = (d.time_ms - d.time_ms.iloc[0]) / 1000.0
    dur = d.t.iloc[-1]
    print(f"rows {len(d)}  duration {dur:.1f}s  ({dur/60:.1f} min)  v2 columns: {'g_lat' in d.columns}")
    if last:
        d = d[d.t >= dur - last]
        print(f"-- analysing last {last:.0f}s only")

    # ---- timeline of mode / settings changes ----
    print("\n== Timeline ==")
    print(f"{d.t.iloc[0]:8.1f}s  start: mode={'ASSIST' if d.assist_mode.iloc[0] else 'HOLD_WHEEL'}")
    mc = d.assist_mode.diff().fillna(0) != 0
    events = [(r.t, f"mode -> {'ASSIST' if r.assist_mode else 'HOLD_WHEEL'}") for r in d[mc].itertuples()]
    scols = setting_cols(d)
    if "settings_changed" in d.columns:
        prev = d.iloc[0]
        print("          initial settings: " + ", ".join(
            f"{c}={STYLES.get(int(prev[c]), prev[c]) if c == 'assist_style' else round(prev[c], 3)}" for c in scols))
        for idx in d.index[d.settings_changed == 1][1:] if d.settings_changed.iloc[0] == 1 else d.index[d.settings_changed == 1]:
            row = d.loc[idx]
            diffs = []
            for c in scols:
                if abs(row[c] - prev[c]) > 1e-6:
                    if c == "assist_style":
                        diffs.append(f"style {STYLES.get(int(prev[c]))} -> {STYLES.get(int(row[c]))}")
                    else:
                        diffs.append(f"{c} {prev[c]:.3f} -> {row[c]:.3f}")
            events.append((row.t, "settings: " + (", ".join(diffs) or "(non-assist setting)")))
            prev = row
    else:
        print("          (v1 log: settings not recorded)")
    for t, e in sorted(events):
        print(f"{t:8.1f}s  {e}")

    # ---- impacts ----
    print("\n== Likely wall / contact hits ==")
    t = d.t.values
    hits = []
    if "g_horiz" in d.columns and d.g_horiz.abs().max() > 0:
        idx = np.where(d.impact.values == 1)[0]
    else:
        print("(no g-force columns: inferring from speed loss > 6 m/s in 0.25 s, may include rewinds)")
        s = d.speed_ms.values
        n = 62
        idx = np.where(s[n:] - s[:-n] < -6)[0] if len(s) > n else np.array([], int)
    last_t = -99
    for i in idx:
        if t[i] - last_t > 2:
            hits.append(i)
            last_t = t[i]
    for i in hits:
        r = d.iloc[i]
        # what the app/stick/game were doing 0.5 s before
        j = max(0, i - 125)
        p = d.iloc[j]
        g = f" g={r.g_horiz:.1f}" if "g_horiz" in d.columns else ""
        print(f"{r.t:8.1f}s{g} spd {r.speed_ms:4.1f} | 0.5s before: beta {np.degrees(p.beta_rad):6.1f}deg "
              f"stick {p.raw_stick:+.2f} sent {p.xbox_steer_out:+.2f} game {p.steer/127:+.2f} "
              f"a {p.a:.2f} latched {int(p.latched)}")
    print(f"total: {len(hits)}")

    # ---- game steering response ----
    print("\n== In-game steering vs what the app sent (ASSIST, moving) ==")
    m = d[(d.assist_mode == 1) & (d.speed_ms > 3)]
    if len(m) > 500:
        best, lag = -1, 0
        for L in range(0, 40):
            c = np.corrcoef(m.xbox_steer_out.values[:len(m) - L], m.steer.values[L:] / 127)[0, 1]
            if c > best:
                best, lag = c, L
        print(f"best delay {lag} ticks (~{lag*4} ms at 250 Hz), corr {best:.3f}")
        x = m.xbox_steer_out.values[:len(m) - lag]
        g = m.steer.values[lag:] / 127 * np.sign(x)
        tab = pd.Series(g).groupby(pd.cut(np.abs(x), np.arange(0, 1.01, 0.1))).median()
        for k, v in tab.items():
            print(f"  sent {k}: game {v:.2f}")
        dz = np.abs(x)[(np.abs(x) > 0.05) & (np.abs(g) < 0.01)]
        if len(dz):
            print(f"  game ignores sent values up to ~{np.percentile(dz, 95):.2f} (game-side deadzone)")
    lat = d[(d.assist_mode == 1) & (d.latched == 1)]
    if len(lat):
        c = lat[lat.raw_stick.abs() < 0.1]
        print(f"\nLatched & stick centred: {len(c)/250:.0f}s, mean |sent| {c.xbox_steer_out.abs().mean():.2f}, "
              f"time game steer==0: {100*(c.steer == 0).mean():.0f}%")
    game_feedback_summary(d)

def intent_summary(m):
    if "cs_intent" not in m.columns or not len(m):
        return
    hz = 250
    tv = lambda z: np.abs(np.diff(z.values)).sum()
    print(f"taps: stick movement {tv(m.raw_deadzoned_stick):.0f} -> intent {tv(m.cs_intent):.0f}, "
          f"tap-hold {(m.cs_tap_holding == 1).sum()/hz:.1f}s, guard active {(m.cs_guard_active == 1).sum()/hz:.1f}s")


def game_feedback_summary(d):
    if "gs_gain" not in d.columns:
        return
    m = d[(d.assist_mode == 1) & (d.get("assist_style", 0) == 1)]
    if not len(m):
        return
    print("\n== Counter-steer game-steer feedback ==")
    last = m.iloc[-1]
    print(f"learned deadzone {last.gs_deadzone:.3f}  gain {last.gs_gain:.3f}  conf {last.gs_conf:.2f}  "
          f"steer telemetry alive {int(last.gs_alive)}")
    w = m[(m.gs_wanted_at_pkt.abs() > 0.05) & (m.gs_conf > 0.9)]
    if len(w):
        err = (w.gs_wanted_at_pkt - w.game_steer_norm)
        print(f"wanted vs actual in-game steer: mean |err| {err.abs().mean():.3f}, "
              f"trim range {w.gs_trim.min():+.2f}..{w.gs_trim.max():+.2f}")
    intent_summary(m)
    if "cs_idle_state" in m.columns:
        hz = 250
        st = m.cs_idle_state
        print(f"idle decay: hold {(st == 1).sum()/hz:.1f}s, decaying {(st == 2).sum()/hz:.1f}s, "
              f"re-grab {(st == 3).sum()/hz:.1f}s, let-goes {int(((st == 1) & (st.shift() != 1) & (st.shift() != 2)).sum())}")


if __name__ == "__main__":
    main()


def hands_off_report(path):
    """Round 2: how fast the wheel recentres hands-off, and how much the assist term is steering."""
    import pandas as pd
    d = pd.read_csv(path)
    m = d[(d.latched == 1) & (d.assist_mode == 1)]
    h = m[m.raw_deadzoned_stick.abs() < 0.05]
    if not len(h):
        return
    print("\n== Hands-off (latched, stick centred) ==")
    print(f"mean |output| {h.assist_out.abs().mean():.2f} | mean |sent| {h.sent_to_xbox.abs().mean():.2f}")
    if "cs_catch_gate" in h.columns:
        print(f"catch gate mean {h.cs_catch_gate.mean():.2f}  (base {h.cs_set_catch_base.mean():.2f}); "
              f"time gate > 0.8: {(h.cs_catch_gate > 0.8).mean() * 100:.0f}%")
    print(f"assist scale mean {h.cs_assist_scale.mean():.2f}")


if __name__ == "__main__":
    import sys
    if len(sys.argv) > 1:
        hands_off_report(sys.argv[1])
