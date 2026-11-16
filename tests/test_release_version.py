"""Version allocation in isolated repositories; never creates project tags."""
import pathlib
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "scripts/next-version.py"


class ReleaseVersionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = pathlib.Path(self.temporary.name)
        self.git("init", "--quiet")
        self.git("config", "user.email", "test@example.invalid")
        self.git("config", "user.name", "Version test")
        (self.root / "VERSION").write_text("0.1.0\n")
        self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def commit(self):
        self.git("add", ".")
        self.git("commit", "--quiet", "--allow-empty", "-m", "test")

    def version(self):
        return subprocess.check_output(["python3", str(SCRIPT)], cwd=self.root, text=True).strip()

    def test_first_release_uses_seed(self):
        self.assertEqual(self.version(), "0.1.0")

    def test_patch_increases_numerically(self):
        self.git("tag", "v0.1.9")
        self.git("tag", "v0.1.10")
        self.commit()
        self.assertEqual(self.version(), "0.1.11")

    def test_rerun_reuses_annotated_tag(self):
        self.git("tag", "-a", "v0.1.4", "-m", "release")
        self.assertEqual(self.version(), "0.1.4")

    def test_unrelated_and_prerelease_tags_are_ignored(self):
        self.git("tag", "v8.0.0-beta")
        self.git("tag", "v01.0.0")
        self.git("tag", "other-9.0.0")
        self.commit()
        self.assertEqual(self.version(), "0.1.0")

    def test_minor_seed_can_advance_release_line(self):
        self.git("tag", "v0.1.9")
        (self.root / "VERSION").write_text("0.2.0\n")
        self.commit()
        self.assertEqual(self.version(), "0.2.0")

    def test_all_tags_reserve_versions_even_on_other_branches(self):
        original = self.git("rev-parse", "HEAD")
        self.commit()
        self.git("tag", "v0.1.7")
        self.git("checkout", "--quiet", "--detach", original)
        self.assertEqual(self.version(), "0.1.8")

    def test_invalid_seed_fails(self):
        (self.root / "VERSION").write_text("not-a-version\n")
        result = subprocess.run(["python3", str(SCRIPT)], cwd=self.root, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("VERSION must contain", result.stderr)

    def test_resuming_old_release_cannot_replace_latest(self):
        self.git("tag", "v0.1.0")
        original = self.git("rev-parse", "HEAD")
        self.commit()
        self.git("tag", "v0.1.1")
        self.git("checkout", "--quiet", "--detach", original)
        latest = subprocess.check_output(["python3", str(SCRIPT), "--latest"], cwd=self.root, text=True).strip()
        self.assertEqual(self.version(), "0.1.0")
        self.assertEqual(latest, "false")


if __name__ == "__main__":
    unittest.main()
