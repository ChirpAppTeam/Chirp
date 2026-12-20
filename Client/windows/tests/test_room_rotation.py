import unittest

from measure_room_rotation import check_soak, correlate, cutover_permit, directions, intervals, missing


class RotationObservations(unittest.TestCase):
    def test_soak_counts_real_chain_and_separate_echo_deadlines(self):
        windows = [dict(entry=i, old=a, new=b, reason="scheduled_rotation", activation=0,
                        paths=[dict(kind="auth", peer=j, gap=20) for j in range(3) if i != j],
                        firstPermit=dict(grantMS=2980, installed=20, proofMS=995), permit=dict(installed=2000),
                        controls=[dict(id=j, trustMSEchoUS=301000, audioMSEchoUS=301000) for j in range(3)])
                   for i in range(3) for a, b in [(8, 2), (2, 6)]]
        report = dict(failed=False, windows=windows)
        self.assertEqual(check_soak(report, 2), (6, 12))
        windows[0]["controls"][1]["audioMSEchoUS"] = 995020  # equality is expired
        windows[1]["firstPermit"].update(grantMS=0, proofMS=0)
        self.assertEqual(check_soak(report, 2), (5, 9))
        with self.assertRaises(ValueError):
            check_soak(report, 100)
        windows[0]["new"] = 7
        with self.assertRaises(ValueError):
            check_soak(report, 2)
        windows[0]["new"] = 2
        windows[0]["paths"].pop()
        with self.assertRaises(ValueError):
            check_soak(report, 2)

    def test_direction_comparison_uses_slots_and_local_order(self):
        def trial(own, peer):
            period = dict(count=10, p50=20, p95=21, p100=25)
            switches = [dict(entry=entry, slot=slot, us=us, candidate="rotate", round=number)
                        for entry, slot in [(own, 0), (peer, 1)] for number, us in [(9, 100), (3, 200)]]
            windows = [dict(entry=own, new=number, samples=5, pending=[], unreadySamples=0,
                            controls=[dict(id=peer, mic=[], listening=[])],
                            paths=[dict(kind="auth", peer=peer, stable=period, cutover=period,
                                        last=-10, first=gap - 10, gap=gap)]) for number, gap in [(3, 40), (9, 20)]]
            return directions(dict(windows=windows, switches=switches))

        result = trial(1, 2)
        self.assertEqual(result, trial(7, 3))
        self.assertEqual(result[1, 0, "auth", 1]["gapUS"], 20)
        self.assertEqual(result[2, 0, "auth", 1]["gapUS"], 40)

    def test_repeated_and_censored(self):
        rows = [{"at": i // 2, "mic": state}
                for i, state in enumerate([None, False, False, None, True, None])]
        self.assertEqual(missing(rows, lambda row: row["mic"] is None),
                         [[None, 0], [1, 2], [2, None]])
        self.assertEqual(intervals([0, 0, 10, 20], (0, 20)), {"count": 3, "p50": 0, "p95": 10, "p100": 10})

    def test_cutover_permit_is_not_ordinary_refresh(self):
        switch = dict(entry=3, round=7, us=5000)
        marks = [dict(switch, kind="challenge", us=500), dict(switch, kind="freeze", us=2000),
                 dict(switch, kind="firstPermit", us=5200, grantMS=2861, proofMS=819, oldMS=910),
                 dict(switch, kind="firstPermit", entry=1, us=5300)]
        requests = [dict(switch, us=5800), dict(switch, round=6, us=5900), dict(switch, us=106000)]
        self.assertIsNone(cutover_permit([], requests, switch))
        self.assertEqual(cutover_permit(marks, requests, switch),
                         dict(challenge=-4500, freeze=-3000, installed=200, grantMS=2861,
                              proofMS=819, oldMS=910, ordinaryStarts=[800, 101000]))

    def test_replacement_requires_same_entry_base_and_target(self):
        for candidate, reason, cause in [("rotate", "scheduled_rotation", "scheduled_rotation"),
                                         ("rotate", "recovery", "recovery"),
                                         ("add", "members_changed", "add")]:
            with self.subTest(candidate=candidate, reason=reason):
                event = dict(kind="switch", entry=1, base=10, round=11, candidate=candidate, us=100)
                old = dict(kind="permit", entry=1, round=10, replacement=11, result="suspended_409",
                           retired="", reason="", reply=90, generation=7)
                new = dict(old, round=11, replacement=0, result="applied", reason=reason, generation=8)
                rows, _ = correlate([old, event, dict(event, kind="activated", us=105), new,
                                     dict(old, result="retired_409", retired="superseded", reply=111),
                                     dict(old, entry=2), dict(old, round=9), dict(old, replacement=12)])
                self.assertEqual([p.get("cause") for p in rows], [cause, None, cause, *["unknown"] * 3])
                self.assertEqual(rows[0]["replyMinusSwitch"], -10)
                self.assertEqual(rows[2]["replyMinusActivation"], 6)
                self.assertEqual(rows[1]["origin"], cause)
                self.assertEqual(correlate([old, event])[1][0]["reason"],
                                 "unknown" if candidate == "rotate" else "add")


if __name__ == "__main__":
    unittest.main()
