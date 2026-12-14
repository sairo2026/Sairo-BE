import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


WRAPPER = Path(__file__).resolve().parents[1] / "run-ci-gradle.sh"


@unittest.skipUnless(shutil.which("bash"), "bash is required")
class GradleRetryTest(unittest.TestCase):
    def run_case(self, scenario):
        with tempfile.TemporaryDirectory(prefix="gradle-retry-test-") as directory:
            workspace = Path(directory)
            log = workspace / "calls"
            gradle = workspace / "gradlew"
            gradle.write_text(
                """#!/usr/bin/env bash
if [[ "${SAIRO_GRADLE_PLUGIN_CENTRAL_ALTERNATE:-false}" == true ]]; then
  printf 'plugin-alternate %s\n' "$*" >> "$TEST_CALLS"
elif [[ "${SAIRO_GRADLE_FORMATTER_CENTRAL_ALTERNATE:-false}" == true ]]; then
  printf 'formatter-alternate %s\n' "$*" >> "$TEST_CALLS"
elif [[ "${SAIRO_GRADLE_BOOT_CENTRAL_ALTERNATE:-false}" == true ]]; then
  printf 'boot-alternate %s\n' "$*" >> "$TEST_CALLS"
else
  printf '%s\n' "$*" >> "$TEST_CALLS"
fi
case "$(wc -l < "$TEST_CALLS" | tr -d ' '):$TEST_SCENARIO" in
  1:ok|2:offline_success|3:cache_miss) exit 0 ;;
  1:ordinary) echo 'An ordinary Gradle test failed'; exit 4 ;;
  1:other_host)
    echo "Could not GET 'https://example.test/maven2/formatter.pom'. Received status code 429 from server"
    exit 5 ;;
  1:formatter_cache_miss|1:formatter_unrelated_cache_miss)
    echo "Could not GET 'https://repo.maven.apache.org/maven2/com/google/googlejavaformat/google-java-format/1.28.0/google-java-format-1.28.0.pom'. Received status code 429 from server"
    exit 6 ;;
  1:boot_cache_miss|1:boot_unrelated_cache_miss)
    echo "Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-mail-test/4.1.2/spring-boot-starter-mail-test-4.1.2.pom'. Received status code 429 from server"
    exit 6 ;;
  1:plugin_cache_miss)
    echo "Could not resolve all artifacts for configuration 'classpath'."
    echo "Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/spring-core/7.0.10/spring-core-7.0.10.pom'. Received status code 429 from server"
    exit 6 ;;
  1:*)
    echo "Could not GET 'https://repo.maven.apache.org/maven2/formatter.pom'. Received status code 429 from server"
    exit 6 ;;
  2:cache_miss)
    echo 'No cached version of example:formatter:1 available for offline mode.'
    exit 7 ;;
  2:formatter_cache_miss)
    echo 'No cached version of com.google.googlejavaformat:google-java-format:1.28.0 available for offline mode.'
    exit 7 ;;
  2:formatter_unrelated_cache_miss|2:boot_unrelated_cache_miss)
    echo 'No cached version of other:dependency:1 available for offline mode.'
    exit 7 ;;
  2:boot_cache_miss)
    echo 'No cached version of org.springframework.boot:spring-boot-starter-mail-test:4.1.2 available for offline mode.'
    exit 7 ;;
  2:plugin_cache_miss)
    echo "Could not resolve all artifacts for configuration 'classpath'."
    echo 'No cached version of org.springframework:spring-core:7.0.10 available for offline mode.'
    exit 7 ;;
  3:formatter_cache_miss|3:formatter_unrelated_cache_miss|3:boot_cache_miss|3:boot_unrelated_cache_miss|3:plugin_cache_miss) exit 0 ;;
  2:offline_test_failed) echo 'A real test failed using cached dependencies'; exit 8 ;;
esac
exit 9
""",
                encoding="utf-8",
                newline="\n",
            )
            gradle.chmod(0o755)
            sleep = workspace / "sleep"
            sleep.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8", newline="\n")
            sleep.chmod(0o755)
            result = subprocess.run(
                ["bash", WRAPPER.as_posix(), "check", "bootJar", "--no-daemon"],
                cwd=workspace,
                env={**os.environ, "TEST_CALLS": log.as_posix(), "TEST_SCENARIO": scenario,
                     "SAIRO_GRADLE_FORMATTER_CENTRAL_ALTERNATE": "false",
                     "SAIRO_GRADLE_BOOT_CENTRAL_ALTERNATE": "false",
                     "SAIRO_GRADLE_PLUGIN_CENTRAL_ALTERNATE": "false",
                     "PATH": f"{workspace}{os.pathsep}{os.environ['PATH']}"},
                capture_output=True,
                text=True,
                timeout=15,
            )
            return result.returncode, log.read_text(encoding="utf-8").splitlines()

    def test_ordinary_outcomes_and_other_repositories_are_not_retried(self):
        online = "--console=plain check bootJar --no-daemon"
        for scenario, status in [("ok", 0), ("ordinary", 4), ("other_host", 5)]:
            with self.subTest(scenario=scenario):
                self.assertEqual((status, [online]), self.run_case(scenario))

    def test_official_429_retries_without_network_when_cache_is_usable(self):
        online = "--console=plain check bootJar --no-daemon"
        self.assertEqual((0, [online, online + " --offline"]), self.run_case("offline_success"))

    def test_offline_test_failure_is_not_confused_with_a_missing_dependency(self):
        online = "--console=plain check bootJar --no-daemon"
        self.assertEqual((8, [online, online + " --offline"]), self.run_case("offline_test_failed"))

    def test_missing_cache_gets_one_online_retry_with_original_tasks(self):
        online = "--console=plain check bootJar --no-daemon"
        self.assertEqual((0, [online, online + " --offline", online]), self.run_case("cache_miss"))

    def test_only_the_missing_rate_limited_formatter_uses_the_official_alternate_endpoint(self):
        online = "--console=plain check bootJar --no-daemon"
        self.assertEqual(
            (0, [online, online + " --offline", "formatter-alternate " + online]),
            self.run_case("formatter_cache_miss"),
        )
        self.assertEqual(
            (0, [online, online + " --offline", online]),
            self.run_case("formatter_unrelated_cache_miss"),
        )

    def test_only_the_missing_rate_limited_boot_group_uses_the_official_alternate_endpoint(self):
        online = "--console=plain check bootJar --no-daemon"
        self.assertEqual(
            (0, [online, online + " --offline", "boot-alternate " + online]),
            self.run_case("boot_cache_miss"),
        )
        self.assertEqual(
            (0, [online, online + " --offline", online]),
            self.run_case("boot_unrelated_cache_miss"),
        )

    def test_rate_limited_plugin_classpath_uses_the_official_alternate_endpoint(self):
        online = "--console=plain check bootJar --no-daemon"
        self.assertEqual(
            (0, [online, online + " --offline", "plugin-alternate " + online]),
            self.run_case("plugin_cache_miss"),
        )


if __name__ == "__main__":
    unittest.main()
