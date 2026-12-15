# Plan: Wi-Fi device key only when the dock asks

**Spec:** ./spec.md
**Status:** Implemented

## Approach

- `ConnectScreen` (Wi-Fi tab): the "Device key" panel is shown only when
  `keyPanel != null`. Connect runs a probe first.
- Probe: `dockClient(key, host).status()` once, with the normal poll timeout,
  then close that client. The outcome goes through a pure function:

```kotlin
sealed interface ProbeOutcome { Ok; Unauthorized; Failed(e) }
enum class KeyPrompt { NeedsKey, KeyRefused }
data class WifiConnectStep(val openSession: Boolean, val prompt: KeyPrompt?, val clearKey: Boolean)
fun wifiConnectStep(outcome: ProbeOutcome, keyHeld: Boolean): WifiConnectStep
```

  Ok and Failed open the session (Failed keeps today's Lost-and-retry);
  Unauthorized shows the panel, NeedsKey without a key, KeyRefused (and clear
  it) with one.
- The panel: steps text, Pair (`client.pair()`, unchanged), and "Enter key
  manually" revealing the 64-hex field (`keyProblem`, unchanged). After a
  successful pair the panel says "Paired" and Connect probes again.
- `DockSession`: the unsigned 401 message names the Connect screen.
- `tools/mock_dock.py --auth`: answers 401 to unsigned `/api/status` and
  `/api/cmd` so AC-4 can be walked in the web build; `/api/pair` serves a key
  while `--pairing`.

## Risks

- The probe adds one request before the session. With auth off it is a normal
  status read; unsigned, it never pets the watchdog.
