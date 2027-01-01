# Continuous corners, SD695, 2027-01-01

Android draws and clips circular round rectangles by a path of its own; a continuous corner is an ordinary path. This checks what that costs when everything on the screen uses one.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, airplane mode, about 33 °C. Release, R8, `-m speed`. **Builds:** glass-lab at `348b3320`, with circular corners and the glass's old curve, against the branch at `d31eecad` with every `RoundedCornerShape` in Lens and in the lab made a `ContinuousCornerShape`, in the order old, new, new, old. **Method:** [repaint.sh](../../../benchmarks/glass-lab/repaint.sh): Android's own histograms (`dumpsys gfxinfo`, warm-up runs included). [Histograms](frames.jsonl).

Mean per frame, both runs:

| | GPU before | After | Whole frame before | After |
|---|---|---|---|---|
| Scrolling a list of covers | 7.8, 8.0 ms | 7.6, 7.6 ms | 12.1, 13.0 ms | 12.2, 11.9 ms |
| A tile opening into a page | 6.2, 6.7 ms | 7.2, 6.3 ms | 10.6, 11.2 ms | 12.9, 11.1 ms |
| Sheet, dragged | median 7, 7 ms | 7, 8 ms | 10.9, 11.2 ms | 11.6, 12.2 ms |

Scrolling costs the same. One of the two runs of the opening tile was slower, the other was not. Dragging a sheet took 0.4 to 1.3 ms longer per frame in both runs; the drags skipped as many refreshes as before. Why, and what came of it: [corner-quads-sd695-2027-01-01](../corner-quads-sd695-2027-01-01/README.md).
