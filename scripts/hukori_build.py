#!/usr/bin/env python3
"""Stable repository entry for the Hukori build scheduling skill."""
from pathlib import Path
import runpy
import sys

GATE = Path(__file__).resolve().parent.parent / '.agents/skills/hukori-build-scheduler/scripts/build_gate.py'
_api = runpy.run_path(str(GATE))
guard_entry = _api['guard_entry']

if __name__ == '__main__':
    sys.exit(_api['main']())
