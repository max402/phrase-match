#!/usr/bin/env python3
"""Offline tests for .github/scripts/run-backend-tests.sh.

Run from the repository root:

    python3 -m unittest discover -s .github/scripts -p test_run_backend_tests.py

Each test builds a temporary workspace with fake ``gradlew`` and ``sleep``
executables (recorded invocation logs plus scripted per-attempt output and
exit codes), runs the real wrapper against it, and asserts on the Gradle
invocation count, the sleep argument, the Gradle User Home seen by every
attempt, and the wrapper exit status. No network access is needed.
"""

import os
import stat
import subprocess
import tempfile
import unittest

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
WRAPPER = os.path.join(SCRIPT_DIR, "run-backend-tests.sh")

# The failure observed in the issue #179 job: a cache miss fetching the
# Actuator POM from Maven Central gets HTTP 429 while :compileClasspath
# resolves.
MAVEN_429_OUTPUT = """\

> Task :compileKotlin FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':compileKotlin'.
> Could not resolve all files for configuration ':compileClasspath'.
   > Could not download spring-boot-starter-actuator-3.5.16.pom \
(org.springframework.boot:spring-boot-starter-actuator:3.5.16)
      > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/\
boot/spring-boot-starter-actuator/3.5.16/\
spring-boot-starter-actuator-3.5.16.pom'.
         > Received status code 429 from server: Too Many Requests

BUILD FAILED in 12s
"""

# A 429 with the same shape, but from a host other than Maven Central.
OTHER_HOST_429_OUTPUT = """\

> Task :compileKotlin FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':compileKotlin'.
> Could not resolve all files for configuration ':compileClasspath'.
   > Could not download example-1.0.pom (com.example:example:1.0)
      > Could not HEAD 'https://repo.other-mirror.test/maven2/com/example/\
example/1.0/example-1.0.pom'.
         > Received status code 429 from server: Too Many Requests

BUILD FAILED in 9s
"""

# A test assertion failure. It even mentions a bare 429, but never the
# 'Received status code 429' rate-limit phrasing and never a Maven Central
# GET/HEAD failure, so it must not trigger a retry.
ASSERTION_FAILURE_OUTPUT = """\

BackendServiceTest > greeting FAILED
    org.opentest4j.AssertionFailedError: expected: <200> but was: <429>

> Task :test FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':test'.
> There were failing tests. See the report at: build/reports/tests/test/index.html

BUILD FAILED in 30s
"""

SUCCESS_OUTPUT = """\

> Task :test

BUILD SUCCESSFUL in 12s
"""

FAKE_GRADLEW = """\
#!/usr/bin/env bash
set -u
count_file="$HARNESS_DIR/gradle-attempts"
attempt=$(( $(cat "$count_file" 2>/dev/null || echo 0) + 1 ))
echo "$attempt" > "$count_file"
printf '%s\\n' "$*" >> "$HARNESS_DIR/gradle-args"
printf '%s\\n' "${GRADLE_USER_HOME-<unset>}" >> "$HARNESS_DIR/gradle-user-home"
if [ -f "$HARNESS_DIR/out.$attempt" ]; then
  cat "$HARNESS_DIR/out.$attempt"
fi
exit "$(cat "$HARNESS_DIR/code.$attempt" 2>/dev/null || echo 0)"
"""

FAKE_SLEEP = """\
#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$HARNESS_DIR/sleep-args"
"""


def _write_executable(path, body):
    with open(path, "w") as handle:
        handle.write(body)
    os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class WrapperTestBase(unittest.TestCase):
    def run_wrapper(self, attempts):
        """Run the wrapper against fakes scripted by ``attempts``.

        ``attempts`` maps a 1-based attempt number to (output, exit_code).
        Returns (exit_status, harness_dir).
        """
        temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(temp_dir.cleanup)
        harness_dir = temp_dir.name
        fake_bin = os.path.join(harness_dir, "bin")
        os.mkdir(fake_bin)
        # The wrapper runs ./gradlew from the working directory, exactly as
        # the workflow does from backend/.
        _write_executable(os.path.join(harness_dir, "gradlew"), FAKE_GRADLEW)
        _write_executable(os.path.join(fake_bin, "sleep"), FAKE_SLEEP)

        gradle_user_home = os.path.join(harness_dir, "gradle-user-home")
        env = dict(os.environ)
        env["HARNESS_DIR"] = harness_dir
        env["PATH"] = fake_bin + os.pathsep + env["PATH"]
        env["GRADLE_USER_HOME"] = gradle_user_home

        for attempt, (output, exit_code) in attempts.items():
            if output is not None:
                with open(
                    os.path.join(harness_dir, "out.%d" % attempt), "w"
                ) as handle:
                    handle.write(output)
            if exit_code is not None:
                with open(
                    os.path.join(harness_dir, "code.%d" % attempt), "w"
                ) as handle:
                    handle.write(str(exit_code))

        result = subprocess.run(
            ["bash", WRAPPER],
            cwd=harness_dir,
            env=env,
            capture_output=True,
            text=True,
            timeout=120,
        )
        return result, harness_dir

    def _read_lines(self, harness_dir, name):
        path = os.path.join(harness_dir, name)
        if not os.path.exists(path):
            return []
        with open(path) as handle:
            return [line for line in handle.read().splitlines() if line]

    def assert_gradle_invoked(self, harness_dir, expected_count):
        args = self._read_lines(harness_dir, "gradle-args")
        self.assertEqual(
            len(args),
            expected_count,
            "expected %d gradlew invocations, got %r" % (expected_count, args),
        )
        return args


class RunBackendTestsTest(WrapperTestBase):
    def test_first_attempt_success(self):
        result, harness_dir = self.run_wrapper({1: (SUCCESS_OUTPUT, None)})
        self.assertEqual(result.returncode, 0, result.stderr)
        args = self.assert_gradle_invoked(harness_dir, 1)
        self.assertEqual(args[0], "test --console=plain")
        self.assertEqual(self._read_lines(harness_dir, "sleep-args"), [])

    def test_maven_429_then_success(self):
        result, harness_dir = self.run_wrapper(
            {
                1: (MAVEN_429_OUTPUT, 1),
                2: (SUCCESS_OUTPUT, None),
            }
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        args = self.assert_gradle_invoked(harness_dir, 2)
        # The retry runs the identical command.
        self.assertEqual(args[0], args[1])
        self.assertEqual(args[1], "test --console=plain")
        # One sleep, with the 30 second argument.
        self.assertEqual(self._read_lines(harness_dir, "sleep-args"), ["30"])
        # Both attempts share the same Gradle User Home.
        homes = self._read_lines(harness_dir, "gradle-user-home")
        self.assertEqual(len(homes), 2)
        self.assertEqual(homes[0], homes[1])
        self.assertIn("retrying", result.stdout.lower())

    def test_repeated_429(self):
        result, harness_dir = self.run_wrapper(
            {
                1: (MAVEN_429_OUTPUT, 1),
                2: (MAVEN_429_OUTPUT, 2),
            }
        )
        # The retry happens exactly once; the final status is the second
        # invocation's exit status.
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assert_gradle_invoked(harness_dir, 2)
        self.assertEqual(self._read_lines(harness_dir, "sleep-args"), ["30"])

    def test_assertion_failure_no_retry(self):
        result, harness_dir = self.run_wrapper(
            {1: (ASSERTION_FAILURE_OUTPUT, 1)}
        )
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assert_gradle_invoked(harness_dir, 1)
        self.assertEqual(self._read_lines(harness_dir, "sleep-args"), [])

    def test_429_from_other_host_no_retry(self):
        # Includes a :compileClasspath failure so only the host distinguishes
        # this from the retryable Maven Central case.
        result, harness_dir = self.run_wrapper(
            {1: (OTHER_HOST_429_OUTPUT, 1)}
        )
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assert_gradle_invoked(harness_dir, 1)
        self.assertEqual(self._read_lines(harness_dir, "sleep-args"), [])

    def test_maven_429_with_compile_classpath_warning_no_retry(self):
        output = MAVEN_429_OUTPUT.replace(
            "> Could not resolve all files for configuration ':compileClasspath'.",
            "Warning: configuration ':compileClasspath' is deprecated.",
        )
        result, harness_dir = self.run_wrapper({1: (output, 1)})
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assert_gradle_invoked(harness_dir, 1)
        self.assertEqual(self._read_lines(harness_dir, "sleep-args"), [])


if __name__ == "__main__":
    unittest.main()
