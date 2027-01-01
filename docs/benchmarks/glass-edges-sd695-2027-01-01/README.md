# Glass edges after iOS 27, SD695, 2027-01-01

Light glass now has a hairline all the way round and a faint shade inside it. This checks what the larger shader costs. It isn't meant to make anything faster.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, airplane mode, about 32 °C. Release, R8, `-m speed`. **Builds:** glass-lab on `main` at `781e7800` against `c3c9ca13`, in the order old, new, new, old. **Method:** [repaint.sh](../../../benchmarks/glass-lab/repaint.sh): Android's own histograms (`dumpsys gfxinfo`, warm-up runs included), light mode. [Histograms](frames.jsonl).

Mean per frame, both runs:

| | GPU before | After | Whole frame before | After |
|---|---|---|---|---|
| Tab switch | 5.5, 5.5 ms | 5.9, 5.9 ms | 11.4, 11.4 ms | 12.0, 11.4 ms |
| Dragging in the tab bar | 9.1, 9.3 ms | 9.0, 8.5 ms | 13.2, 13.7 ms | 13.0, 12.5 ms |
| Sheet, dragged | see below | | 11.4, 11.9 ms | 11.1, 11.3 ms |

A tab switch takes about 0.4 ms more GPU time. Everything else is within the spread between runs. The sheet's mean GPU time is left out: a few frames in each run land in the histogram's last, open-ended bucket (4950 ms) and decide the mean. Its median is 7 and 8 ms before, 7 and 7 after.
