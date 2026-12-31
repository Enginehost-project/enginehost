#!/usr/bin/env python3
"""Detection through Enginehost's real launch entry: a folder that fits more than one game.

Each fixture folder (paths ON THE DEVICE) is launched through dev.enginehost.LAUNCH, as a
frontend launches a game, and passes when the screen then shows the text it should: for an
ambiguous folder, Game setup's "Which game is this?" choice, never a game started on the first
candidate by name and never a blank form (docs/conformance-test-games.md, "Detection"). No core
runs: the launch stops at Game setup before one is chosen. Standard library only.

    python3 detection_check.py --out results/detection FOLDER=TEXT [FOLDER=TEXT ...]
"""

import argparse
import json
import os
import shlex
import sys

from core_harness import LAUNCH_ACTION, PACKAGE, Device, centre_of, wait_until


def check(device, folder, expected, seconds):
    """Launches [folder] and waits for a screen element whose text is exactly [expected]."""
    device.shell("am force-stop %s" % PACKAGE)
    device.shell("am start -a %s --es path %s" % (LAUNCH_ACTION, shlex.quote(folder)))
    seen = {"ui": ""}

    def shown():
        seen["ui"] = device.ui_text()
        return centre_of(seen["ui"], expected) is not None

    passed = wait_until(shown, seconds, every=2)
    return passed, seen["ui"], device.focused()


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--out", required=True)
    ap.add_argument("--adb", default="adb")
    ap.add_argument("--serial")
    ap.add_argument("--seconds", type=int, default=45)
    ap.add_argument("cases", nargs="+", help="FOLDER=TEXT: a folder on the device and the text its launch must show")
    args = ap.parse_args(argv)

    device = Device(args.adb, args.serial)
    os.makedirs(args.out, exist_ok=True)
    results = []
    for case in args.cases:
        folder, _, expected = case.partition("=")
        passed, ui, focused = check(device, folder, expected, args.seconds)
        name = os.path.basename(folder.rstrip("/"))
        with open(os.path.join(args.out, "%s-screen-ui.xml" % name), "w") as f:
            f.write(ui)
        results.append({"folder": folder, "expected": expected, "passed": passed, "focused": focused})
        print("%s %s: expected %r on screen; focused %s" % ("PASS" if passed else "FAIL", folder, expected, focused))
    device.shell("am force-stop %s" % PACKAGE)
    with open(os.path.join(args.out, "report.json"), "w") as f:
        json.dump(results, f, indent=2)
    return 0 if all(r["passed"] for r in results) else 1


if __name__ == "__main__":
    sys.exit(main())
