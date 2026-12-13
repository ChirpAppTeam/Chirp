#!/usr/bin/env python3
"""Exercise the Apple clients against an isolated, authenticated V6 gateway."""
import argparse
from pathlib import Path
import runpy
import subprocess

ROOT = Path(__file__).resolve().parents[1]

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", choices=["admission", "attachments", "authorization"])
    suite = parser.parse_args().suite
    if suite == "authorization":
        subprocess.run(["python3", "Client/apple/Scripts/test-stage4.py"], cwd=ROOT, check=True)
    else:
        # File grants require live room membership, current status and an open
        # event stream. Both checks use the same authenticated room exercise.
        pattern = "attachment|Attachment|descriptorBinds" if suite == "attachments" else "roomSnapshot|Lobby|mediaLease"
        subprocess.run(["swift", "test", "--package-path", "Client/apple", "--filter", pattern], cwd=ROOT, check=True)
        runpy.run_path(str(ROOT / "scripts/test-v5-docker.py"), run_name="__main__")
