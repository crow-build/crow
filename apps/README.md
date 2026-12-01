# Crow Apps

Real, native Android applications built with Crow ([docs/VISION.md](../docs/VISION.md)).

## In This Repository

- **[`apps/showcase`](showcase/)** — **Crow Interactive Showcase**: reference Android app built from `crow.jsonc` exercising Crow's UI engine, `crow-lens`, `crow-material3`, `crow-symbols`, `crow-motion`, `crow-router`, `crow-query`, `crow-store`, `crow-schema`, `crow-color`, `crow-image`, `crow-media`, `crow-guide`, and `crow-inject`, used by `checkBuildParity` and hot-reload benchmarks.
- **[`apps/raven`](raven/)** — **Raven (in progress)**: native Android AI client and on-device agent following [docs/APP-STRUCTURE.md](../docs/APP-STRUCTURE.md), with `crow-store` persistence, `AndroidKeyStore`-backed secret storage, `crow-inject` `@AppGraph`, and `crow-lens` chrome.

## Planned Flagship Apps (Phase 3)

1. **Raven R2+ (On-Device Agent)** — Expands `apps/raven` with durable event-driven ravens, streaming markdown/code, and generative UI ([docs/proposal/RAVEN.md](../docs/proposal/RAVEN.md)).
2. **X-Class Native Social Client** — Mixed-media social client targeting 120 Hz `LazyColumn` scrolling, `crow-media` inline video → shared-element fullscreen → Picture-in-Picture, shared-element photo lightbox, `HorizontalPager` carousels, and floating glass chrome.
