# Mount cost: E1 creation A/B (SD695, 2026-12-13)

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13, 120 Hz), battery 35.0 °C at start.
**Screen:** see the note under the table.
**Builds:** E1 `gap` release, installed as updates of `photon.bench.e1`, AOT `speed`.
- `main`: main 5fbdf1ca.
- `mountpick`: `wip/mount-pick` b8dd7cfc, the mount-cost lane cherry-picked onto `agent/crow-perf`
  (probe, Icon, ButtonBase/Style/Interaction, relative padding, lazy, layout loops + chunk culling,
  guards; NavHost and Semantics scratch scope left out).

**Method:** 1,000 rows, create mode, 25 iterations per process, 2 processes per variant per round,
4 rounds alternating main → mountpick. Raw: [e1-create-ab.jsonl](e1-create-ab.jsonl).

Per-process medians, ms:

| Round | Variant | measure+layout | draw | total |
|---|---|---|---|---|
| 1 | main | 128.9, 131.1 | 71.3, 70.3 | 206.2, 219.5 |
| 1 | mountpick | 132.4, 125.0 | 3.1, 3.0 | 141.5, 133.6 |
| 2 | main | 117.5, 178.6 | 65.0, 65.2 | 189.2, 250.0 |
| 2 | mountpick | 176.8, 111.4 | 3.0, 3.5 | 185.5, 121.0 |
| 3 | main | 56.9, 58.1 | 17.5, 17.7 | 76.5, 78.4 |
| 3 | mountpick | 51.8, 51.4 | 0.9, 0.9 | 54.9, 54.4 |
| 4 | main | 57.7, 58.3 | 17.5, 17.7 | 78.0, 78.9 |
| 4 | mountpick | 51.3, 52.2 | 0.9, 0.9 | 54.3, 55.1 |

The phone screen was locked for part of the run (E1 sends no input, and the 30-minute screen timeout
ran out while the script waited for the phone to cool); rounds 1–2 are the slow ones and most likely ran
locked. Compare within a round, and quote rounds 3–4.

## Reading it

- **Draw −95%** in every round (17.6 → 0.9 ms fast, 65–71 → 3.0–3.5 ms slow): off-screen chunks of the
  scrolled column are no longer recorded until they scroll into view.
- **Total −30%** in the stable rounds (77–79 → 54–55 ms).
- **measure+layout −11%** in the stable rounds (57–58 → 51–52 ms); lost in the noise of rounds 1–2.
- Java heap per process 2,476 → 1,620 KB median.

[e1-create-ab-throttled-lane.jsonl](e1-create-ab-throttled-lane.jsonl) is the earlier run of the
Gemini lane branch itself (880d877f) on a throttled phone (CPUs capped at 940 MHz): draw 134.9 → 6.3 ms,
total 433.8 → 289.4 ms, same shape.
