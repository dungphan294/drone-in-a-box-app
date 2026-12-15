#!/usr/bin/env python3
"""A stand-in for the dock's webserver, for running the app without the board.

Mirrors drone-in-a-box firmware/drone_box at cd4adef ("Add limit stops and
roof-up detection") with the auth check off (DOCK_REQUIRE_AUTH 0): the same
endpoints, the same status JSON, the same refusals and messages, and the same
timing -- including the dead-man, which stops both motors 1.5 s after the
last /api/status poll.

There is no position control. The mock simulates the mechanism instead, so the
ends happen by themselves: the roof takes ROOF_TRAVEL_MS at 100 % to go from
the down switch to the top, where the actuator's own switch cuts the motor and
the current drops; the stepper has a switch at each end of STEPPER_SPAN steps.

    python3 tools/mock_dock.py                 # http://0.0.0.0:8000
    python3 tools/mock_dock.py --port 8001 --pairing
    python3 tools/mock_dock.py --auth --pairing # signing on (DOCK_REQUIRE_AUTH 1)

It also mirrors firmware spec 007, the open/close interlock: the stepper only
with the roof up (current sensing), closing only with the stepper parked at its
CCW switch (GPIO10). The roof starts down and the stepper parked.

Mock-only controls, for states that are hard to reach by driving:

    POST /mock/press?sw=actuator|ccw|cw        hold a switch pressed
    POST /mock/release?sw=actuator|ccw|cw      let it go
    POST /mock/fault                            IS high: the driver-fault stop

Reach it from:
    desktop / iOS simulator   localhost:8000
    Android emulator          10.0.2.2:8000
    browser                   DOCK_URL=http://localhost:8000 ./gradlew :webApp:wasmJsBrowserDevelopmentRun

Like the firmware it sends no CORS headers -- adding them here would hide the
problem the web build has to solve against the real dock.
"""

import argparse
import base64
import binascii
import hashlib
import hmac
import json
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

# From board_config.h.
SPEED_MIN_PCT = 50
DUTY_FULL_SCALE = 1 << 8
SESSION_TIMEOUT_MS = 1500
ROOF_UP_MS = 10_000
ROOF_UP_MARGIN_PCT = 20
ROOF_UP_BLANK_MS = 500
ROOF_UP_RUN_MA = 600
ROOF_UP_STOP_MA = 250
ROOF_UP_SETTLE_MS = 300
STEPPER_RPM = 200
STEPPER_STEPS_PER_REV = 200
STEPS_PER_S = STEPPER_RPM * STEPPER_STEPS_PER_REV / 60
SENSE_OHMS = 680
K_ILIS = 8500
SCAN_MS = 2500

# The mock's own mechanism.
ROOF_TRAVEL_MS = 9_000          # a little under ROOF_UP_MS, so the current drop wins
RUN_MA = 900
TOP_MA = 40                     # built-in switch open: almost nothing flows
STEPPER_SPAN = 8_000            # steps between the two stepper switches: 12 s end to end

NETWORKS = [
    {"ssid": "Operator hotspot", "rssi": -48, "open": False, "auth": "WPA2"},
    {"ssid": "Hangar", "rssi": -63, "open": False, "auth": "WPA2/WPA3"},
    {"ssid": "Guest", "rssi": -74, "open": True, "auth": "OPEN"},
    {"ssid": "far-away-ap", "rssi": -86, "open": False, "auth": "WPA"},
]

# Motions, as command_motion() names them.
UP, DOWN, CW, CCW = "up", "down", "cw", "ccw"
# Which motion each switch guards, and its name in messages.
GUARDS = {"actuator": DOWN, "ccw": CCW, "cw": CW}
SWITCH_NAME = {"actuator": "actuator", "ccw": "stepper-ccw", "cw": "stepper-cw"}
OPPOSITE = {UP: DOWN, DOWN: UP, CW: CCW, CCW: CW}


def speed_clamp(pct):
    return max(SPEED_MIN_PCT, min(100, pct))


def speed_to_duty(pct):
    d = speed_clamp(pct) * (DUTY_FULL_SCALE - 1) // 100
    return DUTY_FULL_SCALE if d >= DUTY_FULL_SCALE - 1 else d


def motion_of(c):
    return {"e": UP, "A": UP, "r": DOWN, "B": DOWN, "c": CW, "w": CCW}.get(c)


class Dock:
    def __init__(self, pairing, auth=False):
        self.lock = threading.Lock()
        # actuator
        self.dir = "s"
        self.raw = None                 # "A" / "B" while a raw hold is on
        self.speed = 100
        self.slow_decay = True
        self.roof = 0.0                 # 0 = at the down switch, 1 = at the top
        self.up_deadline = None         # roof-up timer fallback
        self.drive_started = 0.0        # for the current-sense blanking
        self.low_since = None
        self.seen_running = False
        self.fault = False
        # stepper
        self.stepper = False
        self.stepper_dir = "cw"
        self.steps = 0.0
        self.angle = 0                  # parked at its CCW switch (GPIO10)
        # limits
        self.forced = set()             # switches held by /mock/press
        self.latched = set()            # motions stopped by their switch
        # the rest
        self.event = "ready"
        self.last = time.monotonic()
        self.last_poll = time.monotonic()
        self.armed = False
        self.key = secrets.token_bytes(32)
        self.pairing = pairing
        self.sta = None
        self.nonce = 0
        self.auth = auth

    # -- webserver.c authorize(), with DOCK_REQUIRE_AUTH 1 ------------------------
    def authorized(self, method, path, query, headers):
        if not self.auth:
            return True
        try:
            n = int(headers.get("X-Dock-Nonce", ""))
            sig = base64.b64decode(headers.get("X-Dock-Sig", ""), validate=True)
        except (ValueError, binascii.Error):
            return False
        if not (self.nonce < n <= self.nonce + 1_000_000):
            return False
        def field(b):
            return str(len(b)).encode() + b":" + b
        canonical = b"".join(field(x.encode()) for x in (method, path, query, str(n)))
        good = hmac.new(self.key, canonical, hashlib.sha256).digest()
        if not hmac.compare_digest(good, sig):
            return False
        self.nonce = n
        return True

    # -- what the pins read ----------------------------------------------------
    def pressed(self, sw):
        if sw in self.forced:
            return True
        if sw == "actuator":
            return self.roof <= 0.0
        if sw == "ccw":
            return self.angle <= 0
        return self.angle >= STEPPER_SPAN

    def actuator_motion(self):
        if self.raw:
            return motion_of(self.raw)
        return motion_of(self.dir)

    def duty(self):
        if self.raw == "A":
            return DUTY_FULL_SCALE, 0
        if self.raw == "B":
            return 0, DUTY_FULL_SCALE
        d = speed_to_duty(self.speed)
        if self.dir == "s":
            return 0, 0
        if self.slow_decay:
            return (DUTY_FULL_SCALE, DUTY_FULL_SCALE - d) if self.dir == "e" else (DUTY_FULL_SCALE - d, DUTY_FULL_SCALE)
        return (d, 0) if self.dir == "e" else (0, d)

    def busy(self):
        return self.duty() != (0, 0)

    def current_ma(self):
        m = self.actuator_motion()
        if m != UP:
            return 0                    # R_IS only reports the roof-up drive
        if self.fault:
            return 0
        return TOP_MA if self.roof >= 1.0 else int(RUN_MA * (70 + 30 * speed_clamp(self.speed) / 100) / 100)

    def is_mv(self):
        if self.fault:
            return 2400
        return self.current_ma() * SENSE_OHMS // K_ILIS

    # -- actuator / stepper ----------------------------------------------------
    def actuator_set(self, d):
        self.raw = None
        self.dir = d
        self.low_since = None
        self.seen_running = False
        self.drive_started = time.monotonic()
        if d == "e":
            self.arm_up_timer()
        else:
            self.up_deadline = None

    def arm_up_timer(self):
        ms = ROOF_UP_MS * 100 // speed_clamp(self.speed) * (100 + ROOF_UP_MARGIN_PCT) // 100
        self.up_deadline = time.monotonic() + ms / 1000
        self.up_ms = ms

    def stop_actuator(self, text):
        self.raw = None
        self.dir = "s"
        self.up_deadline = None
        self.event = text
        print(text)

    def describe_motor(self):
        a, b = self.duty()
        return f"Direction: {self.dir}, speed: {self.speed}%  [A={a} B={b}]"

    def dir_name(self, d):
        return "clockwise" if d == "cw" else "counter-clockwise"

    def describe_stepper(self):
        if not self.stepper:
            return "Stepper: off"
        return f"Stepper: on {self.dir_name(self.stepper_dir)}, {STEPPER_RPM} rpm, {int(self.steps)} steps"

    def motion_started(self, m):
        # Moving the other way releases the latch of the switch on this side.
        if m:
            self.latched.discard(OPPOSITE[m])

    # -- the simulation: limit task, current task, timers, dead-man -------------
    def tick(self):
        now = time.monotonic()
        dt = now - self.last
        self.last = now

        m = self.actuator_motion()
        if m and not self.fault:
            rate = (speed_clamp(self.speed) if not self.raw else 100) / 100 / (ROOF_TRAVEL_MS / 1000)
            self.roof = min(1.0, self.roof + rate * dt) if m == UP else max(0.0, self.roof - rate * dt)
        if self.stepper:
            self.steps += STEPS_PER_S * dt
            self.angle += STEPS_PER_S * dt * (1 if self.stepper_dir == "cw" else -1)

        # Limit switches stop the motion they guard.
        if m == DOWN and self.pressed("actuator"):
            self.latched.add(DOWN)
            self.stop_actuator("Limit: actuator switch pressed -- actuator stopped")
        if self.stepper:
            sm = CW if self.stepper_dir == "cw" else CCW
            sw = "cw" if sm == CW else "ccw"
            if self.pressed(sw):
                self.latched.add(sm)
                self.stepper = False
                self.event = f"Limit: {SWITCH_NAME[sw]} switch pressed -- stepper stopped"
                print(self.event)

        # Roof-up from current (spec 004).
        if self.actuator_motion() == UP:
            if self.is_mv() >= 2000:
                self.stop_actuator("Driver fault (IS high) -- actuator stopped")
            elif (now - self.drive_started) * 1000 >= ROOF_UP_BLANK_MS:
                ma = self.current_ma()
                if ma >= ROOF_UP_RUN_MA:
                    self.seen_running = True
                    self.low_since = None
                elif ma < ROOF_UP_STOP_MA and self.seen_running:
                    self.low_since = self.low_since or now
                    if (now - self.low_since) * 1000 >= ROOF_UP_SETTLE_MS:
                        self.latched.add(UP)
                        self.stop_actuator("Limit: roof up (current dropped) -- actuator stopped")
        if self.up_deadline and now >= self.up_deadline and self.actuator_motion() == UP:
            self.stop_actuator(f"Up: auto-stop after {self.up_ms} ms -- roof assumed up, actuator stopped")

        # The dead-man covers both motors.
        if self.armed and (self.busy() or self.stepper) and (now - self.last_poll) * 1000 > SESSION_TIMEOUT_MS:
            self.armed = False
            self.stepper = False
            self.stop_actuator("web client stopped responding")
            print("STOP: web client stopped responding")

    def refused_by_limit(self, c):
        m = motion_of(c)
        if not m:
            return None
        if m == UP:
            if UP in self.latched:
                return "Blocked: roof-up reached -- retract (r) to move off it"
            return None
        sw = {DOWN: "actuator", CCW: "ccw", CW: "cw"}[m]
        if m in self.latched or self.pressed(sw):
            hint = "extend (e)" if sw == "actuator" else "turn the other way"
            return f"Blocked: {SWITCH_NAME[sw]} limit reached -- {hint} to move off it"
        return None

    def refused_by_interlock(self, c):
        # Firmware spec 007: after the limits, like refused_by_interlock().
        m = motion_of(c)
        if m in (CW, CCW) and UP not in self.latched:
            return "Blocked: roof not up -- extend until current sensing sees the top"
        if m == DOWN and not self.pressed("ccw"):
            return "Blocked: stepper not parked -- turn CCW (w) until the GPIO10 switch stops it"
        return None

    # -- controller_handle() ---------------------------------------------------
    def handle(self, c):
        if c not in "ersABcwfd" and not c.isdigit():
            return
        if c in "erAB" and self.stepper:
            self.event = "Stepper is running -- press f to stop it first"
            return
        refusal = self.refused_by_limit(c) or self.refused_by_interlock(c)
        if refusal:
            self.event = refusal
            return
        # The stepper side of the one-motor interlock sits in the firmware's
        # CMD_STEPPER case, after the limits and spec 007.
        if c in "cw" and self.busy():
            a, b = self.duty()
            self.event = f"Actuator is energised ({self.dir}, A={a} B={b}) -- press s first"
            return

        if c in "ers":
            stepper_was_on = c == "s" and self.stepper
            self.stepper = self.stepper and c != "s"
            if c != "s":
                self.fault = False
            self.actuator_set(c)
            self.motion_started(motion_of(c))
            reply = ("Stepper off. " if stepper_was_on else "") + self.describe_motor()
        elif c.isdigit():
            pct = 100 if c == "0" else int(c) * 10
            self.speed = speed_clamp(pct)
            if self.dir == "e":
                self.arm_up_timer()
            self.drive_started = time.monotonic()
            reply = self.describe_motor()
            if pct < SPEED_MIN_PCT:
                reply = f"{pct}% below the {SPEED_MIN_PCT}% stall floor -- clamped. {reply}"
        elif c == "d":
            self.slow_decay = not self.slow_decay
            reply = "Decay: " + ("slow (inputs high off-phase)" if self.slow_decay else "fast (inputs low off-phase)")
        elif c in "AB":
            self.actuator_set("s")
            self.raw = c
            self.drive_started = time.monotonic()
            if c == "A":
                self.arm_up_timer()
            self.motion_started(motion_of(c))
            reply = f"RAW: {'GPIO5' if c == 'A' else 'GPIO4'} held high, other low. Press s to stop."
        elif c == "f":
            if self.stepper:
                self.stepper = False
                reply = "Stepper: off (coils released)"
            else:
                reply = self.describe_stepper()
        else:                           # c / w
            d = "cw" if c == "c" else "ccw"
            self.motion_started(motion_of(c))
            if not self.stepper:
                self.stepper, self.stepper_dir, self.steps = True, d, 0.0
                reply = f"Stepper: on {self.dir_name(d)}, {STEPPER_RPM} rpm ({int(60_000_000 / (STEPPER_RPM * STEPPER_STEPS_PER_REV))} us/step)"
            elif self.stepper_dir != d:
                self.stepper_dir = d
                reply = f"Stepper: reversed to {self.dir_name(d)}"
            else:
                reply = self.describe_stepper()
        self.event = reply

    def up_stop_in_ms(self):
        if not self.up_deadline or self.actuator_motion() != UP:
            return 0
        return max(0, int((self.up_deadline - time.monotonic()) * 1000))

    def status(self):
        a, b = self.duty()
        return {
            "dir": self.dir, "speed": self.speed, "dutyA": a, "dutyB": b,
            "slowDecay": self.slow_decay,
            "stepper": self.stepper, "stepperDir": self.stepper_dir, "stepperRpm": STEPPER_RPM,
            "stepperSteps": int(self.steps),
            "limitActuator": self.pressed("actuator"), "limitCcw": self.pressed("ccw"), "limitCw": self.pressed("cw"),
            "blockedActuator": DOWN in self.latched, "blockedCcw": CCW in self.latched, "blockedCw": CW in self.latched,
            "upStopInMs": self.up_stop_in_ms(), "blockedUp": UP in self.latched,
            "currentMa": self.current_ma(), "isMv": self.is_mv(), "event": self.event,
        }


def make_handler(dock):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            if "/api/status" not in self.path and "/api/net" not in self.path:
                print("HTTP: ", fmt % args)

        def reply(self, code, body):
            data = json.dumps(body).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            url = urlsplit(self.path)
            with dock.lock:
                dock.tick()
                if url.path in ("/api/status", "/api/net", "/api/scan") and \
                        not dock.authorized("GET", url.path, url.query, self.headers):
                    print(f"AUTH:  refused {url.path}")
                    return self.reply(401, {"error": "unauthorized"})
                if url.path == "/api/status":
                    dock.last_poll = time.monotonic()
                    dock.armed = True
                    return self.reply(200, dock.status())
                if url.path == "/api/net":
                    dock.last_poll = time.monotonic()
                    return self.reply(200, {
                        "staJoined": dock.sta is not None, "staIp": dock.sta or "",
                        "apSsid": "drone-in-a-box", "pairing": dock.pairing,
                    })
                if url.path == "/api/nonce":
                    return self.reply(200, {"nonce": dock.nonce})
                if url.path == "/api/pair":
                    if not dock.pairing:
                        return self.reply(403, {"error": "closed", "hint": "press the BOOT button on the dock"})
                    dock.pairing = False
                    return self.reply(200, {"key": dock.key.hex()})
                if url.path == "/api/scan":
                    if dock.busy() or dock.stepper:
                        return self.reply(409, {
                            "error": "moving",
                            "hint": "stop the motors before scanning: a scan takes longer than "
                                    "the dead-man timeout and would halt them",
                        })
            if url.path == "/api/scan":
                time.sleep(SCAN_MS / 1000)          # the radio is off channel
                return self.reply(200, {"networks": NETWORKS})
            if url.path == "/":
                return self.reply(200, {"mock": "drone-in-a-box dock", "api": "/api/status"})
            self.reply(404, {"error": "not found"})

        def do_POST(self):
            url = urlsplit(self.path)
            q = parse_qs(url.query, keep_blank_values=True)
            with dock.lock:
                dock.tick()
                if url.path in ("/api/cmd", "/api/wifi") and \
                        not dock.authorized("POST", url.path, url.query, self.headers):
                    print(f"AUTH:  refused {url.path}")
                    return self.reply(401, {"error": "unauthorized"})
                if url.path == "/api/cmd":
                    dock.last_poll = time.monotonic()
                    c = q.get("c", [""])[0]
                    if not c:
                        return self.reply(400, {"error": "expected ?c=<command>"})
                    dock.handle(c[0])
                    print(f"CMD:   {c[0]!r} -> {dock.event}")
                    return self.reply(200, dock.status())
                if url.path in ("/mock/press", "/mock/release"):
                    sw = q.get("sw", [""])[0]
                    if sw not in GUARDS:
                        return self.reply(400, {"error": "sw is actuator, ccw or cw"})
                    (dock.forced.add if url.path == "/mock/press" else dock.forced.discard)(sw)
                    dock.tick()
                    return self.reply(200, dock.status())
                if url.path == "/mock/fault":
                    dock.fault = True
                    if dock.busy():
                        dock.stop_actuator("Driver fault (IS high) -- actuator stopped")
                    else:
                        dock.event = "Driver fault (IS high) -- actuator stopped"
                    return self.reply(200, dock.status())
                if url.path == "/api/wifi":
                    ssid = q.get("ssid", [""])[0]
                    if not ssid:
                        return self.reply(400, {"error": "expected ssid"})
                    dock.sta = "172.20.10.4"
                    print(f'WiFi:  provisioned "{ssid}" -- joining')
                    return self.reply(200, {"ok": True})
            self.reply(404, {"error": "not found"})

    return Handler


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8000)
    ap.add_argument("--pairing", action="store_true", help="open the pairing window at start")
    ap.add_argument("--auth", action="store_true", help="require signed requests (DOCK_REQUIRE_AUTH 1)")
    args = ap.parse_args()

    dock = Dock(args.pairing, args.auth)

    def watchdog():
        while True:
            time.sleep(0.1)
            with dock.lock:
                dock.tick()

    threading.Thread(target=watchdog, daemon=True).start()
    api = "signed API" if args.auth else "open API"
    print(f"Mock dock on http://{args.host}:{args.port}  ({api}, dead-man {SESSION_TIMEOUT_MS} ms, roof starts down)")
    ThreadingHTTPServer((args.host, args.port), make_handler(dock)).serve_forever()


if __name__ == "__main__":
    main()
