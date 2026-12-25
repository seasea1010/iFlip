#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Writes iFlip's own mark: a flip phone opening, an apple on its lower half.

Outputs assets/iflip-logo.svg and assets/iflip-boot.svg (the same picture).
The launcher icon vectors in app/res/drawable/ic_launcher_*.xml are the same
drawing by hand; keep them in step when this changes.
"""
import os

SVG = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
<rect width="108" height="108" rx="24" fill="#0B3B39"/>
<path d="M34 14h40a8 8 0 0 1 8 8v26H26V22a8 8 0 0 1 8-8z" fill="#F5F5F7"/>
<path d="M26 56h56v30a8 8 0 0 1-8 8H34a8 8 0 0 1-8-8z" fill="#D8E6E2"/>
<path d="M26 50h56v4H26z" fill="#0B3B39"/>
<path d="M54 66c3-4 9-5 13-2 6 4 7 12 3 18-3 5-8 8-12 6-2-1-6-1-8 0-4 2-9-1-12-6-4-6-3-14 3-18 4-3 10-2 13 2z" fill="#E5484D"/>
<path d="M55 65c1-6 6-10 12-10 0 6-5 10-12 10z" fill="#2E9E5B"/>
</svg>
"""

def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    for name in ("iflip-logo.svg", "iflip-boot.svg"):
        with open(os.path.join(root, "assets", name), "w") as f:
            f.write(SVG)

if __name__ == "__main__":
    main()
