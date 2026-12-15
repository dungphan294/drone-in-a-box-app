# Plan: Safe open and close

**Spec:** ./spec.md
**Status:** Implemented

## Approach

All in `client/.../DockControls.kt`, which is already Compose-free and tested:

- `val DockStatus.roofUp get() = blockedUp` (current sensing; restored by the
  dock after a reboot with firmware 007).
- `val DockStatus.stepperParked get() = limitCcw` (GPIO10 pressed now).
- `controls()`:
  - CW/CCW: new first reason `WHY_ROOF_NOT_UP` when `!roofUp`. The
    "actuator busy" reason stays (a raw hold at the top).
  - Retract: new reason `WHY_STEPPER_NOT_PARKED` when `!stepperParked`. Order:
    stepper running, at the down switch, then not parked (with the roof down,
    "at the down switch" is the useful word).
  - No status: Extend only (plus STOP).
- `WARN_PREFIXES` already include "Blocked:", which covers the dock's two new
  refusal lines.
- `ControlScreen` already shows each `*Why` under its button; no screen change
  beyond what the strings say.
- `tools/mock_dock.py` mirrors firmware 007 (refusals, and the restored latch is
  moot: the mock does not reboot).

## Data

No new status fields: `blockedUp`, `limitCcw`, `dir`, `dutyA/B`, `stepper` are
already decoded.
