"""Run the WearBridge ANCS regression scenarios on a running Wear OS AVD."""

import argparse
import base64
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
import zlib


PACKAGE = "com.wearos.ancsbridge"
APK = Path(__file__).resolve().parents[1] / "app/build/outputs/apk/debug/app-debug.apk"
SOURCE_ICON_LOG = f"/sdcard/Android/data/{PACKAGE}/files/Documents/WearBridgeLogs/source-icons.log"
DIAGNOSTICS = f"/sdcard/Android/data/{PACKAGE}/files/Documents/WearBridgeLogs/wearbridge-diagnostics.txt"


def source_icon_png(width=24):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", width, 24, 8, 6, 0, 0, 0)
    pixels = (b"\x00" + b"\x34\x82\xe0\xff" * width) * 24
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")
    return base64.b64encode(png).decode("ascii")


class Watch:
    def __init__(self, serial):
        self.serial = serial
        if not serial.startswith("emulator-") or self.adb("shell", "getprop", "ro.kernel.qemu").strip() != "1":
            raise ValueError("Use a running emulator serial from adb devices.")
        if "android.hardware.type.watch" not in self.adb("shell", "pm", "list", "features"):
            raise ValueError("The emulator must use a Wear OS image.")

    def adb(self, *args):
        retryable = args[:2] in (("shell", "dumpsys"), ("shell", "getprop")) or args[:3] == ("shell", "am", "force-stop")
        attempts = 4 if retryable else 1
        for attempt in range(attempts):
            try:
                return subprocess.run(
                    ["adb", "-s", self.serial, *args], check=True, capture_output=True,
                    encoding="utf-8", errors="replace", timeout=60,
                ).stdout
            except subprocess.CalledProcessError as error:
                if attempt + 1 == attempts:
                    if error.stderr and hasattr(error, "add_note"):
                        error.add_note(error.stderr.strip())
                    raise
                time.sleep(0.75)

    def broadcast(self, action, **extras):
        arguments = ["shell", "am", "broadcast", "--receiver-foreground", "-n", f"{PACKAGE}/.ancs.AncsDebugReceiver",
                     "-a", f"{PACKAGE}.{action}"]
        for name, value in extras.items():
            arguments.extend(("--es", name, value))
        output = self.adb(*arguments)
        if "Broadcast completed" not in output or "Permission Denial" in output:
            raise RuntimeError(output)

    def connection(self, state):
        self.broadcast("DEBUG_CONNECTION", debug_state=state)

    def source_icon(self, app, image):
        self.broadcast("DEBUG_SOURCE_ICON", debug_icon_source=app, debug_icon_image=image)

    def source_icon_log(self):
        try:
            return self.adb("shell", "cat", SOURCE_ICON_LOG)
        except subprocess.CalledProcessError as error:
            if "No such file or directory" in error.stderr:
                return ""
            raise

    def event(self, uid, text="", *, event=0, flags=0, category=4, title="ANCS fixture", app="com.example.unmapped", app_name=None):
        packet = struct.pack("<BBBBI", event, flags, category, 1, uid)
        extras = {"debug_source": base64.b64encode(packet).decode("ascii")}
        if event != 2:
            attributes = [(0, app), (1, title), (2, ""), (3, text), (5, "20261208T100000")]
            if flags & 8:
                attributes.append((6, "Answer" if category == 1 else "Mark as read"))
            if flags & 16:
                attributes.append((7, "Decline" if category == 1 else "Dismiss"))
            response = struct.pack("<BI", 0, uid)
            for attribute_id, value in attributes:
                value = value.encode("utf-8")
                response += struct.pack("<BH", attribute_id, len(value)) + value
            extras["debug_response"] = base64.b64encode(response).decode("ascii")
            if app_name is not None:
                label = app_name.encode("utf-8")
                response = b"\x01" + app.encode("utf-8") + b"\x00\x00" + struct.pack("<H", len(label)) + label
                extras["debug_app_response"] = base64.b64encode(response).decode("ascii")
        self.broadcast("DEBUG_EVENT", **extras)

    def notifications(self):
        dump = self.adb("shell", "dumpsys", "notification", "--noredact")
        active = dump.split("Notification List:", 1)[1].split("mArchive=", 1)[0]
        records = re.split(r"(?m)^    NotificationRecord\(", active)[1:]
        return {int(match[1]): record for record in records
                if (match := re.match(rf".*pkg={re.escape(PACKAGE)}\s.*\bid=(\d+)\s", record))}

    def has_focus(self, activity):
        return any(activity in line for line in self.adb("shell", "dumpsys", "activity", "activities").splitlines()
                   if "topResumedActivity" in line)

    def app_pref(self, name):
        return self.adb("shell", "run-as", PACKAGE, "sh", "-c",
                        f"'if test -f shared_prefs/{name}; then cat shared_prefs/{name}; fi'")

    def write_app_pref(self, name, content):
        self.adb("shell", "run-as", PACKAGE, "mkdir", "-p", "shared_prefs")
        subprocess.run(["adb", "-s", self.serial, "shell", "-T", "run-as", PACKAGE, "tee", f"shared_prefs/{name}"],
                       input=content.encode("utf-8"), stdout=subprocess.DEVNULL, check=True, timeout=60)

    def screen(self):
        path = "/sdcard/wearbridge-test.xml"
        self.adb("shell", "uiautomator", "dump", path)
        return ET.fromstring(self.adb("shell", "cat", path))

    def tap(self, label, *, absent=(), attribute="content-desc", scroll=False, swipes=4):
        root = self.screen()
        node = root.find(f".//node[@{attribute}='{label}']")
        for _ in range(swipes if scroll else 0):
            if node is not None:
                break
            size = self.adb("shell", "wm", "size").splitlines()[-1].split()[-1]
            width, height = (int(value) for value in size.split("x"))
            self.adb("shell", "input", "swipe", str(width // 2), str(3 * height // 4),
                     str(width // 2), str(height // 4), "250")
            root = self.screen()
            node = root.find(f".//node[@{attribute}='{label}']")
        if node is None:
            raise AssertionError(f"Could not find {label} on screen")
        for label in absent:
            assert root.find(f".//node[@{attribute}='{label}']") is None, f"Unexpected control: {label}"
        left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
        self.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def wait_for(description, predicate, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            print(f"PASS {description}", flush=True)
            return
        time.sleep(0.25)
    raise AssertionError(description)


def run(watch, legacy_companion):
    watch.adb("install", "-r", str(APK))
    watch.adb("shell", "am", "force-stop", PACKAGE)
    prefs_name = "notification_rules.xml"
    original_prefs = watch.app_pref(prefs_name)
    try:
        watch.write_app_pref(prefs_name, "<map />")
        run_scenarios(watch, legacy_companion)
    finally:
        watch.adb("shell", "am", "force-stop", PACKAGE)
        if original_prefs:
            watch.write_app_pref(prefs_name, original_prefs)
        else:
            watch.adb("shell", "run-as", PACKAGE, "rm", "-f", f"shared_prefs/{prefs_name}")


def run_scenarios(watch, legacy_companion):
    watch.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.ui.MainActivity")
    for label in ("Allow", "Allow"):
        if watch.screen().find(f".//node[@text='{label}']") is not None:
            watch.tap(label, attribute="text")
    wait_for("launch on Wear OS", lambda: watch.has_focus(".ui.MainActivity"))
    pid = watch.adb("shell", "pidof", "-s", PACKAGE).strip()
    initial_icon_log = watch.source_icon_log()
    wait_for("start the expected build mode", lambda: f"legacyCompanion={str(legacy_companion).lower()}" in
             watch.adb("logcat", "-d", f"--pid={pid}", "-s", "AncsService:I"))

    watch.connection("unavailable")
    wait_for("paired without ANCS has a separate state",
             lambda: "notifications unavailable" in watch.notifications().get(1, ""))
    watch.connection("connected")
    watch.connection("disconnected")
    watch.connection("connected")
    watch.event(101, "Old notification", flags=4)
    watch.event(102, "Tin nhắn mới", flags=8)
    wait_for("show an unmapped app's new notification immediately after reconnect",
             lambda: "Tin nhắn mới" in watch.notifications().get(1102, ""))
    assert 1101 not in watch.notifications(), "PreExisting notification was posted"
    assert "icon=Icon(typ=RESOURCE" in watch.notifications()[1102], "Expected fallback before icon arrived"
    if legacy_companion:
        check_legacy_icons(watch, initial_icon_log)
    else:
        watch.source_icon("com.example.Unmapped", source_icon_png())
        watch.event(113, "Default mode stays on the local icon", app="com.example.Unmapped")
        wait_for("ignore accessory icon injection in the default build",
                 lambda: "icon=Icon(typ=RESOURCE" in watch.notifications().get(1113, ""))
        assert "icon=Icon(typ=RESOURCE" in watch.notifications()[1102]
        assert watch.source_icon_log() == initial_icon_log, "Default build wrote a legacy source icon log"

    watch.event(103, "Tin nhắn mới", flags=8)
    watch.event(102, "Tin nhắn mới", event=1, flags=17)
    wait_for("update the same notification and its available action",
             lambda: "Dismiss" in watch.notifications().get(1102, ""))
    assert 1103 in watch.notifications(), "A separate notification with the same content was dropped"
    assert "Mark as read" not in watch.notifications()[1102], "Previous action was retained"
    watch.event(130, "Synthetic caller", title="Missed call", category=2, app="com.apple.mobilephone")
    watch.event(131, "Synthetic caller", title="Missed call", category=2, app="com.apple.mobilephone")
    wait_for("keep a single notice when iPhone redelivers a missed call",
             lambda: 1130 in watch.notifications() and 1131 not in watch.notifications())
    watch.event(102, event=2)
    wait_for("remove the mirrored notification on ANCS Removed", lambda: 1102 not in watch.notifications())
    watch.event(500_103, "UID with the same Android ID candidate")
    wait_for("give both colliding UID candidates separate notifications",
             lambda: "Tin nhắn mới" in watch.notifications().get(1103, "") and
             "UID with the same Android ID candidate" in watch.notifications().get(1104, ""))
    watch.event(500_103, event=2)
    wait_for("remove only the matching UID", lambda: 1103 in watch.notifications() and 1104 not in watch.notifications())
    watch.event(104, "Quiet", flags=1)
    wait_for("post a silent notification to the quiet channel",
             lambda: "channel=ancs_silent_" in watch.notifications().get(1104, ""))
    watch.connection("disconnected")
    wait_for("clear the previous session's notification on disconnect", lambda: 1104 not in watch.notifications())
    watch.connection("connected")

    watch.event(160, "Fallback before app attributes", app="com.example.metadata", app_name="Tên nguồn 🔔")
    wait_for("apply a fragmented ANCS display name to the current notification",
             lambda: "Tên nguồn 🔔" in watch.notifications().get(1160, ""))
    watch.connection("disconnected")
    watch.connection("connected")
    for uid in range(200, 220):
        watch.event(uid, f"Burst {uid}", app="com.example.burst")
    wait_for("show 20 distinct notifications after a session reset",
             lambda: set(range(1200, 1220)).issubset(watch.notifications()))
    watch.connection("disconnected")
    watch.connection("connected")

    watch.event(119, "Mình đang gọi cho Lan", app="net.whatsapp.WhatsApp")
    wait_for("show chat mentioning a call as a regular notification",
             lambda: 1119 in watch.notifications() and not watch.has_focus(".ui.IncomingCallActivity"))

    watch.event(120, "", title="ANCS test call", flags=8, category=1)
    wait_for("post incoming call from an unmapped app", lambda: 999 in watch.notifications())
    if watch.has_focus(".ui.IncomingCallActivity"):
        watch.tap("Answer on iPhone", absent=("Decline", "Quick Reply"))
        wait_for("report an unacknowledged call action without closing the call",
                 lambda: "iPhone action unconfirmed for uid=120" in watch.adb("logcat", "-d", f"--pid={pid}", "-s", "AncsService:W")
                 and watch.has_focus(".ui.IncomingCallActivity"))
    else:
        assert "fullScreenIntent=null" in watch.notifications().get(999, "") or "fullScreenIntent=PendingIntent" not in watch.notifications().get(999, "")
        print("PASS use a call notification when the emulator does not allow the full-screen overlay", flush=True)
    watch.event(120, "", title="Updated caller", event=1, flags=8, category=1)
    wait_for("update the incoming call without falsely marking it answered",
             lambda: "Updated caller" in watch.notifications().get(999, ""))
    watch.event(120, event=2, category=1)
    wait_for("dismiss incoming call after ANCS Removed",
             lambda: not watch.has_focus(".ui.IncomingCallActivity") and 999 not in watch.notifications())
    watch.connection("disconnected")

    watch.tap("Pair iPhone", attribute="text", scroll=True)
    wait_for("show pairing without the iOS app", lambda: watch.screen().find(".//node[@text='Pair Without App']") is not None)
    if not legacy_companion:
        assert watch.screen().find(".//node[@text='Scan for iOS companion']") is None
    watch.tap("Back", attribute="text", scroll=True)
    if not legacy_companion:
        check_notification_settings(watch)
    watch.tap("iPhone features", attribute="text", scroll=True)
    wait_for("open the iPhone features screen", lambda: watch.has_focus(".phone.PhoneFeaturesActivity"))
    watch.tap("Bluetooth calls", attribute="text", scroll=True)
    wait_for("show the HFP fallback when there is no iPhone call",
             lambda: watch.screen().find(".//node[@text='No selected iPhone call in Telecom']") is not None)
    watch.tap("Back", attribute="text", scroll=True)
    watch.tap("SMS inbox", attribute="text", scroll=True)
    wait_for("show SMS inbox setup without a paired iPhone",
             lambda: watch.screen().find(".//node[@text='Choose a paired iPhone and load its SMS inbox']") is not None)
    watch.tap("Back", attribute="text", scroll=True)
    if not legacy_companion:
        log = watch.adb("logcat", "-d", f"--pid={pid}", "-s", "AncsService:D", "GattCallback:D")
        assert "Tin nhắn mới" not in log and "com.example.unmapped" not in log, "Diagnostics logged fixture content"
        watch.tap("Paired iPhone", attribute="text", absent=("App replies",), scroll=True)
        wait_for("show Classic Bluetooth selection with the companion UI disabled",
                 lambda: watch.screen().find(".//node[@text='Bluetooth settings']") is not None)
        check_saved_peer_controls(watch)
        return

    watch.tap("App replies", attribute="text", scroll=True)
    wait_for("show the opt-in screen for encrypted app replies",
             lambda: watch.screen().find(".//node[@text='Enable app replies']") is not None)

    previous_log = watch.source_icon_log()
    watch.adb("shell", "am", "force-stop", PACKAGE)
    watch.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.ui.MainActivity")
    watch.connection("connected")
    watch.broadcast("DEBUG_SOURCE_ICON", debug_icon_source="com.example.after-restart", debug_icon_status="missing")
    after_restart = "status=missing bundle=com.example.after-restart"

    def has_appended_after_restart():
        log = watch.source_icon_log()
        return log.startswith(previous_log) and after_restart in log[len(previous_log):]

    wait_for("keep old icon log entries and append new ones after restarting the app", has_appended_after_restart)
    with tempfile.TemporaryDirectory() as directory:
        local_log = Path(directory) / "source-icons.log"
        watch.adb("pull", SOURCE_ICON_LOG, str(local_log))
        assert local_log.read_text(encoding="utf-8") == watch.source_icon_log()
        print("PASS copy the saved icon log from the watch", flush=True)
    watch.connection("disconnected")


def check_legacy_icons(watch, initial_icon_log):
    watch.source_icon("com.example.Unmapped", source_icon_png())

    def original_notification_has_source_icon():
        record = watch.notifications().get(1102, "")
        return ("icon=Icon(typ=BITMAP" in record and "android.largeIcon=Icon (Icon(typ=BITMAP" in record
                and "Mark as read" in record and "ONLY_ALERT_ONCE" in record)

    wait_for("apply a late source icon to the original notification without alerting again", original_notification_has_source_icon)

    watch.source_icon("com.example.other", source_icon_png(width=49))
    watch.event(111, "Other app", app="com.example.other")
    wait_for("use the fallback for another app with an invalid source icon",
             lambda: "icon=Icon(typ=RESOURCE" in watch.notifications().get(1111, ""))
    watch.event(112, "Next notification without reply action")
    wait_for("reuse the source icon on a notification without a reply action",
             lambda: "icon=Icon(typ=BITMAP" in watch.notifications().get(1112, ""))

    watch.broadcast("DEBUG_SOURCE_ICON", debug_icon_source="com.example.missing", debug_icon_status="missing")
    watch.broadcast("DEBUG_SOURCE_ICON", debug_icon_source="com.example.unusable", debug_icon_status="unusable")

    def has_source_icon_diagnostics():
        log = watch.source_icon_log().removeprefix(initial_icon_log)
        return {
            "status=fallback bundle=com.example.unmapped",
            "status=received bundle=com.example.Unmapped",
            "status=invalid_image bundle=com.example.other",
            "status=missing bundle=com.example.missing",
            "status=unusable bundle=com.example.unusable",
        }.issubset(line.partition(" ")[2] for line in log.splitlines())

    wait_for("save source icon outcomes by bundle ID to the watch file", has_source_icon_diagnostics)


def check_notification_settings(watch):
    watch.tap("Settings", attribute="text", scroll=True)
    wait_for("open local notification settings", lambda: watch.has_focus(".ui.BridgeSettingsActivity"))
    watch.tap("Show previews · On", attribute="text", scroll=True)
    try:
        watch.connection("connected")
        watch.event(165, "Fixture that must stay private", title="Private sender")
        wait_for("hide sender and content according to the watch preference", lambda: (
            "iPhone notification" in watch.notifications().get(1165, "") and
            "Fixture that must stay private" not in watch.notifications().get(1165, "")))
    finally:
        watch.connection("disconnected")
    watch.tap("Export diagnostics", attribute="text", scroll=True, swipes=8)

    def safe_diagnostics():
        try:
            report = watch.adb("shell", "cat", DIAGNOSTICS)
        except subprocess.CalledProcessError:
            return False
        return "post_latency_samples=" in report and "ancs_events=" in report and "Private sender" not in report

    wait_for("export redacted local diagnostics with counters and latency samples", safe_diagnostics)
    if watch.has_focus(".ui.BridgeSettingsActivity"):
        watch.adb("shell", "input", "keyevent", "KEYCODE_BACK")


def check_saved_peer_controls(watch):
    if "classic_address" in watch.app_pref("iphone_features.xml"):
        print("SKIP saved peer fixture because Classic selection already exists", flush=True)
        return
    name = "wearbridge.xml"
    watch.adb("shell", "am", "force-stop", PACKAGE)
    original = watch.app_pref(name)
    prefs = ET.fromstring(original) if original else ET.Element("map")
    for value in tuple(prefs):
        if value.get("name") in {"paired_iphone_address", "reconnect_mode", "reconnect_paused"}:
            prefs.remove(value)
    ET.SubElement(prefs, "string", name="paired_iphone_address").text = "02:00:00:00:00:01"
    ET.SubElement(prefs, "string", name="reconnect_mode").text = "ADVERTISE"
    try:
        watch.write_app_pref(name, ET.tostring(prefs, encoding="unicode"))
        watch.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.ui.MainActivity")
        watch.tap("Pause", attribute="text", scroll=True)
        wait_for("persist Pause for a saved peer", lambda: 'name="reconnect_paused" value="true"' in watch.app_pref(name))
        watch.adb("shell", "am", "force-stop", PACKAGE)
        watch.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.ui.MainActivity")
        watch.tap("Forget iPhone", attribute="text", scroll=True)
        assert 'name="reconnect_paused" value="true"' in watch.app_pref(name), "App startup implicitly resumed reconnect"
        watch.tap("Confirm forget", attribute="text", scroll=True)
        wait_for("clear the saved peer and reconnect mode on confirmed Forget",
                 lambda: all(key not in watch.app_pref(name) for key in ("paired_iphone_address", "reconnect_mode")))
    finally:
        watch.adb("shell", "am", "force-stop", PACKAGE)
        if original:
            watch.write_app_pref(name, original)
        else:
            watch.adb("shell", "run-as", PACKAGE, "rm", "-f", f"shared_prefs/{name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="Wear OS emulator serial from adb devices")
    parser.add_argument("--legacy-companion", action="store_true", help="Test a build with wearbridge.legacyCompanion=true")
    args = parser.parse_args()
    run(Watch(args.serial), args.legacy_companion)
