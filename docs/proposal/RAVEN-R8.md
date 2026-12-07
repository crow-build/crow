# Raven R8: Phone Body

Status: design proposal (work in progress), 2026-12-07. Covers [RAVEN.md](RAVEN.md) slice R8 ("Phone body": notification read and reply, sensitive-input filtering and quarantined Q-LLM triage, the assistant role, intent tools, Android runtime-permission tools and the phone-pool grant flow, and raven-to-raven inbox messaging). Builds on R6's `AgentHost` and `AgentNotifier` ([RAVEN-R6.md](RAVEN-R6.md)), R7's capabilities, scopes, provenance, always-ask biometrics, and privacy receipts ([RAVEN-R7.md](RAVEN-R7.md)), and `crow-system` ([SYSTEM.md](SYSTEM.md)).

## 1. Ownership, layering, threading, and open R6/R7 device findings

*(In progress — module boundaries across `crow-agent`, `crow-system`, `crow-agent-android`, `crow-agent-ui`, `crow-lens-agent`, `crow-codegen`/`crow-build`/`build-logic`, and `apps/raven`; disposition of the three 2026-12-07 real-phone findings.)*

## 2. Sensitive-input filter and quarantined reader (Q-LLM)

*(In progress — deterministic `SensitiveContentFilter` before WAL/model/receipt, and CaMeL-style `QuarantinedReader` de-tainting strictly into bounded non-instruction types.)*

## 3. Notification read and reply

*(In progress — `NotificationListenerService` placement, per-app allow list, default off, notification fields and retention, `Provenance.Untrusted`, Q-LLM triage, and `RemoteInput` inline reply.)*

## 4. The assistant role and screen context

*(In progress — `ROLE_ASSISTANT` / `VoiceInteractionService`, long-press power/home flow, `AssistStructure` vs screenshot scope and tainting.)*

## 5. Intent tools

*(In progress — alarms, timers, calendar insert, email/share, dial vs call, maps, open app, settings pages; capabilities, scopes, always-ask + biometrics, result handling.)*

## 6. Runtime-permission tools and phone-pool grant flow

*(In progress — location, contacts, calendar read vs write split; `Permissions.openAppSettings()`, approval-card Grant button, and Phone Pool chips.)*

## 7. Raven-to-raven inbox messaging

*(In progress — placement decision, `send_to_raven` tool vs deferral, untrusted cross-raven boundary, loop/depth caps.)*

## 8. Threat model and concrete attack walk-throughs

*(In progress — prompt injection via notifications, calendar/contact fields, screen text, and cross-raven relays; exfiltration paths; step-by-step walk-throughs showing exact harness enforcement.)*

## 9. Testing and real-phone verification (including MIUI quirks)

*(In progress — pure-JVM fake/property/injection tests, Robolectric SDK matrix, real-phone verification scripts, and MIUI notification-listener/assistant/background quirks.)*

## 10. Slices

*(In progress — review-sized slices R8a1, R8a2, ... separating core modules from `apps/raven`, with dependencies and done-criteria.)*

## 11. Core gaps (by slice)

*(In progress — exact Kotlin types, method signatures, and `crow.jsonc` manifest additions.)*

## 12. Out of scope (waits for R9+)

*(In progress — deferred capabilities, screenshot OCR, accessibility automation, browser, gen-UI.)*

## 13. Open questions for the founder

*(In progress — concise decisions with recommendations.)*
