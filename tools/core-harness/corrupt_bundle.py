#!/usr/bin/env python3
"""Damaged copies of a signed core bundle, for the installer's recovery checks.

    corrupt_bundle.py <bundle.enginehost.tar.xz> <out folder>

Writes, from one real bundle, the two shapes a core install meets when something goes wrong, and
signs or publishes nothing:

  truncated.enginehost.tar.xz  the first half of the archive: a download cut off;
  tampered.enginehost.tar.xz   the same archive with its manifest changed by one trailing newline,
                               re-packed as the signer packs it (USTAR, xz): a manifest its
                               signature no longer covers.

conformance-emulator.sh installs both through the debug installer, which runs the production
installer, and fails unless both are refused and the core installed before them still runs.
Standard library only.
"""

import io
import os
import sys
import tarfile


def truncated(source, target):
    with open(source, "rb") as f:
        data = f.read()
    with open(target, "wb") as f:
        f.write(data[: len(data) // 2])


def tampered(source, target):
    with tarfile.open(source, "r:xz") as src, tarfile.open(target, "w:xz", format=tarfile.USTAR_FORMAT) as out:
        first = True
        for member in src:
            data = src.extractfile(member).read() if member.isfile() else None
            if first:
                if data is None:
                    raise SystemExit("the bundle does not start with its manifest")
                data += b"\n"
                member.size = len(data)
                first = False
            out.addfile(member, io.BytesIO(data) if data is not None else None)


def main(argv):
    if len(argv) != 3:
        raise SystemExit(__doc__.split("\n\n")[1])
    source, folder = argv[1], argv[2]
    os.makedirs(folder, exist_ok=True)
    truncated(source, os.path.join(folder, "truncated.enginehost.tar.xz"))
    tampered(source, os.path.join(folder, "tampered.enginehost.tar.xz"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
