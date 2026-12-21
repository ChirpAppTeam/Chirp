#!/usr/bin/env python3
"""Exercise the device fixture's opt-in boundary without invoking adb, Go or a recorder."""

from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

main = runpy.run_path(str(Path(__file__).with_name("test-android-gateway.py")))["main"]
Peer = runpy.run_path(str(Path(__file__).resolve().parents[1] / "Client/android/host-tests/windows_peer.py"))["Peer"]


class FixtureReady(Exception):
    pass


class GatewayOptions(unittest.TestCase):
    def test_mixed_window_checks_intermediate_events_and_both_deadlines(self):
        def view(at, new):
            until = 12900 if at >= 10300 else 10990
            return dict(entry="a", group="new" if new else "base", previousGroup="base", continuous=new,
                        rotation={"Reason": "scheduled_rotation"}, sampledAt=at, muted=True, listening=False,
                        ready=True, mediaReady=False, deadline=at+2900, audience="same",
                        security=dict(level="verified", done=1, total=1), peers=[
                            dict(self=True, confirmed=True, mic=False, listening=False),
                            dict(self=False, confirmed=True, mic=True, listening=False, audioDeadline=until,
                                 verificationDeadline=until)])

        def run(mutate):
            # Both sides of the switch can be published on a single millisecond tick.
            snapshots = [view(10000, False), view(10000, True), view(10300, True), view(15000, True)]
            mutate(snapshots[2])
            lines = iter(json.dumps(dict(event="room", data=v)) for v in snapshots)
            peer = Peer(None, lambda: next(lines))
            peer.events["room"] = view(4000, False)
            with redirect_stderr(StringIO()):
                return peer.rotation("a", True, (False, False), (True, False))

        self.assertEqual(run(lambda _: None), "new")
        for change in (lambda v: v.update(ready=False), lambda v: v["peers"][1].pop("mic"),
                       lambda v: v["peers"][1].update(audioDeadline=10300),
                       lambda v: v["peers"][1].update(verificationDeadline=10990)):
            with self.assertRaises(RuntimeError):
                run(change)

    def launch(self, *options, granted=True, hardware="ranchu", api=35, serial="emulator-5554"):
        def shell(command, **_):
            return {
                "ro.hardware": hardware,
                "ro.build.version.sdk": str(api),
                "package": "android.permission.RECORD_AUDIO: granted=" + str(granted).lower(),
                "instrumentation": main.__globals__["RUNNER"],
            }[command[-2] if command[-1] == main.__globals__["APP"] else command[-1]]

        with patch.object(sys, "argv", ["gateway", "--serial", serial, *options]), \
                patch("shutil.which", return_value="adb"), patch("subprocess.check_output", side_effect=shell), \
                patch.dict(main.__globals__, gateway=Mock(side_effect=FixtureReady)), \
                redirect_stderr(StringIO()), redirect_stdout(StringIO()):
            main()

    def denied(self, *options, **kwargs):
        with self.assertRaises(SystemExit) as failure:
            self.launch(*options, **kwargs)
        self.assertEqual(2, failure.exception.code)

    def test_generated_signal_still_requires_the_isolated_recording_rotation(self):
        args = ("--livekit", __file__, "--signal")
        self.denied(*args)
        self.denied(*args, "--recording")
        self.denied(*args, "vowels", "--recording")
        self.denied(*args, "unknown", "--recording-rotation")
        self.denied("--livekit", __file__, "--recording-rotation", "--late-listener")
        with self.assertRaises(FixtureReady):
            self.launch(*args, "vowels", "--recording-rotation", "--late-listener")
        with self.assertRaises(FixtureReady):
            self.launch(*args, "vowels", "--recording-rotation")
        self.denied(*args, "--recording-rotation", granted=False)
        self.denied(*args, "--recording-rotation", hardware="phone")
        with self.assertRaises(FixtureReady):
            self.launch(*args, "--recording-rotation")

    def test_capture_is_separate_and_never_grants_access(self):
        for mode in ("--recording", "--recording-rotation"):
            self.denied(mode)
            args = ("--livekit", __file__, mode)
            for conflict in ("--telecom", "--silent-frames", "--peer-exit", "--rotation"):
                self.denied(*args, conflict)
            self.denied(*args, "--silent-frames", "--rotation")
            self.denied(*args, hardware="phone")
            self.denied(*args, serial="phone")
            self.denied(*args, granted=False)
            self.denied(*args, api=37)
            with self.assertRaises(FixtureReady):
                self.launch(*args)
        self.denied("--livekit", __file__, "--recording", "--recording-rotation")

    def test_synthetic_rotation_still_requires_denied_recording_and_frames(self):
        args = ("--livekit", __file__, "--rotation")
        self.denied(*args, granted=False)
        self.denied(*args, "--silent-frames")
        with self.assertRaises(FixtureReady):
            self.launch(*args, "--silent-frames", granted=False)

    def test_mixed_recording_requires_one_isolated_emulator_and_media_build(self):
        mode = ("--mixed-recording-rotation", "--livekit", __file__)
        self.denied(*mode)
        with tempfile.TemporaryDirectory() as temp:
            exe = Path(temp) / "P11.media.test.exe"
            exe.touch()
            args = (*mode, "--windows-peer", str(exe))
            self.denied(*args)
            exe.with_name("chirp_mls_native.dll").touch()
            for conflict in ("--rotation", "--recording", "--recording-rotation", "--silent-frames", "--telecom"):
                self.denied(*args, conflict)
            self.denied(*args, "--peer-serial", "emulator-5556")
            self.denied(*args, hardware="phone")
            self.denied(*args, granted=False)
            if os.name == "nt":
                with self.assertRaises(FixtureReady):
                    self.launch(*args)
            else:
                self.denied(*args)


if __name__ == "__main__":
    unittest.main()
