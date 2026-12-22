import os
import re
import unittest

import ci_scope

HERE = os.path.dirname(os.path.abspath(__file__))


def needs(selected, **results):
    chosen = set(selected)
    out = {"scope": {"result": "success",
                     "outputs": {j: "true" if j in chosen else "false" for j in ci_scope.JOBS}},
           "workflows": {"result": "success"}}
    for job in ci_scope.JOBS:
        out[job] = {"result": results.get(job, "success" if job in chosen else "skipped")}
    return out


class SelectTest(unittest.TestCase):
    def test_each_folder_selects_the_suites_that_read_it(self):
        for path, want in {
            "backend/src/main/kotlin/A.kt": {"backend", "smoke"},
            "compose.yaml": {"backend", "smoke"},
            "scripts/poc-smoke.py": {"smoke"},
            "scripts/live/evaluate.py": set(),
            "web/server.mjs": {"web"},
            "ios/PhraseMatch/App.swift": {"ios"},
            "macos/Package.swift": {"macos", "ios"},
            "docs/plan/x.md": set(),
            "README.md": set(),
            "android/app/build.gradle.kts": set(),
        }.items():
            self.assertEqual(ci_scope.select([path]), want, path)

    def test_shared_unknown_and_empty_changes_run_everything(self):
        for paths in (["contract/card.schema.json"], [".github/workflows/ci.yml"],
                      [".github/pull_request_template.md"], ["newthing/x"],
                      ["backendish/x"], []):
            self.assertEqual(ci_scope.select(paths), set(ci_scope.JOBS), paths)
        self.assertEqual(ci_scope.select(["README.md"], everything=True), set(ci_scope.JOBS))

    def test_a_mixed_change_is_the_union(self):
        self.assertEqual(ci_scope.select(["web/a.mjs", "ios/b.swift", "docs/c.md"]), {"web", "ios"})


class GateTest(unittest.TestCase):
    def test_passes_when_selected_jobs_pass_and_the_rest_are_skipped(self):
        self.assertEqual(ci_scope.gate(needs(["backend", "smoke"])), [])
        self.assertEqual(ci_scope.gate(needs([])), [])

    def test_a_selected_job_that_did_not_succeed_fails(self):
        for result in ("failure", "cancelled", "skipped"):
            self.assertEqual(ci_scope.gate(needs(["ios"], ios=result)), ["ios: " + result])

    def test_a_broken_selection_fails(self):
        self.assertEqual(ci_scope.gate({"scope": {"result": "failure"}}), ["scope: failure"])
        self.assertTrue(ci_scope.gate({"scope": {"result": "success", "outputs": {}}}))

    def test_an_always_on_job_must_pass(self):
        doc = needs([])
        doc["workflows"]["result"] = "failure"
        self.assertEqual(ci_scope.gate(doc), ["workflows: failure"])


class WorkflowTest(unittest.TestCase):
    def test_the_workflow_wires_every_job(self):
        with open(os.path.join(HERE, "..", "workflows", "ci.yml")) as f:
            text = f.read()
        jobs = set(re.findall(r"^  ([a-z_]+):$", text.split("\njobs:\n", 1)[1], re.M))
        self.assertEqual(jobs, set(ci_scope.JOBS) | {"scope", "workflows", "gate"})
        gated = re.search(r"^  gate:\n(?:    .*\n)*?    needs: \[(.*)\]", text, re.M).group(1)
        self.assertEqual({j.strip() for j in gated.split(",")}, jobs - {"gate"})
        for job in ci_scope.JOBS:
            self.assertIn("needs.scope.outputs.%s == 'true'" % job, text)
            self.assertIn("%s: ${{ steps.select.outputs.%s }}" % (job, job), text)


if __name__ == "__main__":
    unittest.main()
