#!/usr/bin/env python3
"""Compatible guarded entry; Android file workers default to ARM64 / API 26."""
import sys
from build_native import main

if __name__ == '__main__':
    sys.argv[1:1] = ['--kind', 'file-worker']
    main()
