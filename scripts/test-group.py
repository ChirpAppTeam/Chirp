#!/usr/bin/env python3
"""Check V6 pairwise authentication, admission, leases and the live ten-member rotation."""
from pathlib import Path
import runpy
import subprocess

ROOT = Path(__file__).resolve().parents[1]

if __name__ == "__main__":
    checks = (
        "twoDevicesRequirePairwiseConsent|roomSnapshotsSeparate|profileRosterAndMutualProgress|"
        "switchAndPermitsMatchGoBytes|rotationHTTPAndNativeClockBytes|waitingMatchesGoSnapshots|"
        "admissionTrustRowsDoNotSubstitute|renewalAfterSleep|expiredOrRevokedGate|mediaLeaseCannot|"
        "continuousGrantPreserves|healthyRotationRushes|regularRenewalBudgets|"
        "delayedRotationReportsExpire|roomPairsSurviveRotation|"
        "replacedRenewalWaitsForSwitch|lostRotationConfirmation|confirmedPresence"
    )
    subprocess.run(["swift", "test", "--package-path", "Client/apple", "--filter", checks], cwd=ROOT, check=True)
    runpy.run_path(str(ROOT / "scripts/test-v5-docker.py"), run_name="__main__")
