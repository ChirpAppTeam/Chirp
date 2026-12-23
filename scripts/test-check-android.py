#!/usr/bin/env python3
"""Negative controls for the Android contract check. Mutate source text in memory only."""

from io import BytesIO
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile
import runpy
import struct
import unittest
from unittest.mock import patch

check = runpy.run_path(str(Path(__file__).with_name("check-android.py")))


def elf_header(machine):
    data = bytearray(64 + 2 * 56)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", data, 18, machine)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 2)
    for offset in (64, 120):
        struct.pack_into("<II6Q", data, offset, 1, 0, 0, 0, 0, 1, 1, 16384)
    return data


class AndroidCheckTest(unittest.TestCase):
    def test_each_load_segment_requires_16k_and_matching_machine(self):
        data = elf_header(183)
        check["check_elf"](data, 183, "arm64")
        with self.assertRaisesRegex(SystemExit, "ABI mismatch"):
            check["check_elf"](data, 62, "x86")
        for address, alignment in ((0, 4096), (4096, 16384)):
            struct.pack_into("<II6Q", data, 120, 1, 0, 0, address, 0, 1, 1, alignment)
            with self.assertRaisesRegex(SystemExit, "PT_LOAD alignment"):
                check["check_elf"](data, 183, "arm64")

    def test_x86_64_is_required_in_full_debug_and_rejected_in_release(self):
        for variant, other, abis in (
            ("RELEASE_MACHINES", "DEBUG_MACHINES", {"arm64-v8a": 183}),
            ("DEBUG_MACHINES", "RELEASE_MACHINES", {"arm64-v8a": 183, "x86_64": 62}),
        ):
            data = BytesIO()
            with ZipFile(data, "w") as archive:
                for abi, machine in abis.items():
                    for lib in check["NATIVE_LIBS"]:
                        archive.writestr(f"lib/{abi}/lib{lib}.so", elf_header(machine))
            with self.subTest(variant=variant), ZipFile(data) as archive:
                check["packaged_native"](archive, check[variant])
                with self.assertRaisesRegex(SystemExit, "native library list or ABIs"):
                    check["packaged_native"](archive, check[other])

    def test_apk_requires_each_original_sound_once_uncompressed(self):
        cues = check["room_sounds"]()
        name = "assets/sounds/EN/WarningEN.mp3"
        self.assertEqual(len(cues), 9)
        for fault in ("none", "missing", "extra", "replaced", "compressed"):
            data = BytesIO()
            with ZipFile(data, "w") as archive:
                for path, clip in cues.items():
                    if path == name and fault == "missing":
                        continue
                    archive.writestr(path, clip[::-1] if path == name and fault == "replaced" else clip,
                                     ZIP_DEFLATED if path == name and fault == "compressed" else ZIP_STORED)
                if fault == "extra":
                    archive.writestr("res/raw/obsolete.mp3", cues[name])
            with self.subTest(fault=fault), ZipFile(data) as archive:
                if fault == "none":
                    check["packaged_sounds"](archive, cues)
                else:
                    with self.assertRaisesRegex(SystemExit, "APK room"):
                        check["packaged_sounds"](archive, cues)

    def reject(self, action, path, before, after, reason):
        original = Path.read_text
        source = original(path, encoding="utf-8")
        self.assertEqual(source.count(before), 1)
        changed = source.replace(before, after)

        def read(file, *args, **kwargs):
            return changed if file == path else original(file, *args, **kwargs)

        with patch.object(Path, "read_text", read), self.assertRaisesRegex(SystemExit, reason):
            check[action]()

    def test_go_needs_both_constant_and_dispatch(self):
        server = check["ROOT"] / "internal/httpapi/server.go"
        self.reject("server_routes", server, 'const ProfilePath = "/session/profile"', "", "ProfilePath")
        self.reject("server_routes", server, "t.declareProfile(w, r)", "", "declareProfile")

    def test_trace_and_test_paths_cannot_replace_the_production_request(self):
        tunnel = check["PKG"] / "data/ChirpHttp.kt"
        for line in ('val stream = open("/session/profile", cborHeaders(wire.size, null))', "session.declareProfile()"):
            with self.subTest(line=line):
                self.reject("routes", tunnel, line, "// " + line, "production POST /session/profile")

    def test_apple_must_send_the_profile_and_consume_a_finite_directory(self):
        shared = check["ROOT"] / "Client/apple/Shared"
        for file, call, reason in (
            ("APIClient", "try await api.declareProfile()", "production POST /session/profile"),
            ("APIClient", "request(ChirpProtocol.profilePath, ChirpProtocol.declaration,", "production POST /session/profile"),
            ("StatusDirectory", "request(ChirpProtocol.directoryPath,", "finite Apple POST /status/targets"),
            ("StatusDirectory", "return try directory.finish()", "finite Apple POST /status/targets"),
            ("ApplicationSession", "api.statusTargets(own: own)", "finite Apple POST /status/targets"),
            ("NativeAdministration", 'adminList("/admin/rooms",', "Apple call sites missing.*admin/rooms"),
        ):
            with self.subTest(file=file, call=call):
                self.reject("routes", shared / (file + ".swift"), call, "/* " + call + " */", reason)

    def test_commented_or_renumbered_operation_is_missing(self):
        for changed in ("/* TRUST_CHECK(72) */", "TRUST_CHECK(71)"):
            with self.subTest(changed=changed):
                self.reject("native", check["PKG"] / "data/NativeCore.kt", "TRUST_CHECK(72)", changed, "ABI op mismatch")
        swift = check["ROOT"] / "Client/apple/MLS/Sources/ChirpMLS"
        for file, op in (("Identity", "VERIFY_REVOKE"), ("Room", "ROTATE_ACTIVATE"), ("MLSClient", "TLS_ONLINE_EXPIRY")):
            with self.subTest(op=op):
                self.reject("native", swift / (file + ".swift"), "CHIRP_" + op, "/* CHIRP_" + op + " */",
                            "Apple ABI calls missing.*" + op)

    def test_room_abi_rejects_retired_argument_counts(self):
        media = check["PKG"] / "media"
        self.reject("room_buffers", media / "RoomReports.kt", "input.roster, input.target)", "input.roster)",
                    "ROUND_START needs 3 buffers")
        self.reject("room_buffers", media / "RoomReports.kt", ",\n        Cbor.encode(candidateBoxes(inbox.trustBoxes, input.peers))",
                    "", "VERIFY_READY needs 4 buffers")
        self.reject("room_buffers", media / "MediaPermit.kt", ", Cbor.encode(grant.trustBoxes)", "",
                    "PERMIT_FINISH needs 6 buffers")
        for before, after, expected in (
            ("Op.ROTATE_CHALLENGE, input.round", "Op.ROTATE_CHALLENGE", "ROTATE_CHALLENGE needs 1 buffer"),
            ("Op.ROTATE_REPORT, input.round, Cbor.encode(challenges)", "Op.ROTATE_REPORT, input.round",
             "ROTATE_REPORT needs 3 buffers"),
            ("graceMs.be(), init)", "graceMs.be())", "ROTATE_ACTIVATE needs 5 buffers"),
        ):
            with self.subTest(before=before):
                self.reject("room_buffers", media / "RoomReports.kt", before, after, expected)

    def test_swift_room_buffers_include_the_rotation_and_first_permit(self):
        swift = check["ROOT"] / "Client/apple/MLS/Sources/ChirpMLS"
        for before, after, expected in (
            ("round, roster.data, target.data", "round, roster.data", "ROUND_START needs 3 buffers"),
            ("CHIRP_ROTATE_CHALLENGE, [round]", "CHIRP_ROTATE_CHALLENGE", "ROTATE_CHALLENGE needs 1 buffer"),
            ("challenges.map(CBOR.bytes)).data, Data([state])", "challenges.map(CBOR.bytes)).data",
             "ROTATE_REPORT needs 3 buffers"),
            ("bigEndianBytes, initData.data]", "bigEndianBytes]", "ROTATE_ACTIVATE needs 5 buffers"),
            ("boxes.data, trustBoxes.data]", "boxes.data]", "PERMIT_FINISH needs 6 buffers"),
            ("CHIRP_RETIRE)", "CHIRP_RETIRE, [Data([1, 2])])", "RETIRE needs 0 buffers"),
            ("CHIRP_TRUST_VIEW, [round]", "CHIRP_TRUST_VIEW, buffers", "expected a direct buffer list"),
        ):
            with self.subTest(before=before):
                self.reject("room_buffers", swift / "Room.swift", before, after, expected)

    def test_an_unbound_sender_or_friend_scanner_is_rejected(self):
        for before, after in [('room.openBody()', 'fields("target" to room.peer.account.unhex())'),
                              ('offer.body()', 'fields("id" to id)')]:
            self.reject("friend_entry_points", check["PKG"] / "data/DevicePairing.kt", before, after,
                        "room and pairing SAS senders")
        self.reject("friend_entry_points", check["PKG"] / "ui/Friends.kt", "LogScreen(LogEvent.friends)",
                    "ScanButtons()", "obsolete Android friend entry point")

    def test_friend_context_and_confirmation_tag_are_mandatory(self):
        data = check["PKG"] / "data"
        for line in ('"target_device" to peer.id.unhex()', '"room_context" to context.wire()'):
            self.reject("friend_entry_points", data / "RoomVerification.kt", line, "", "formal SAS binding")
        self.reject("friend_entry_points", data / "DevicePairing.kt", 'tag.size != 48', 'false', "tag check")

    def test_room_lifecycle_requires_full_calls(self):
        room = check["PKG"] / "media/SecureGroup.kt"
        for before, after, expected in (
            ("Op.BUILD, round, tags, material", "Op.BUILD, round, material", "BUILD needs 3 buffers"),
            ("callEmpty(Op.SWITCH_BEGIN, input.round)", "callEmpty(Op.SWITCH_BEGIN)", "SWITCH_BEGIN needs 1 buffer"),
            ("Op.ACTIVATE, input.round, built.hash, tags,", "Op.ACTIVATE, input.round, built.hash,",
             "ACTIVATE needs 4 buffers"),
            ("Op.SUSPEND, round.unhex(), byteArrayOf(0)", "Op.SUSPEND, round.unhex()", "SUSPEND needs 2 buffers"),
        ):
            with self.subTest(before=before):
                self.reject("room_buffers", room, before, after, expected)

    def test_active_trust_requires_a_round_and_a_bound_mask(self):
        report = check["PKG"] / "media/RoomReports.kt"
        self.reject("room_buffers", report, "Op.TRUST_SET, input.round, input.maskBytes(mask)",
                    "Op.TRUST_SET, input.round", "TRUST_SET needs 2 buffers")
        self.reject("room_buffers", report, "Op.TRUST_VIEW, input.round", "Op.TRUST_VIEW", "TRUST_VIEW needs 1 buffer")

    def test_directory_cannot_use_the_ordinary_body_or_events(self):
        for request in ('api.post("/status/targets").array()', 'api.events("/status/targets") {}'):
            with self.subTest(request=request):
                self.reject("routes", check["PKG"] / "data/Authorization.kt", "api.statusTargets(own)", request,
                            "finite Android POST /status/targets")

    def test_onboarding_passwords_stay_out_of_saved_state_and_cold_login_stays_conditional(self):
        self.reject("onboarding_safety", check["PKG"] / "ui/Setup.kt",
                    "remember(draft?.ref, draft?.exported, typePasswordMode) { TextFieldState() }",
                    "rememberTextFieldState()", "passwords and staged IDs must stay out of saved state")
        self.reject("onboarding_safety", check["PKG"] / "ui/Setup.kt",
                    "var name by remember { mutableStateOf(\"\") }",
                    "var name by rememberSaveable { mutableStateOf(\"\") }",
                    "passwords and staged IDs must stay out of saved state")
        self.reject("onboarding_safety", check["PKG"] / "ui/MainViewModel.kt",
                    "api.login(device, mode, ::requireClock)",
                    "api.login(device, LoginMode.Manual, ::requireClock)",
                    "conditional")
        self.reject("onboarding_safety", check["PKG"] / "data/IdentitySetup.kt",
                    "attempt(LoginMode.OnlyIfIdle)", "attempt(LoginMode.Manual)", "conditional")
        self.reject("onboarding_safety", check["PKG"] / "data/IdentitySetup.kt",
                    'e.code != "REUNLOCK_IDLE"', 'e.code != "DENIED"', "conditional")

    def test_mobile_privacy_rejects_saved_entry_id_logcat_and_system_volume_changes(self):
        self.reject("mobile_privacy", check["PKG"] / "ui/ChirpApp.kt",
                    "var audioEntry by remember(state.sessionId) { mutableStateOf(model.audioPageEntry) }",
                    "var audioEntry by rememberSaveable { mutableStateOf<String?>(null) }",
                    "savedInstanceState")
        self.reject("mobile_privacy", check["PKG"] / "media/RoomPresenceSounds.kt",
                    "track.play()",
                    "manager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 1, 0)",
                    "system volume")
        self.reject("mobile_privacy", check["PKG"] / "media/CallNotification.kt",
                    "NotificationCompat.VISIBILITY_PRIVATE",
                    "NotificationCompat.VISIBILITY_PUBLIC",
                    "notification must stay private")

    def test_apk_requires_bundled_third_party_licenses(self):
        notices = check["license_sources"]()
        self.assertEqual(len(notices), 6)
        sample = "assets/licenses/webrtc/LICENSE"
        for fault in ("none", "missing", "modified"):
            data = BytesIO()
            with ZipFile(data, "w") as archive:
                for asset, path in notices.items():
                    if asset == sample and fault == "missing":
                        continue
                    content = path.read_bytes()
                    archive.writestr(asset, b"altered" if asset == sample and fault == "modified" else content)
            with self.subTest(fault=fault), ZipFile(data) as archive:
                if fault == "none":
                    check["packaged_licenses"](archive, notices)
                else:
                    with self.assertRaisesRegex(SystemExit, "packaged license"):
                        check["packaged_licenses"](archive, notices)


if __name__ == "__main__":
    unittest.main()
