"""Prepare the resource-bearing folders in a disposable Xcode test project."""
from pathlib import Path
import shutil


def copy_test_sources(target: Path) -> None:
    source = Path(__file__).resolve().parents[1] / "Client/apple"
    # Xcode resolves nested asset links relative to the temporary project
    # during Copy Bundle Resources. Materialize the shared art, sounds and
    # protocol fixtures at their actual destinations in this test copy.
    for name in ("Shared", "Tests"):
        destination = target / name
        if destination.is_symlink():
            if destination.resolve() != source / name:
                raise ValueError(f"Unexpected test source link: {destination}")
            destination.unlink()
        shutil.copytree(source / name, destination, dirs_exist_ok=True)
