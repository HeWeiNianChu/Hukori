#!/usr/bin/env python3
"""Stable repository entry for the Hukori build scheduling skill."""
import os
from pathlib import Path
import runpy
import sys

GATE = Path(__file__).resolve().parent.parent / '.agents/skills/hukori-build-scheduler/scripts/build_gate.py'
if os.environ.get('GITHUB_ACTIONS') == 'true' or not GATE.is_file():
    # The public Gradle project has no workstation scheduler. Its native
    # producers only import this guard. Never pretend a CLI command ran.
    def guard_entry(*args, **kwargs):
        return None

    if __name__ == '__main__':
        sys.exit('This checkout uses ./gradlew directly')
else:
    _api = runpy.run_path(str(GATE))
    guard_entry = _api['guard_entry']
    if __name__ == '__main__':
        sys.exit(_api['main']())
