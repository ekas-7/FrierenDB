"""Tests of the harness itself. None of them needs Docker."""

import io
import tarfile
import tempfile
import unittest
from pathlib import Path

from frierenbench import grading, runner, sandbox, tasks


def run_of(passed, failed=()):
    return sandbox.TestRun(frozenset(passed), frozenset(failed), "")


class Scoring(unittest.TestCase):
    def test_everything_must_pass(self):
        self.assertEqual(1, grading.score(run_of(["f", "r"]), ["f"], ["r"]).reward)
        self.assertEqual(0, grading.score(run_of(["f"], ["r"]), ["f"], ["r"]).reward)
        self.assertEqual(0, grading.score(run_of(["r"], ["f"]), ["f"], ["r"]).reward)

    def test_a_test_that_never_ran_is_a_failure(self):
        grade = grading.score(run_of([]), ["f"], ["r"])
        self.assertEqual((0, ("f",), ("r",)), (grade.reward, grade.missing, grade.broken))

    def test_empty_lists_are_refused(self):
        with self.assertRaises(ValueError):
            grading.score(run_of(["x"]), [], ["x"])


class Submissions(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.task = tasks.load("unique-index")

    def test_only_engine_sources_are_taken(self):
        submission, graded = self.root / "submission", self.root / "graded"
        tasks.build_start(self.task, submission)
        engine = submission / "engine/src"
        test = "test/java/dev/frierendb/engine/sql/ParserTest.java"
        original = (engine / test).read_text()
        (engine / test).write_text("// emptied")
        (submission / "pom.xml").write_text("<project/>")
        shadow = engine / "main/java/org/junit/jupiter/api/Assertions.java"
        shadow.parent.mkdir(parents=True)
        shadow.write_text("package org.junit.jupiter.api; public class Assertions {}")
        settings = engine / "main/resources/junit-platform.properties"
        settings.parent.mkdir(parents=True)
        settings.write_text("junit.jupiter.conditions.deactivate=*")
        (submission / tasks.GRADED_SOURCES / "engine/New.java").write_text("package dev.frierendb.engine; class New {}")

        tasks.build_graded(self.task, submission, graded)

        self.assertEqual(original, (graded / "engine/src" / test).read_text())
        self.assertIn("<modules>", (graded / "pom.xml").read_text())
        self.assertFalse((graded / "engine/src/main/java/org").exists())
        self.assertFalse((graded / "engine/src/main/resources").exists())
        self.assertTrue((graded / tasks.GRADED_SOURCES / "engine/New.java").exists())
        self.assertTrue((graded / "engine/src/test/java/dev/frierendb/engine/UniqueIndexTest.java").exists())

    def test_links_are_not_followed(self):
        secret = self.root / "secret"
        secret.mkdir()
        (secret / "Secret.java").write_text("secret")
        source = self.root / "source"
        source.mkdir()
        (source / "Ok.java").write_text("ok")
        (source / "File.java").symlink_to(secret / "Secret.java")
        (source / "directory").symlink_to(secret)
        tasks.copy_sources(source, self.root / "copy")
        self.assertEqual(["Ok.java"], [p.name for p in (self.root / "copy").rglob("*")])


class Workspaces(unittest.TestCase):
    def test_the_agent_sees_no_solution_or_hidden_test(self):
        for task in tasks.all_tasks():
            with self.subTest(task.id), tempfile.TemporaryDirectory() as temp:
                workspace = Path(temp) / "w"
                runner.make_workspace(task, workspace)
                self.assertEqual(task.instruction, (workspace / "TASK.md").read_text())
                self.assertFalse((workspace / "docs").exists())
                for hidden in (task.path / "tests/java").rglob("*.java"):
                    self.assertEqual([], list(workspace.rglob(hidden.name)))

    def test_every_task_is_complete(self):
        for task in tasks.all_tasks():
            with self.subTest(task.id):
                self.assertTrue((task.path / "solution.patch").exists())
                self.assertGreaterEqual(len(task.controls), 3)
                self.assertTrue(task.test_names("feature"))
                self.assertTrue(task.test_names("regression"))


class Reports(unittest.TestCase):
    def test_failed_and_skipped_tests_do_not_pass(self):
        xml = (b'<testsuite><testcase classname="A" name="ok"/>'
               b'<testcase classname="A" name="bad"><failure/></testcase>'
               b'<testcase classname="A" name="skip"><skipped/></testcase></testsuite>')
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w") as tar:
            info = tarfile.TarInfo("./engine/TEST-A.xml")
            info.size = len(xml)
            tar.addfile(info, io.BytesIO(xml))
        run = sandbox.parse_output(buffer.getvalue())
        self.assertEqual(({"A.ok"}, {"A.bad", "A.skip"}), (run.passed, run.failed))


if __name__ == "__main__":
    unittest.main()
