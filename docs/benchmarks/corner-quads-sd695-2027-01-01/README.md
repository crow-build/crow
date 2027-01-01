# Continuous corners from quadratics, SD695, 2027-01-01

Dragging a sheet had become slower with [continuous corners](../continuous-corners-sd695-2027-01-01/README.md). The covers in the list behind it cost it: with circular covers and everything else continuous, the render thread gets its time back. They are drawn three times per frame, on the page and in the sheet's two glass layers.

Two things made the path expensive:

- It was made of cubics. Skia turns them into quadratics again in every frame.
- Where a side is short (tab bars, buttons, text fields), Apple's curve turns inwards by up to 1.7° where two of its cubics meet. Such a path isn't convex, and Skia draws it through a multisampled atlas instead of its quick way for convex paths.

Corners are now quadratics, four each up to a radius of 48 px and six above, and always convex.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, airplane mode. Release, R8, `-m speed`. **Builds:** the branch's glass-lab with `Corners.kt` from `77b36cf2` against the branch, in the order old, new, new, old. **Method:** [instructions.sh](../../../benchmarks/glass-lab/instructions.sh) counts what the render thread executes, because times follow the phone's clocks: two 3 s runs per build, six for the sheet ([raw](instructions.jsonl)). The pages `corners` draw 150 tiles again in every frame. Frame times are from `dumpsys gfxinfo framestats` with `--ei load 60` ([raw](frames.jsonl)).

| Render thread per frame | Instructions before | After | Cycles before | After |
|---|---|---|---|---|
| 150 tiles | 11.5 M | 9.0 M | 7.5 M | 5.9 M |
| The same with circular corners | 5.9 M | 5.9 M | 5.4 M | 5.4 M |
| 150 tiles, almost pills | 3.7 M | 9.1 M | 5.3 M | 5.8 M |
| Sheet, dragged | 2.22 M | 2.06 M | 3.52 M | 3.40 M |

| Mean per frame, both runs | Render thread before | After | GPU before | After |
|---|---|---|---|---|
| 150 tiles | 6.3, 5.6 ms | 5.2, 5.0 ms | 3.8, 3.5 ms | 3.4, 3.5 ms |
| 150 tiles, almost pills | 3.2, 4.1 ms | 5.2, 5.2 ms | 5.3, 6.3 ms | 3.7, 3.6 ms |

- A continuous tile now costs about a quarter of the extra cycles it did over a circular one, and just over half of the extra instructions.
- Almost pills move work from the GPU to the render thread: the atlas took the render thread 1 to 2 ms less for 150 of them, and the GPU 1.6 to 2.7 ms more.
- The sheet wins back about 40% of the instructions its covers cost more than circular ones (1.81 M per frame with those; [all variants](variants.jsonl)). The rest is the price of a shape Android has to be given as a path.
- Most of the millisecond measured first was the GPU's clock: held steady, the sheet takes the GPU the same time with circular covers as with continuous ones (6.5 and 6.3 ms, three runs each, old build), and the render thread 0.2 ms less.

The pixels got closer to Apple's curve: along a cover's corner in a screenshot, coverage was off by 0.11 on average (root mean square; 0.26 at worst) and is now off by 0.05 (0.09).
