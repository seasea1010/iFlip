# SPDX-License-Identifier: GPL-3.0-or-later
"""Check how the runtime jars reach the compile and dex classpaths.

Gradle owns both now: build-apk.sh stages the native and guest parts and runs
./gradlew, and app/build.gradle.kts puts app/libs/runtime on the classpath as a
fileTree. A jar whose name holds a space is one fileTree entry, as it was one
path on the old hand-built javac classpath and in the old d8 argument file;
what must not come back is the script splitting names itself, or the bundled
androidx-annotation jar reaching the classpath beside Material's newer one.
The hidden-API stubs stay compile-only, which the dexdump check then verifies
in the packed APK (test_build_apk_dexdump.py).
"""
import fnmatch
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts" / "build-apk.sh"
GRADLE = ROOT / "app" / "build.gradle.kts"


def runtime_file_tree():
    """The include/exclude patterns of the libs/runtime fileTree, as written."""
    gradle = GRADLE.read_text(encoding="utf-8")
    block = re.search(r'fileTree\("libs/runtime"\)\s*\{(.*?)\}', gradle, re.DOTALL)
    if block is None:
        raise AssertionError("app/build.gradle.kts: no libs/runtime fileTree")
    includes = re.findall(r'include\("([^"]+)"\)', block.group(1))
    excludes = re.findall(r'exclude\("([^"]+)"\)', block.group(1))
    return includes, excludes


def on_classpath(name, includes, excludes):
    return (any(fnmatch.fnmatchcase(name, pattern) for pattern in includes)
            and not any(fnmatch.fnmatchcase(name, pattern) for pattern in excludes))


class RuntimeJars(unittest.TestCase):
    def test_the_file_tree_takes_jars_and_leaves_the_annotation_jar_out(self):
        includes, excludes = runtime_file_tree()
        self.assertEqual(includes, ["*.jar"])
        self.assertEqual(excludes, ["androidx-annotation-*.jar"])
        gradle = GRADLE.read_text(encoding="utf-8")
        self.assertIn('implementation(fileTree("libs/runtime")', gradle)

    def test_a_jar_name_with_a_space_stays_one_path(self):
        includes, excludes = runtime_file_tree()
        names = ["Library copy.jar", "plain.jar", "androidx-annotation-1.8.1.jar",
                 "notes.txt"]
        self.assertEqual([n for n in names if on_classpath(n, includes, excludes)],
                         ["Library copy.jar", "plain.jar"])

    def test_the_bundled_jars_match_the_patterns(self):
        includes, excludes = runtime_file_tree()
        jars = sorted(p.name for p in (ROOT / "app/libs/runtime").glob("*.jar"))
        self.assertTrue(jars, "app/libs/runtime holds no jars")
        taken = [n for n in jars if on_classpath(n, includes, excludes)]
        self.assertTrue(taken, "no bundled jar reaches the classpath")
        self.assertFalse([n for n in taken if n.startswith("androidx-annotation-")])

    def test_the_script_builds_no_classpath_of_its_own(self):
        script = SCRIPT.read_text(encoding="utf-8")
        self.assertIn("./gradlew --no-daemon :app:assembleDebug", script)
        for gone in ("RUNTIME_JARS", "JAVAC_CP", "dex-args.txt"):
            self.assertNotIn(gone, script)

    def test_the_hidden_api_stubs_are_compile_only(self):
        gradle = GRADLE.read_text(encoding="utf-8")
        self.assertIn('compileOnly(project(":hidden-api"))', gradle)
        settings = (ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('include(":hidden-api")', settings)


if __name__ == "__main__":
    unittest.main()
