#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Writes iFlip's own mark: two panels opening around a hinge, seen from the side.

Outputs assets/iflip-logo.svg and assets/iflip-boot.svg (the same picture).
The launcher icon vectors in app/res/drawable/ic_launcher_*.xml are the same
drawing by hand; keep them in step when this changes.
"""
import os

SVG = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
<rect width="108" height="108" rx="24" fill="#123B3C"/>
<g transform="rotate(-32 38 54)"><path d="M38 44.5h42a6 6 0 0 1 6 6v7a6 6 0 0 1-6 6H38z" fill="#FFFFFF"/></g>
<g transform="rotate(32 38 54)"><path d="M38 44.5h42a6 6 0 0 1 6 6v7a6 6 0 0 1-6 6H38z" fill="#9FD8CB"/></g>
<circle cx="38" cy="54" r="7.5" fill="#E4573D"/>
</svg>
"""

def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    for name in ("iflip-logo.svg", "iflip-boot.svg"):
        with open(os.path.join(root, "assets", name), "w") as f:
            f.write(SVG)

if __name__ == "__main__":
    main()
