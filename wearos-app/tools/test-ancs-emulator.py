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
        return subprocess.run(
            ["adb", "-s", self.serial, *args], check=True, capture_output=True,
            encoding="utf-8", errors="replace", timeout=60,
        ).stdout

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

    def event(self, uid, text="", *, event=0, flags=0, category=4, title="ANCS fixture", app="com.example.unmapped"):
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

    def screen(self):
        path = "/sdcard/wearbridge-test.xml"
        self.adb("shell", "uiautomator", "dump", path)
        return ET.fromstring(self.adb("shell", "cat", path))

    def tap(self, label, *, absent=(), attribute="content-desc", scroll=False):
        root = self.screen()
        node = root.find(f".//node[@{attribute}='{label}']")
        for _ in range(3 if scroll else 0):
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
            assert root.find(f".//node[@content-desc='{label}']") is None, f"Unexpected control: {label}"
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


def run(watch):
    watch.adb("install", "-r", "-g", str(APK))
    watch.adb("shell", "am", "force-stop", PACKAGE)
    watch.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.ui.MainActivity")
    wait_for("launch on Wear OS", lambda: watch.has_focus(".ui.MainActivity"))
    pid = watch.adb("shell", "pidof", "-s", PACKAGE).strip()
    initial_icon_log = watch.source_icon_log()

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

    watch.event(103, "Tin nhắn mới", flags=8)
    watch.event(102, "Tin nhắn mới", event=1, flags=17)
    wait_for("update the same notification and its available action",
             lambda: "Dismiss" in watch.notifications().get(1102, ""))
    assert 1103 not in watch.notifications(), "Redelivered notification was posted twice"
    assert "Mark as read" not in watch.notifications()[1102], "Previous action was retained"
    watch.event(102, event=2)
    wait_for("remove the mirrored notification on ANCS Removed", lambda: 1102 not in watch.notifications())
    watch.event(104, "Quiet", flags=1)
    wait_for("post a silent notification to the quiet channel",
             lambda: "channel=ancs_silent_" in watch.notifications().get(1104, ""))
    watch.connection("disconnected")
    wait_for("clear the previous session's notification on disconnect", lambda: 1104 not in watch.notifications())
    watch.connection("connected")

    watch.event(120, "", title="ANCS test call", flags=8, category=1)
    wait_for("show incoming call from an unmapped app", lambda: watch.has_focus(".ui.IncomingCallActivity"))
    watch.tap("Answer on iPhone", absent=("Decline", "Quick Reply"))
    wait_for("report an unacknowledged call action without closing the call",
             lambda: "iPhone action unconfirmed for uid=120" in watch.adb("logcat", "-d", f"--pid={pid}", "-s", "AncsService:W")
             and watch.has_focus(".ui.IncomingCallActivity"))
    watch.event(120, "", title="Updated caller", event=1, flags=8, category=1)
    wait_for("update the incoming call without falsely marking it answered",
             lambda: "Updated caller" in watch.notifications().get(999, "")
             and watch.has_focus(".ui.IncomingCallActivity"))
    watch.event(120, event=2, category=1)
    wait_for("dismiss incoming call after ANCS Removed",
             lambda: not watch.has_focus(".ui.IncomingCallActivity") and 999 not in watch.notifications())
    watch.connection("disconnected")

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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="Wear OS emulator serial from adb devices")
    run(Watch(parser.parse_args().serial))
