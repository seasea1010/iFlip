# SPDX-License-Identifier: GPL-3.0-or-later
"""Check that build-apk.sh runs its hidden-API leak check on the packed APK.

Gradle packs the APK now, so the check reads the classes*.dex back out of
build/apk/iflip.apk with the SDK's dexdump, after the pack. A Windows SDK
ships it as dexdump.exe, so the script has to look for that name too; with
neither name the check is skipped, but with a warning in the form the release
workflow gates on, never silently. Every dex in the APK is checked, not just
the first, and an APK with no dex in it fails rather than passing unchecked.
"""
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts" / "build-apk.sh"
LEAK = "Class descriptor : Landroid/net/wifi/IWifiManager;\n"
CLEAN = "Class descriptor : Ldev/seasea/iflip/HomeActivity;\n"


def gate_block():
    """The script's own lines that find dexdump and run the leak check."""
    lines = SCRIPT.read_text(encoding="utf-8").splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("BT_VERSION=")), None)
    if start is None:
        raise AssertionError("build-apk.sh: the dexdump check is not where this test expects it")
    for end in range(start, len(lines)):
        if lines[end].startswith("ls -l build/apk/iflip.apk"):
            return "\n".join(lines[start:end])
    raise AssertionError("build-apk.sh: the dexdump check has no end")


class DexdumpGate(unittest.TestCase):
    def run_gate(self, names, dexes):
        """Run the check with build-tools holding `names` and an APK holding `dexes`.

        names: the dexdump-shaped stubs in the build-tools directory.
        dexes: {file name: text the stub dexdump prints for it}.
        """
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            bt = root / "sdk/build-tools/37.0.0"
            bt.mkdir(parents=True)
            for name in names:
                tool = bt / name
                tool.write_text('#!/bin/sh\ncat "$1"\n')
                tool.chmod(0o755)
            apk_dir = root / "build/apk"
            apk_dir.mkdir(parents=True)
            with zipfile.ZipFile(apk_dir / "iflip.apk", "w") as apk:
                for name, text in dexes.items():
                    apk.writestr(name, text)
            script = ("set -e\n"
                      f"SDK={root}/sdk\n"
                      f"{gate_block()}\n"
                      'echo "gate passed"\n')
            done = subprocess.run(["sh", "-c", script], cwd=root, capture_output=True,
                                  text=True, timeout=30)
            return done.returncode, done.stdout + done.stderr

    def test_a_clean_apk_passes(self):
        code, output = self.run_gate(["dexdump"], {"classes.dex": CLEAN})
        self.assertEqual(code, 0, output)
        self.assertIn("gate passed", output)

    def test_a_leaked_stub_fails_the_build(self):
        code, output = self.run_gate(["dexdump"], {"classes.dex": LEAK})
        self.assertEqual(code, 1, output)
        self.assertIn("compile-only hidden-api stub leaked into classes.dex", output)

    def test_a_secondary_dex_is_checked_too(self):
        code, output = self.run_gate(["dexdump"],
                                     {"classes.dex": CLEAN, "classes2.dex": LEAK})
        self.assertEqual(code, 1, output)
        self.assertIn("compile-only hidden-api stub leaked into classes2.dex", output)
        code, output = self.run_gate(["dexdump"],
                                     {"classes.dex": CLEAN, "classes2.dex": CLEAN})
        self.assertEqual(code, 0, output)

    def test_a_leaked_stub_fails_the_build_with_dexdump_exe(self):
        code, output = self.run_gate(["dexdump.exe"], {"classes.dex": LEAK})
        self.assertEqual(code, 1, output)
        self.assertIn("compile-only hidden-api stub leaked", output)

    def test_no_dexdump_warns_and_skips(self):
        code, output = self.run_gate([], {"classes.dex": LEAK})
        self.assertEqual(code, 0, output)
        self.assertIn("gate passed", output)
        # The warning is in the form the release workflow treats as an error.
        self.assertIn("build-apk.sh: no dexdump in ", output)

    def test_an_apk_with_no_dex_fails(self):
        code, output = self.run_gate(["dexdump"], {"AndroidManifest.xml": "x"})
        self.assertEqual(code, 1, output)
        self.assertIn("no classes*.dex", output)


if __name__ == "__main__":
    unittest.main()
