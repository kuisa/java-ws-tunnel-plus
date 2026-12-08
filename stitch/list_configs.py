#!/usr/bin/env python3
"""List the config names in stitch/configs (file name without the extension).

    list_configs.py [configs-dir] [only-this-one]

Prints a JSON array, suitable for feeding a GitHub Actions matrix.
"""
import glob
import json
import os
import sys

d = sys.argv[1] if len(sys.argv) > 1 else "stitch/configs"
only = sys.argv[2] if len(sys.argv) > 2 else ""

if only:
    names = [only]
else:
    names = sorted(
        os.path.basename(p)[: -len(".properties")]
        for p in glob.glob(os.path.join(d, "*.properties"))
    )

print(json.dumps(names))
