# Design: Lens, a Liquid Glass design system

Status: **draft v1** (2026-11-22); reviewed by Gemini (2026-11-23): its decisions, at the end, are binding. "Lens" is a working name; the owner picks the final one. Design goal: a new UI library (separate from Material) inspired by shadcn/ui and Apple's Human Interface Guidelines — especially Liquid Glass — building on ideas from skydoves' Cloudy, Haze, Kyant's Backdrop, and HooshOne's glass.

Two layers: a **glass engine** in core (`crow-ui`, neutral, usable by any design system, Material included) and the **Lens design system** (`crow-lens`, a design system like `crow-material3`, which stays optional).

## 1. Prior art

| | What it does well | Trade-offs for Crow |
|---|---|---|
| **HooshOne `:glass`** (the owner's) | One AGSL pass after the platform blur: rounded-rect SDF, circular lens profile at the rim, optional dome and dispersion, vibrancy, tint, lit rim; one source recording replayed by every surface; measured on a Snapdragon 695 against Kyant (holds 120 fps warm where Kyant drops to 77–110) | Needs explicit `glassSource`/`liquidGlass(backdrop)` wiring and glass outside the source; rounded rects only; static light; no merging or morphing; no adaptive label color; Compose's recomposition around it |
| **Kyant's backdrop** (and its KMP ports) | Closest look to Apple's in Compose: lens, highlight, vibrancy, layered effects | Its cost lands on the UI thread (HooshOne's lab); explicit backdrop wiring; layered effects mean extra draws |
| **Haze** (`haze-glass`, experimental) | Mature blur with progressive blur, style programs that compose (`then`), multiplatform | Glass is experimental; source/effect wiring (`hazeSource`/`hazeEffect`); blur-first design |
| **Cloudy** (skydoves) | Blur and liquid glass with a CPU fallback for old devices, multiplatform | Effect library, no design system; fallback blur is CPU work |
| **Apple Liquid Glass** (iOS 26) | The reference: lensing, specular highlights that move with the device, adaptive tint and label color over light and dark content, shapes that merge (`GlassEffectContainer` spacing) and morph (`glassEffectID`), interactive glass that swells and lights under the finger, scroll edge effects, concentric corners, Reduce Transparency fallback | Apple-only |

## 2. The glass engine (core)

### 2.1 Zero wiring
Crow UI draws everything, so a glass node knows what is beneath it: **no source modifier, no backdrop object, no "glass must not be inside the source" rule**. `Modifier.glass(style)` on any node refracts whatever the renderer drew before it inside the nearest `GlassScope` (the window by default). Implementation: the scope's content below the glass is already RenderNodes (root recording, chunks, layers); the glass node replays them by reference into its own RenderNode, clipped to its bounds plus the blur margin, then applies one effect chain. One recording, many readers (HooshOne's win), with no wiring (nobody else's).

### 2.2 The look, physically
One AGSL pass after the blur, extending HooshOne's shader:
- **Any shape** as an SDF: rounded rect with per-corner radii, capsule, circle, and Apple's **continuous corners** (squircle curvature), plus `ConcentricShape` (inner radius = outer radius − inset, computed from the container automatically, as Apple's concentric rectangles).
- **Lens profile:** refraction height and amount with a convex (squircle) profile, optional dome, chromatic **dispersion**, a **Fresnel** edge lift, an inner shadow at the rim, and a soft outer shadow.
- **Living light:** the specular highlight follows the device's tilt (rotation sensor, low-passed, off in battery saver) and the touch point, as on iOS.
- **Vibrancy and tint:** saturation and a lift of the dark parts after the blur (`GlassStyle.lift`, fitted to iOS 27.3's dark glass over nine grays and six colors: within 3 levels for chrome, 6 for panels), tint as `regular`, `clear` or a color (`tinted(accent)`), and thickness from `ultraThin` to `thick` (frosted materials) on the same shader.

### 2.3 Adaptive legibility
Glass over a light photo and over dark text must stay readable without the designer choosing. The engine samples the backdrop's luminance under each surface at low resolution (a tiny RenderNode render to a 4×4 hardware buffer, only when what's beneath changed and at most a few times a second, with hysteresis), and publishes it as a signal: the glass's tint adapts, and **`LocalGlassContentColor` flips labels and icons between light and dark**, animated, as Apple's do.

### 2.4 Merging and morphing
- `GlassGroup(spacing = 12.dp) { … }`: glass surfaces in a group render in **one pass** with a smooth-minimum SDF union, so surfaces closer than `spacing` melt into each other like liquid (Apple's `GlassEffectContainer`), and the group shares one blur (cheaper than N surfaces).
- `Modifier.glass(style, id = "compose")`: a surface whose id moves between places or shapes **morphs** (shape parameters and bounds interpolated on a spring), so a button becomes its menu or sheet, a tab's selection blob flows between tabs.

### 2.5 Interactive glass
`GlassStyle.interactive()`: on press the surface swells (about 1.1×) on a bouncy spring, brightens, and its highlight gathers under the finger; dragging stretches it elastically along the drag (a switch's thumb and a slider's knob become lenses while dragged, as in iOS 26). All in the layer phase.

### 2.6 Scroll edge effect and progressive blur
`Modifier.scrollEdgeEffect(Edge.Top)`: content scrolling under a bar fades and blurs progressively toward the edge (Apple's scroll edge effect), as a variable-blur shader over the scroller's own layer, driven by the scroll coordinator (it appears only when content is under the bar).

### 2.7 Performance, measured
- The blur runs at reduced resolution (the replayed backdrop drawn into a downscaled RenderNode, blurred, sampled back by the lens shader), which is where most blur cost goes.
- The `RenderEffect` chain is rebuilt only when size, shape or style change; scrolling changes uniforms only, in the layer phase (no recomposition exists to pay for).
- A glass lab like HooshOne's (same 400-row auto-scroll, six surfaces), comparing Lens, HooshOne, Kyant, Haze and Cloudy on the owner's phone, release builds, interleaved runs, with raw data committed. No claim ships before those numbers.

### 2.8 Fallbacks and accessibility
API 33+: full effect. API 31–32: blur, vibrancy filter, tint and rim, no lens. Older: an opaque tint and the rim. Android's high-contrast text and the app's own "Reduce transparency" setting switch to solid materials; reduce motion freezes the light and the swell.

## 3. Lens, the design system

### 3.1 A library on core's behaviors
- Components are built on core's unstyled bases (`DialogBase`, `PopupBase`, `SheetBase`, `ToggleBase`, `ScaffoldBase`, …), so behavior (focus, back, accessibility, overlays, scroll choreography) is core's and tested once.
- **A library, not copy-in** (decided 2026-11-29, after `ui-sdk.dev`): no registry and no `crow add` for components. An app that wants a different look builds its own components on the same core behaviors, which is the point of the behavior layer.
- **Variants** like shadcn's `cva`, typed: `Button(variant = Variant.Glass, size = Size.Lg)`, defined with `variants { }` on `Style` and checked by the compiler.

### 3.2 Tokens
- Semantic colors in shadcn's vocabulary (`background`, `foreground`, `muted`, `accent`, `destructive`, `border`, `ring`, …) plus Apple's label and fill hierarchy (`label`, `secondaryLabel`, `tertiaryLabel`, `fill`…), light and dark, from one accent color; all signals, so themes switch live.
- Apple's type scale (Large Title, Title 1–3, Headline, Body, Callout, Subheadline, Footnote, Caption 1–2) with dynamic type, on Android's font scaling.
- Radius scale with concentric shapes, spacing scale, and motion tokens as springs (`smooth`, `snappy`, `bouncy`, matching Apple's presets).

### 3.3 The catalogue
- **Glass chrome:** floating tab bar (capsule, minimizes on scroll through the scroll coordinator, optional accessory like a mini player), toolbar with grouped glass buttons, navigation bar with large title and scroll edge effect, search field that expands from a glass button.
- **Controls:** buttons (default, secondary, outline, ghost, link, destructive, glass, glass prominent), toggle, switch and slider with lens thumbs, segmented control with a morphing glass selection, stepper, checkbox, radio, input, OTP input, textarea, combobox, select, date and time pickers, calendar, color picker.
- **Surfaces:** sheet with detents (glass at partial heights, solid at full, as iOS 26), popover, menu that morphs from its button, context menu with a lifted preview, alert, action sheet, dialog, drawer (vaul-like), hover card, tooltip, toast (Sonner-like stack).
- **Content:** card, list and grouped list (inset grouped, as Settings), badge, avatar, skeleton, progress, accordion, collapsible, carousel, data table, sidebar, breadcrumb, pagination, resizable panels, command palette (cmdk), form fields bound to `crow-schema`.

### 3.4 Why it beats the alternatives
- **Closer to Apple:** merging, morphing, moving light, adaptive label color, interactive swell and stretch, scroll edge effects and concentric corners, none of which the Compose libraries have together.
- **Simpler:** one modifier, no source/target wiring, because the renderer is ours.
- **Cheaper:** reduced-resolution blur, one pass per group, uniforms in the layer phase, no recomposition; proven in the lab before claimed.
- **Built on tested behavior:** typed variants on core behavior that's already tested once for every design system.

## 4. Order

1. Engine v1: `Modifier.glass` with zero wiring, the shader (SDF shapes, lens, dispersion, vibrancy, tint, rim, shadow), fallbacks, headless snapshots; the glass lab.
2. Groups and morphing; interactive glass; device light; adaptive legibility.
3. Lens tokens, variants and the first components (button, tab bar, toolbar, navigation bar, sheet, menu, switch, slider, segmented control).
4. The rest of the catalogue (agents, in lanes, once the engine and tokens are fixed).

## 5. Open questions for review

1. Zero-wiring backdrops replay everything drawn before the glass in its scope: is replaying RenderNodes by reference enough for correctness (layers drawn later in the same frame, overlays, video and `SurfaceView` content that isn't in our display lists)?
2. Luminance sampling cost and latency: is a 4×4 readback a few times a second acceptable, or should label color be decided in the shader per pixel (blend modes) as Apple partly does?
3. Library and copy-in at once: worth the registry machinery, or ship the library first and `crow add` later?

## 6. Maintainer's self-review (Gemini's review pending)

Gemini couldn't be reached on 2026-11-22 (the agy CLI returned "User location is not supported"); its review replaces this section when it can run. My own pass:

1. **Zero wiring can't replay the root into itself.** A glass node drawing the scope's RenderNode would include itself (a feedback loop the renderer forbids). The backdrop is a per-frame recording of only what is *beneath* the glass in z-order: the scope's earlier siblings and its ancestors' own backgrounds, drawn by reference. To keep that cheap, nodes beneath a glass surface are promoted to layers, so the backdrop recording is a handful of `drawRenderNode` calls. A `GlassGroup` shares one backdrop.
2. **Not in our display lists:** `SurfaceView` (video, maps, camera) can't be sampled; `TextureView` can. Glass over a `SurfaceView` falls back to the frosted material, and the docs say so.
3. **Luminance:** the per-pixel part (vibrancy, tint) stays in the shader; only the *label color* decision needs a CPU value, so a 4×4 readback at most 4 times a second, only while what's beneath changes, with hysteresis, is acceptable. It runs off the UI thread through `HardwareRenderer` into an `ImageReader`.
4. **Answers:** (1) see 1 and 2; (2) see 3; (3) library only (decided 2026-11-29; see §3.1).

## 7. Built: engine v1 (2026-11-22)

- `Modifier.glass(style, shape)` with zero wiring: `GlassRegistry` records, before each frame, a backdrop per surface by walking from the root and drawing what lies beneath (`LNode.drawBeneathChild`); siblings beneath are promoted to layers so the backdrop is a few `drawRenderNode` calls, and RenderNode references keep it live while content scrolls.
- One AGSL pass after the blur (`GlassShaders`): per-corner SDF, circular lens profile with optional dome, dispersion variant, vibrancy, tint, a thin Fresnel band (a mix toward the light, so glass over white stays clear) and the lit rim; shadow from an outlined RenderNode. Android 12: blur, vibrancy, outline clip, tint and rim. Older or software: frosted fill and rim.
- `GlassStyle` presets `Regular`, `Clear`, `Frosted`, `Lens`; `GlassShadow`.
- Seen on the owner's phone (Redmi, Android 13): text and gradients bend at the rims as they scroll under; tuned there (vibrancy 1.6 → 1.25, Fresnel narrowed after a white band showed over light backgrounds). `GlassTest` covers the fallback and input pass-through.
- Fixed on the way: a weighted child of a column now fills its share of the height, as Compose's `weight` does (an empty weighted spacer measured 0).

## 8. Built: engine v2 (2026-11-22)

- **Shape sets in one pass:** every surface draws up to 8 rounded rects with a smooth union, normals from the joined field's gradient (merged shapes refract along their joined outline).
- **`GlassGroup(style, spacing)`:** members melt into neighbours closer than `spacing` (Apple's `GlassEffectContainer`), sharing one backdrop and one blur. Members move on springs, so layout changes morph; a removed member shrinks away as a ghost; a member appearing with the `id` of one that left grows out of it (`Modifier.glass(id = …)`, Apple's `glassEffectID`). Below Android 13 members draw on their own.
- **Interactive glass** (`GlassStyle(interactive = true)`): the pressed shape swells on a bouncy spring, thickens (stronger refraction), gathers a highlight under the finger and stretches toward a dragging finger; taps still reach what's clickable; a scroll that takes the touch releases it.
- **Living light:** the rim's light follows the device's tilt (gravity sensor, low-passed; off in battery saver and with animations off).
- **Continuous corners** by default (an Lp-norm corner, with circles and capsules kept round). Since 2027-01-01 its exponent and radius are fitted to the curve iOS draws, which every other shape can have too (`ContinuousCornerShape`, `Corners.kt`).
- The RuntimeShader is compiled once per surface; per frame only uniforms change and a new RenderEffect is set on the content RenderNode (a property, nothing re-recorded).
- Seen on the owner's phone: the toolbar's three pieces melted into one bar, "⋯" grew into an Edit/Share/Done capsule, two lenses flowed together, the tab bar swelled with the highlight under the finger. Fixed there: continuous corners had turned circles into rounded squares. Tests: `GlassShapesTest` (springs settle without bouncing, stable at 20 fps, ghost and id hand-off).

Known: thin seams where merged shapes meet over high-contrast content (the lens pulls deep at the neck); shadows don't merge. Next: adaptive label color, reduced-resolution blur, the glass lab against HooshOne, Kyant, Haze and Cloudy on the phone, then Lens tokens and components.

## 9. Built: Lens v1, the first components (2026-11-22)

`crow-lens`, a design system beside `crow-material3` (core never depends on it; `checkCoreIndependence` and `checkDesignSystemHygiene` cover it):

- **Tokens:** `LensTheme(dark, accent, glass)` with `LensColors` in both vocabularies (shadcn's `background`/`foreground`/`primary`/`muted`/`border`/`ring`… and Apple's backgrounds, label and fill hierarchies and system colors), all live from two signals; `LensTypography` (Apple's scale, Large Title to Caption 2); `LensRadius` with `concentric(outer, inset)` and `LensShape.Capsule` (the shape standard, 2026-12-06: text buttons Sm/Md/Lg get 11/16/22 dp corners since 2026-12-07); `LensMotion` (`smooth`, `snappy`, `bouncy`); `LensGlass` looks (`Chrome`, `Control`, `Panel`, `Lens`, `prominent(accent)`); `LensGlassAppearance` (Liquid, Frosted, Clear), the app-wide glass choice that `Lens.glass.chrome`/`.control` and every Lens bar and glass button follow.
- **Components:** `Button` (Default, Secondary, Outline, Ghost, Link, Destructive, Glass, GlassProminent × Sm/Md/Lg/IconSm/Icon/IconLg; icon-only sizes are circles, text sizes get rounded corners and never semicircle ends (as do `ToolbarTitle`, `SegmentedControl` and `Badge`; bars and fields such as `TabBar` and `SearchField` keep capsules), on core's `ButtonBase`, `ButtonDefaults.style` to customize); `Switch` (iOS geometry, the thumb turns into a glass lens while held); `SegmentedControl` (glass pill sliding on a spring); `TabBar` (floating glass capsule, sliding selection, an action button that melts into it); `Toolbar`/`ToolbarButton`/`ToolbarTitle` (glass pieces melted into one bar); `ListGroup`/`ListRow`/`IconTile` (inset grouped, Settings-style); `Card`/`CardTitle`/`CardDescription`; `Empty` (shadcn's empty state: icon, title, description, actions); `Badge`; `Menu`/`MenuItem`/`MenuDivider` (frosted glass popover); `AlertDialog` (glass alert).
- Seen on the owner's phone in light and dark (the e1 demo's "Open Lens design system"); fixed there: switch thumbs offset from center, the menu stretching to the full width. `LensTest` (5): every button variant clicks and disabled doesn't, segmented selection, switch toggling, list rows and tab bar, colors following dark mode and the accent live.

Next: icons (the icon set is planned separately), sheets with detents (after `sheet-base`), slider and stepper (after `drag-gestures`), navigation bar with a large title on the scaffold's scroll behaviors, text fields and forms (with `crow-schema`), context menu, toasts (after `overlay-queue`), command palette, date picker.

## 10. Decisions after review (Gemini, 2026-11-23)

Binding:
1. **Optimize the group shader before the lab:** analytic SDF gradients (no finite differences), a C² cubic smooth minimum with the refraction clamped where the gradient vanishes (this also fixes the neck seam), group shadows drawn in the shader, and shader variants pre-warmed off the first frame.
2. **Two blur paths:** `Regular` and `Frosted` blur a backdrop downscaled to 0.25–0.5×; `Lens` and `Clear` sample the full-resolution backdrop with no blur. `scrollEdgeEffect` blends a sharp and one or two blurred levels by an edge ramp (never a multi-tap variable blur).
3. **Nested glass depth is 1:** overlays and sheets are `GlassScope` boundaries; glass beneath glass is replayed as frosted, never as nested effects. A backdrop walk that crosses an ancestor with alpha, a non-rect clip, a color filter or a blend mode falls back to frosted.
4. **One luminance sampler per window** (a 32×64 snapshot, ≤4 Hz, only when dirty, off the UI thread), and `LocalSurfaceTone` to skip sampling where the background is known.
5. **Over a `SurfaceView`, a translucent frosted scrim** (never opaque); `TextureView` documented as the way to refract video and camera.
6. The tilt sensor runs only while a glass node is visible in a focused, resumed window, at 20–30 Hz.
7. No performance claim before the glass lab (six surfaces over a 400-row scroll, interleaved release runs against HooshOne, Kyant, Haze and Cloudy, UI and RenderThread/GPU times in Perfetto).

Accepted gap, stated plainly: below Android 12 (no platform blur) Lens draws frosted fills; Haze and Cloudy can CPU-blur there. A downscaled CPU blur for API 26–30 is a follow-up worth measuring.

## 11. Built: Lens navigation and sheets (2026-11-23)

- **Core `SheetBase` and `SheetState`** (`crow/ui/Sheet.kt`, the queued `sheet-base` done by the maintainer on `drag-gestures`): detents (`Large`, `Medium`, `Fraction`, `Height`) as anchors of an `AnchoredDraggableState`; the panel moves with a hit-testable layer-phase offset (dragging re-lays out nothing); a nested-scroll connection expands the sheet before an inner list scrolls, hands a list's leftover drag at its top to the sheet and settles by velocity; on the overlay primitive (back with a predictive sink, taps outside, focus, TalkBack); a scrim that fades with `openness`; `dismissible` and `expansion`. `SheetTest` (4): detents, drag to hide, taps outside and a non-dismissible sheet, the list handoff, back.
- **Lens `Sheet`:** iOS 26's floating glass panel inset from the edges, a grabber, solid from 60% of the way to its highest detent, clipped to its shape, content above the navigation bar.
- **Lens `NavigationBar`:** a large title that rides up and fades as content scrolls under it, a centered small title fading in, glass that fades in behind the bar, glass leading and trailing buttons (on the scaffold's `Collapsible`); `LensScaffold` wires it with a `TabBar`.
- Seen on the owner's phone in dark mode (the e1 demo's "Open Lens navigation and sheets"): the title collapsing over album art refracting in the bar's glass, the sheet at medium (glass over the dimmed screen) and large (solid). Fixed there: the sheet's content slot measured unbounded (a list inside crashed), content past the panel's corners; the demo's home screen now scrolls (merged demos outgrew it).

Fixed after: a sliver below the panel, behind the gesture bar, wasn't dimmed. The cause was the window, not the sheet: below Android 15 an app doesn't draw behind the system bars unless it asks, so core now has `Activity.enableEdgeToEdge()` (transparent bars, the cutout, bar icons following the theme, and `Window.setSystemBarIcons` for screens that differ), and the demo calls it. Not yet seen on the phone (it was disconnected); the Android 16 emulator was already edge to edge.


## 12. Built: engine v3, first part (2026-11-23, after the decisions in §10)

- **The shader (decision 1):** each shape returns its distance and its gradient analytically (the Lp-norm corner's gradient points along m^(p-1)), so a pixel evaluates the shapes once instead of five times. The union is a C² cubic smooth minimum that carries the gradient and the dome's centre with the union's exact blend weight; where the shapes' gradients cancel (deep in a neck) the lens fades out instead of flipping. The v2 seam came from the nearest shape's centre jumping and a finite-difference normal flipping in the neck; on the phone the tab bar's neck is now smooth. A very thin neck still refracts strongly (the content below shows through it), which is what the lens should do.
- **Group shadows (decision 1, done differently):** one platform shadow for the union of a group's shapes (one outline from `Path.op(UNION)`), instead of one per shape that darkened where shapes overlapped. Platform shadows, not a blur in the shader: they're lit by the window's light source, cost the lens pass nothing and need no extra margin around the surface (a shader shadow would have grown every surface's backdrop and blur area). The one difference from the glass: two shapes within the group's spacing but not touching melt in the glass, while their shadows stay two shapes (they don't overlap, so nothing darkens).
- **Two blur paths (decision 2):** clear glass and lenses (`Clear`, and `Lens`, which now has no blur) sample the sharp backdrop at full resolution; regular glass blurs the backdrop at half resolution and frosted glass (a blur of 10 dp or more) at a quarter, in a small RenderNode with its own compositing layer (so the blur runs at the layer's size), scaled back up under the lens, which still runs at full resolution (sharp edges and rim). The `scrollEdgeEffect` ramp is still to do.
- **Prewarm (decision 1):** lens shaders are compiled on a background thread once a host has glass, so later surfaces and screens don't compile on the UI thread (the very first surface may still compile its own).
- **Glass beneath glass as frost (decision 3):** every node counts the glass surfaces in its subtree (kept current through attach, detach and glass changes). A backdrop walk draws a subtree without glass by reference to its layer, as before, and replays a subtree with glass itself, never through or into its layer or a column's chunks, so the glass in it is drawn as frost (an opaque version of its tint: dark for dark glass) only in that backdrop. The first try drew every sibling by reference and baked the frost into a layer shown on screen; this is the fix. Overlays and sheets need no special boundary: a sheet's backdrop sees the tab bar as frost. Seen on the phone: a sheet over the glass tab bar, then the tab bar live again after it closed. Not done: falling back to frost when the walk crosses an ancestor with alpha (it would turn every route transition's glass to frost while the screen fades; the mismatch it fixes, siblings inside a faded ancestor drawn unfaded in the backdrop, is barely visible).
- Seen on the owner's phone (light glass demo, dark Lens navigation and sheet) and the emulator.
- **One luminance sampler per window (decision 4):** a glass surface given a `GlassTone` (`Modifier.glass(tone = …)`) has the luminance of what's beneath it sampled: the window's sampler draws the backdrops the glass already records (never the glass or what's on it, so content changing color can't feed back) into one 32×64 GPU image, an 8×8 cell per surface or group member, reads it on a background thread, mixes in the glass's tint and updates the tone. At most four times a second, and only after a glass frame was drawn (a trailing sample catches the final state without forcing a redraw). `GlassTone.prefersDarkContent` switches above 0.6 and back below 0.45, so mid-tones don't flicker. `LocalSurfaceTone` gives glass over a known background its tone without sampling. Lens's tab bar, toolbar buttons and toolbar titles use it: the theme's label while the glass agrees with the theme, the opposite color over content that contradicts it. Seen on the phone: tones updating while the Lens navigation demo scrolls (logged while testing). Not yet seen: a label actually flipping over contradicting content (the demos' chrome sits over content that matches the theme). Also on the phone: frames while idle still sample, about once a second, most likely from the tilt-driven light redrawing.
- **The tilt sensor (decision 6):** listens at 25 Hz (was about 15) and only while the host has glass and its window is attached, visible and focused: it stops behind a dialog, under the shade and in the background, and starts again on return (seen on the phone through logs of each state change).
- **The scroll edge effect (decision 2):** `Modifier.scrollEdgeEffect(edge, blur, color)`: what scrolls under a bar is shown blurred (the engine's downscaled backdrop) over the half at the edge, fading to the sharp content across the other half (a blend-mode mask on the blurred layer: two levels, never a variable blur), then the background color fading in toward the edge. Lens's `NavigationBar` uses it instead of a glass panel, as iOS 26's bars do. Fixed on the phone: the fade color read outside the theme (white band), and the effect taller than the collapsed bar (cut off into a hard line). Seen on the phone: content dissolving into the top edge, and the back button's chevron turning black over a yellow tile while the + over black stayed white (the luminance sampler at work).

## 13. Gemini's review of v3 (reviews/glass-v3-gemini.md, 2026-11-23)

Binding (v3.1, before the glass lab), with the maintainer's notes:
1. Fix the blur-scale pipeline: a node with both a compositing layer and a `RenderEffect` blurs when the layer is composited, under the parent's upscale, so at full resolution. The blur goes on an inner node inside the small layer. Check layer sizes on the device before the lab.
2. Gate backdrop recording, shadow updates and tone sampling on real changes (content beneath, scrolling, the glass moving), never on the tilt light, a touch highlight or what's drawn on the glass; freeze the light when the phone lies flat. Zero re-records and zero samples while idle.
3. A non-blocking, race-free tone sampler that shares nothing with the window's renderer and doesn't alias.
4. Group shadows from the same field as the glass (a shadow shader drawn beside the effect, no backdrop margin), matching squircles and necks; platform shadows only as the Android 12 fallback.
5. Harden the shader: no `pow(0, …)`, no normalize singularities, colors clamped before premultiplying, the backdrop's alpha kept (a translucent frost over transparent or `SurfaceView` regions, never opaque black).
6. Decision 3 amended: an ancestor's alpha keeps live glass (accepted); an ancestor's scale, rotation, color filter or blend mode is applied or falls back to frost; replay keeps layer properties (it does: replayed nodes draw through `drawTransformed`); shapes update before any backdrop is recorded; the dark-frost threshold drops to an alpha of 0x08.
7. Hold §10's decisions 2 and 7: the edge effect (done above) and items 1–6 before the lab.

### Built after the review (v3.1, 2026-11-23)

1. **Blur at its scale:** the small layer now holds an inner node that blurs, so the blur runs inside the small buffer. Checked on the phone with an HWUI trace: `crow-glass-blur` runs as a 622×203 layer under a 1244×406 surface (half), while the lens's `crow-glass` layer is full size.
2. **Only real changes:** the host counts content changes (`contentGeneration`: any node redrawn, laid out, moved or scrolled; not the host's own `invalidate`). Frames run in two passes: every surface's shapes, springs and light first, then backdrops, recorded only when that count or the surface's size changed. The effect updates for the light and highlights; the shadow only for moving shapes. The tone sampler runs only after a frame that re-recorded a backdrop or moved glass. The light holds still when the phone lies flat, and resets when it stops. Seen on the phone: 0 tone samples in 5 s idle (about 5 a second before this change).
3. **The tone sampler, rebuilt:** an asynchronous `PixelCopy` of the presented frame at an eighth of its size, measured on a background thread, results posted to the main thread unless the sampler was destroyed; nothing shared with the window's renderer, no sync on the UI thread, `inFlight` atomic and reset in a `finally`, the sampler torn down when the window detaches. It measures a 12 dp ring around each glass, not the glass, so a label switching color can't feed back. `LocalSurfaceTone` mixes in the tint and sets the tone without hysteresis.
4. **Shadows from the field:** a shadow shader shares the lens's shape functions (squircles, cubic union, necks) and is drawn as a paint shader in its own small RenderNode, re-recorded alone when shapes move, so a moving shape never re-records the glass node or its backdrop. Android 12 keeps a convex platform shadow per surface (groups don't merge there). Seen on the phone: one soft shadow under the tab bar and its melted + button, following the neck. The 12 MB of software path masks that `dumpsys gfxinfo` showed with the union-outline shadows are gone.
5. **Shader hardening:** no `pow` of 0 (p = 3 corners use `m * m` and a cube root of a clamped sum), no normalize singularities (the dome's slope vanishes at the centre), the shape loop breaks at `count`, colors clamped before premultiplying, the backdrop's alpha kept: where nothing was drawn, the glass is the style's frost at 55%, translucent.
6. **Decision 3 as amended:** glass under a scaled node draws as frost (the backdrop can't follow the scale); an ancestor's alpha keeps live glass. Replayed nodes keep their layer properties (`drawTransformed`). Shapes update before backdrops (the two passes). The dark-frost threshold is an alpha of 0x08. A lens stronger than the surface is wide widens the margin. Frost draws at most 8 shapes, like the glass.
7. **Found on the phone and fixed (from v2):** a pressed round button turned into a rounded square. Swollen past its radius, the shader stopped treating it as a circle and drew a p = 3 corner. Fully rounded shapes now stay fully rounded as they swell and stretch.

Not done: warming the GPU pipeline itself (only the shader's CPU compile is prewarmed); freeing a hidden surface's layers; color filters and blend modes on ancestors (only scale is detected). Next: Gemini's follow-up on v3.1, then the glass lab.

## 14. Gemini's follow-up on v3.1 (reviews/glass-v3.1-gemini.md, 2026-11-23)

Findings 1–3, 5, 8 and 9 of the v3 review confirmed fixed; 4, 6, 7, 10 and 11 partly. New binding decisions, and what was done the same day:
1. **PixelCopy after the frame is presented:** ✅ samples are always deferred (at least two frames, a quarter second apart), never taken from `beforeDraw`. **Validate the ring** on a dark-photo-under-bar case in the glass lab, and measure PixelCopy's cost during a 400-row scroll (open). ✅ Hosts in a dialog or popup window don't sample the activity's window; ✅ the ring is read from one `getPixels` copy, not a JNI call per pixel.
2. **The shadow shader:** ✅ premultiplied (its color uniform is unpremultiplied), ✅ masked to outside the glass (translucent frost isn't darkened from below), ✅ its node sized and placed to the shadow's bounds (the renderer's damage tracking follows a node's bounds), ✅ prewarmed with the lens shader.
3. **The scroll edge:** ✅ beneath other glass it replays its fade (no cutout around a bar over it), ✅ the tilt light no longer rebuilds its mask, ✅ its fade gradient is cached, ✅ a screen with only edges never starts the tilt sensor.
4. **Small leaks:** ✅ the frost uniform follows dark glass, ✅ glass drawn as frost records no backdrop, effect or shadow, ✅ the finger's glow updates only the effect (not the shadow, not the tone), ✅ a shape shrinking away is critically damped (no negative-size bounce). Rotation needs nothing: nodes have no rotation property yet. `LocalSurfaceTone` is still read once (a theme switch re-mounts what reads it; a live read is a follow-up).
5. Then the glass lab; GPU-pipeline prewarm and freeing hidden surfaces' layers only if its traces call for them.

## 15. Lens & Liquid Glass Design Rules (binding)

Rules distilled from on-device hardware testing for all `crow-lens` components and Liquid Glass apps:

1. **Always floating pills — never full-width bar backgrounds or blur slabs.** Top chrome (back + title, trailing actions, collapse meters) and bottom chrome (`TabBar`, floating toolbars) float directly over scrolling content in discrete Liquid Glass shapes. Never place a solid or blurred full-width rectangle behind a top bar.
2. **Shape rule — single element vs multi-element:**
   - **Small single-element controls** (a single icon button such as Back, Theme Toggle, Reset, Send, Refresh, or a compact single-value badge like `0%`): use **`CircleShape`** (`40.dp–46.dp`).
   - **Multi-element or wider glass containers** (e.g., `[← Back + Title]`, `[Logo + Title]`, grouped actions, labeled pills): use **rounded corners** from `LensRadius`, about a third of the height (44 dp → `md` 16), with continuous corners — **not** `CircleShape` and **not** circle-ended pills. Bars, fields and tracks use `LensShape.Capsule`. `LensShapeStandardTest` fails on any literal radius.
3. **Never apply `.clip(...)` on a `.glass(...)` node.** The AGSL glass shader masks its own continuous squircle outline (`coverage`) and renders its drop shadow and interactive press swell outside the node's layout bounds. Chaining `.clip(...)` on the same node crops the corners, kills the drop shadow, and cuts off interactive swell.
4. **Use reactive `() -> GlassStyle` overloads for dynamic theme/accent/material changes.** Call `Modifier.glass(style = { ... })`, `Modifier.balloonGlass(scope, style = { ... })`, and `GlassGroup(style = { ... })` whenever a glass tint, dark/light preset, or material type depends on live signals so it updates in place without remounting.
5. **Respect `GlassGroup` shared-style semantics.** All members inside a `GlassGroup` share the group's single `GlassStyle` so they merge smoothly in one pass. Do not place an independently accent-tinted (`LensGlass.prominent(...)`) pill inside a `LensGlass.Control` `GlassGroup` expecting a separate tint — render individually styled pills outside `GlassGroup`.
6. **Integrated collapsing parallax headers.** When pairing a parallax hero with a collapsible top bar, make the hero artwork itself the single `Modifier.collapsible(..., CollapseMode.Shrink)` region (fading cleanly out at full collapse) with floating glass pills over it — never two disconnected bars/cards and never a blur slab behind the collapsed pills.

## 16. The gliding lens (2026-12-27)

`TabBar` and `SegmentedControl` share one selection: a flat pill at rest that lifts into a clear lens. In the tab bar it leaves for a tab on finger-down, follows a drag, and selects on release.

- **Clear glass sees glass.** Glass with no blur replays the glass beneath it as it is. Any blur still gets the frost of §12.
- **`GlassRefraction.Outward`** bends the edge the other way: a lip shows what's just outside the lens, folded in and spread into a spectrum along the edge. Seven samples, only inside the lip.
- **`GlassStyle.diffusion`** mixes a wide blur into a nearly sharp backdrop, drawn at an eighth of the resolution. Chrome uses 70% over 20 dp: shapes stay readable, busy detail calms down.
- **`Modifier.glass(morph = …)`** scales the shape with no layout; scaling the node would turn it to frost.
- **`Modifier.drawThroughGlass`** draws something else for the lens than for the screen: the accent icons exist only inside it. Each of the two drawings keeps its own signals.
- The lens is opaque, so while it's up the bar beneath it stands still and only the lens redraws. Clipping the rows to it every frame made the drag drop more frames.
- Below Android 12 the pill does all the moving.

## 17. Motion and touch, compared with iOS 27

This section compares recordings of the same controls in an iOS 27 simulator and notes what Crow matches or changes.

- `Switch`, `Slider`, and `SegmentedControl` use one white pill thumb. It lifts into a clear lens and stretches with speed.
- `Menu` and `Popover` grow out of their button and back into it. Menu rows pick an item by holding, sliding, and releasing.
- `Sheet` is a floating card with four rounded corners at all heights. It stretches above its top detent.
- `TabBar(minimizeOnScroll)` shrinks to a circle.
- `ZoomTransition` grows a page out of its card and returns it on a pull down or swipe back. The transition is interruptible.
- Pull to refresh moves the content and fills the spinner spoke by spoke. Unlike iOS 27, refresh starts on release rather than on reaching the threshold, so a pull can be taken back.
- Glass controls have a dark version, `LensGlass.ControlDark`.
- Text buttons keep rounded corners where iOS 27 uses capsules. This differs from iOS 27 under the shape rule.
