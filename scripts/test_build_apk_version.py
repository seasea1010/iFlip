# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the version build-apk.sh hands to Gradle, with and without Git history.

Gradle packs the APK now (app/build.gradle.kts reads VERSION_NAME and
VERSION_CODE from the environment), so the script is run against a stub
./gradlew that records the environment it was given and stops the build there,
before any native or guest part is needed. The default name is iFlip's own
(0.1.0-flip2, plus the short commit where there is one) and the default code is
the commit count, falling back to 1 with no history; either can be overridden.
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ("dirname", "rm", "mkdir", "cp", "ls", "sort", "tail", "head", "cat", "find")


class ApkVersion(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        (self.root / "scripts").mkdir()
        shutil.copy(Path(__file__).with_name("build-apk.sh"), self.root / "scripts")
        (self.root / "LICENSE").write_text("test\n")
        # A keystore already there, so the script does not call keytool.
        (self.root / "build").mkdir()
        (self.root / "build/debug.keystore").write_bytes(b"test")
        # An NDK-shaped SDK whose clang is not executable: the script warns about
        # the display link and goes on, as it does for every missing part.
        clang = (self.root / "sdk/ndk/29.0.14206865/toolchains/llvm/prebuilt"
                 / "linux-x86_64/bin/aarch64-linux-android29-clang")
        clang.parent.mkdir(parents=True)
        clang.write_text("")
        # Only the tools the script needs up to Gradle, so go and git are absent
        # unless a test adds git back.
        self.bin = self.root / "bin"
        self.bin.mkdir()
        for name in TOOLS:
            (self.bin / name).symlink_to(shutil.which(name))
        self.add_git()
        # Stop at Gradle, recording the version it would have packed with.
        gradlew = self.root / "gradlew"
        gradlew.write_text('#!/bin/sh\n'
                           'printf "%s\\n%s\\n%s\\n" "$VERSION_NAME" "$VERSION_CODE" "$*"'
                           ' > version-env.txt\n'
                           'exit 42\n')
        gradlew.chmod(0o755)
        self.env = dict(PATH=str(self.bin), HOME=str(self.root),
                        ANDROID_HOME=str(self.root / "sdk"),
                        GIT_CEILING_DIRECTORIES=str(self.root.parent),
                        GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="/dev/null")

    def add_git(self):
        git = self.bin / "git"
        if not git.exists():
            git.symlink_to(shutil.which("git"))

    def run_script(self, **overrides):
        done = subprocess.run(["/bin/sh", "scripts/build-apk.sh"], cwd=self.root,
                              env={**self.env, **overrides}, capture_output=True, text=True,
                              timeout=30)
        self.assertEqual(done.returncode, 42, done.stdout + done.stderr)
        name, code, args = (self.root / "version-env.txt").read_text().splitlines()
        self.assertIn(":app:assembleDebug", args)
        return name, code, done.stdout + done.stderr

    def check_version(self, name, code, **overrides):
        got_name, got_code, _ = self.run_script(**overrides)
        self.assertEqual((got_name, got_code), (name, code))

    def test_source_archive(self):
        name, code, output = self.run_script()
        self.assertEqual((name, code), ("0.1.0-flip2", "1"))
        self.assertIn("build-apk.sh: no git history: version code 1", output)
        # A missing part warns in the form the release workflow gates on,
        # the share payload included.
        self.assertIn("build-apk.sh: no build/guest-installer/share/Payload", output)

    def test_missing_git(self):
        (self.bin / "git").unlink()
        self.check_version("0.1.0-flip2", "1")

    def test_name_override(self):
        self.check_version("preview", "1", VERSION_NAME="preview")

    def test_code_override(self):
        self.check_version("0.1.0-flip2", "12", VERSION_CODE="12")

    def test_empty_part_warns_like_a_missing_one(self):
        ikernel = self.root / "build/android/ikernel"
        ikernel.parent.mkdir(parents=True)
        ikernel.touch()
        _, _, output = self.run_script()
        self.assertIn("build-apk.sh: no build/android/ikernel", output)
        self.assertFalse((self.root / "build/iflip-stage/jniLibs/arm64-v8a"
                          / "libikernel.so").exists())

    def test_checkout(self):
        def git(*args):
            return subprocess.run(
                ["git", "-c", "user.name=Test", "-c", "user.email=test@example.org", *args],
                cwd=self.root, env={**self.env, "PATH": os.environ["PATH"]},
                check=True, capture_output=True, text=True, timeout=30).stdout.strip()

        git("init")
        git("commit", "--allow-empty", "-m", "first")
        git("commit", "--allow-empty", "-m", "second")
        self.check_version(f"0.1.0-flip2+{git('rev-parse', '--short', 'HEAD')}", "2")
        self.check_version("release", "23", VERSION_NAME="release", VERSION_CODE="23")

    def test_gradle_reads_the_version_from_the_environment(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('environmentVariable("VERSION_NAME")', gradle)
        self.assertIn('environmentVariable("VERSION_CODE")', gradle)
        self.assertIn("versionName = versionNameProp", gradle)
        self.assertIn("versionCode = versionCodeProp", gradle)


if __name__ == "__main__":
    unittest.main()
