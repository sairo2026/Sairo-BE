import sys
import tempfile
import unittest
from pathlib import Path
from xml.sax.saxutils import escape

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from failed_test_errors import CLASS_LIMIT, TOTAL_LIMIT, error_lines, summary

STAMP = "2027-01-01T05:58:18.127Z "
HANDLER = "c.s.b.g.error.GlobalExceptionHandler"
SECRETS = (
    "010-1234-5678",
    "person@example.test",
    "secret-token-value",
    "482913",
    "jdbc:postgresql",
    "문의 내용",
)


def report(folder, name, output, outcome="<failure>x</failure>"):
    (Path(folder) / f"TEST-{name}.xml").write_text(
        f'<testsuite name="{name}" tests="1"><testcase classname="{name}" name="t">{outcome}'
        f"</testcase><system-out>{escape(output)}</system-out></testsuite>",
        encoding="utf-8",
    )


class FailedTestErrorsTest(unittest.TestCase):
    def summarize(self, *reports):
        with tempfile.TemporaryDirectory() as folder:
            for item in reports:
                report(folder, *item)
            return summary(Path(folder).glob("TEST-*.xml"))

    def test_keeps_logger_exception_state_and_code_only(self):
        output = (
            f"{STAMP}ERROR [trace-482913] {HANDLER} : DB 처리 실패. traceId=secret-token-value"
            " failureType=CannotAcquireLockException sqlState=55P03 errorCode=RATE_LIMITED"
            " 010-1234-5678 person@example.test\n"
            f"{STAMP}ERROR [] {HANDLER} : 예상하지 못한 오류. 문의 내용 482913\n\n"
            "org.example.RedisFailureException: person@example.test jdbc:postgresql://db\n"
            "\tat org.example.Client.call(Client.java:10)\n"
            "Caused by: java.net.SocketException: secret-token-value\n"
        )
        lines = self.summarize(("com.example.FailedTest", output))
        self.assertEqual(
            lines,
            [
                f"ERROR com.example.FailedTest x1 {HANDLER} failureType=CannotAcquireLockException"
                " sqlState=55P03 errorCode=RATE_LIMITED",
                f"ERROR com.example.FailedTest x1 {HANDLER} org.example.RedisFailureException"
                " java.net.SocketException",
            ],
        )
        for secret in SECRETS:
            self.assertNotIn(secret, "\n".join(lines))

    def test_drops_values_that_do_not_have_the_expected_shape(self):
        output = (
            f"{STAMP}ERROR [] {HANDLER} : sqlState=482913 errorCode=482913 errorCode=Ab_cd"
            " failureType=person@example.test sqlState=secret-token-value\n"
            "person@example.test: secret-token-value\n"
            "example.test: 010-1234-5678\n"
        )
        self.assertEqual(error_lines(output), [HANDLER])

    def test_ignores_other_levels_and_their_exceptions(self):
        output = (
            f"{STAMP}ERROR [] a.b.First : x\n"
            f"{STAMP} WARN [] a.b.Second : sqlState=55P03\n"
            "java.lang.IllegalStateException: x\n"
            f"{STAMP} INFO [] a.b.Third : x\n"
        )
        self.assertEqual(error_lines(output), ["a.b.First"])

    def test_reports_only_failed_classes(self):
        output = f"{STAMP}ERROR [] a.b.Logger : x\n"
        self.assertEqual(self.summarize(("com.example.PassedTest", output, "")), [])
        self.assertEqual(self.summarize(("com.example.SkippedTest", output, "<skipped/>")), [])
        self.assertEqual(len(self.summarize(("com.example.BrokenTest", output, "<error/>"))), 1)

    def test_counts_repeats_and_limits_lines(self):
        repeated = f"{STAMP}ERROR [] a.b.Logger : x\n" * 500
        self.assertEqual(
            self.summarize(("com.example.NoisyTest", repeated)),
            ["ERROR com.example.NoisyTest x500 a.b.Logger"],
        )
        many = "".join(f"{STAMP}ERROR [] a.b.Logger{i} : x\n" for i in range(CLASS_LIMIT + 5))
        lines = self.summarize(("com.example.ManyTest", many))
        self.assertEqual(len(lines), CLASS_LIMIT + 1)
        self.assertEqual(lines[-1], "ERROR com.example.ManyTest +5 more kinds")
        lines = self.summarize(*((f"com.example.T{i}", many) for i in range(20)))
        self.assertEqual(len(lines), TOTAL_LIMIT + 1)

    def test_skips_unreadable_reports(self):
        with tempfile.TemporaryDirectory() as folder:
            (Path(folder) / "TEST-broken.xml").write_text("<testsuite", encoding="utf-8")
            self.assertEqual(summary(Path(folder).glob("TEST-*.xml")), [])

    def test_refuses_reports_with_a_document_type(self):
        body = '<testsuite name="a.B"><testcase><failure/></testcase><system-out>{}</system-out></testsuite>'
        output = f"{STAMP}ERROR [] a.b.First : x"
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "TEST-a.B.xml"
            target.write_text(body.format(output), encoding="utf-8")
            self.assertEqual(summary([target]), ["ERROR a.B x1 a.b.First"])
            for head in ("<!DOCTYPE testsuite>", '<!DOCTYPE testsuite [<!ENTITY x SYSTEM "file:///etc/hostname">]>'):
                target.write_text(head + body.format(output), encoding="utf-8")
                self.assertEqual(summary([target]), [])


if __name__ == "__main__":
    unittest.main()
