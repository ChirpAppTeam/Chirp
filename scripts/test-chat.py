#!/usr/bin/env python3
"""Check the V6 chat ratchet and native voice transforms, then exchange live audio, text and files."""
from pathlib import Path
import runpy
import subprocess

ROOT = Path(__file__).resolve().parents[1]

if __name__ == "__main__":
    subprocess.run(["swift", "test", "--package-path", "Client/apple", "--filter",
                    "chatLimits|chatIsBound|twoDevicesRequirePairwiseConsent|descriptorBinds"], cwd=ROOT, check=True)
    subprocess.run(["swift", "test", "--package-path", "Client/apple/Voice"], cwd=ROOT, check=True)
    subprocess.run(["swift", "test", "--package-path", "Client/apple/MediaChecks"], cwd=ROOT, check=True)
    runpy.run_path(str(ROOT / "scripts/test-v5-docker.py"), run_name="__main__")
