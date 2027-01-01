# Dark glass's lift, SD695, 2027-01-01

`GlassStyle.lift` adds one multiplication per pixel to the glass shaders, in light and dark. This checks what it costs.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, airplane mode, about 32 °C. Release, R8, `-m speed`. **Builds:** glass-lab at `706cb041` against the branch with the lift, before the edge changes that followed it (those change uniforms, not the work per pixel), in the order old, new, new, old. **Method:** [repaint.sh](../../../benchmarks/glass-lab/repaint.sh): Android's own histograms (`dumpsys gfxinfo`, warm-up runs included), light theme. [Histograms](frames.jsonl).

Mean per frame, both runs:

| | GPU before | After | Whole frame before | After |
|---|---|---|---|---|
| Switching tabs | 5.7, 5.6 ms | 5.7, 5.7 ms | 11.3, 11.2 ms | 11.5, 11.4 ms |
| Dragging along the tab bar | 8.6, 8.5 ms | 8.5, 8.5 ms | 12.8, 12.7 ms | 12.7, 13.2 ms |
| Sheet, dragged | median 8, 7 ms | 8, 7 ms | 12.0, 11.4 ms | 12.2, 12.1 ms |

No difference beyond what two runs of the same build differ by.
