# Lens motion on the SD695, 2027-01-01

What can be seen of an animation is a refresh on which the display got no new frame. This counts those, for every animation on glass-lab's Components pages.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, 34–36 °C. Release, R8, `-m speed`. **Method:** [motion.sh](../../../benchmarks/glass-lab/motion.sh) taps and swipes on the phone itself and records SurfaceFlinger's frame timeline alone, with no `gfx` trace ([why](../glass-lab-sd695-2026-12-27/README.md)). Each action first runs four times unrecorded, because an install empties the shader cache. [motion.py](../../../benchmarks/glass-lab/motion.py) counts gaps of 12.5–100 ms between two frames of the app. [Every action](actions.csv), [every gap](gaps.csv).

## Before and after

`main` at `87ae0072` against this change, three rounds each in the order old, new, new, old, old, new. Skipped refreshes per action, leaving out the last 80 ms, where a spring barely moves. The ranges are the rounds' averages.

| | Before | After |
|---|---|---|
| **Sheet dragged from half to full height** | 18.4 (18.0–19.3) | **5.9** (5.7–6.3) |
| Menu opens | 5.0 (3.0–7.5) | 3.3 (2.2–4.8) |
| Menu closes | 2.5 (2.2–2.8) | 1.6 (1.0–2.5) |
| Tab switch | 2.5 (2.0–3.3) | 1.9 (1.7–2.3) |
| Sheet opens | 2.3 (1.3–3.0) | 2.6 (2.3–3.0) |

Only the sheet drag is far outside the spread between rounds. The ranges for menus overlap.

Dragging a sheet shut didn't change. Counting the end too it has 10.8 gaps before and 11.3 after, of which 4.2 and 3.7 are late frames, under the finger. In the rest the app had nothing new to draw.

What changed:

- **Glass layers end where the drawn shape does.** A sheet at half height is a panel as tall as the full one, moved down. Its glass was drawn and blurred to the bottom of the panel, below the window.
- **The card fades in over whole glass.** Before, the glass faded out as the card faded in, so the page showed sharp through both halfway up. The card is opaque from 60% of the way, and the glass is then off.
- **The tone is read at rest.** Glass that picks light or dark content copies the screen to measure it, about 10 ms on the render thread. That happened 34 ms after an animation started and every 250 ms after. It now waits until the glass stops.

## Everything else, after the change

One round, 2 to 6 repeats each, so a guide and not a comparison.

| Skipped per action | |
|---|---|
| None | Row swipe (one in 8), shrinking tab bar when scrolling down, list fling down |
| Under 1 | `animateText`, `blurReplace`, symbol replace, `sharedBounds`, `ZoomTransition` in and out, popover, slider, segmented control, switch, pull to refresh, tab bar growing back, list fling up |
| 1 to 2.5 | Alert, sheet closing |

## What is left

- **The whole window is drawn again on every frame**, because Crow records its root view each time. Warm menus need 1–3 ms on the UI thread and 5–8 ms on the render thread of an 8.3 ms frame, so a slow GPU clock is enough to miss one. Since fixed for small animations ([what it saved](../repaint-sd695-2027-01-01/README.md)), then for tabs and sheets ([and there](../glass-frames-sd695-2027-01-01/README.md)).
- **Shaders compile during first use.** In a traced run right after an install, four menus compiled 42 shader variants at about 12 ms each. After eight unrecorded openings and closings there were still 4.

## Not covered

- No comparison with iOS or Compose: these are Crow's own numbers.
- Taps and swipes come from `input`, not a finger, and nothing here measures the delay between touch and picture.
- One phone, light theme only.
