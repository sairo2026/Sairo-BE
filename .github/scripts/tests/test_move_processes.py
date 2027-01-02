from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


BASH = shutil.which("bash")
SCRIPT = Path(__file__).resolve().parents[1] / "move_processes.sh"
FAKE = r"""
source "$1"
cd "$2"
sleep() { :; }
sudo() {
  if [[ "$1" == cat ]]; then
    [[ -e deny ]] && return 1
    command cat "$2"
    return
  fi
  local pid
  read -r pid
  if [[ "$pid" == "$STUCK" ]]; then return 1; fi
  sed -i "/^$pid\$/d" origin/cgroup.procs
  if [[ "$pid" == "$GONE" ]]; then return 1; fi
  echo "$pid" >> moved.txt
  if [[ -n "$LATE" && ! -e late ]]; then
    touch late
    echo "$LATE" >> origin/cgroup.procs
  fi
  if [[ -n "$REMOVE" && ! -s origin/cgroup.procs ]]; then rm -r origin; fi
}
STUCK="$3" GONE="$4" LATE="$5" REMOVE="$6"
[[ "$7" == deny ]] && touch deny
move_processes origin target DB report.txt
"""


@unittest.skipUnless(BASH, "bash 필요")
class MoveProcessesTest(unittest.TestCase):
    def move(self, stuck="", gone="", late="", remove="", deny="", members="999999991\n999999992\n"):
        with tempfile.TemporaryDirectory() as root:
            work = Path(root)
            (work / "origin").mkdir()
            (work / "target").mkdir()
            (work / "origin" / "cgroup.procs").write_text(members, newline="\n")
            fake = work / "fake.sh"
            fake.write_text(FAKE, encoding="utf-8", newline="\n")
            done = subprocess.run(
                [BASH, fake.as_posix(), SCRIPT.as_posix(), work.as_posix(),
                 stuck, gone, late, remove, deny],
                capture_output=True,
                encoding="utf-8",
            )
            return done.returncode, (work / "report.txt").read_text(encoding="utf-8").strip()

    def test_moves_every_process(self):
        self.assertEqual(
            (0, "DB 프로세스 이동 성공: 옮김 2개, 그사이 끝남 0개, 남음 0개"), self.move())

    def test_counts_a_process_that_ended_meanwhile(self):
        self.assertEqual(
            (0, "DB 프로세스 이동 성공: 옮김 1개, 그사이 끝남 1개, 남음 0개"),
            self.move(gone="999999992"))

    def test_moves_a_process_started_meanwhile(self):
        self.assertEqual(
            (0, "DB 프로세스 이동 성공: 옮김 3개, 그사이 끝남 0개, 남음 0개"),
            self.move(late="999999993"))

    def test_accepts_a_group_removed_after_it_became_empty(self):
        self.assertEqual(
            (0, "DB 프로세스 이동 성공: 옮김 2개, 그사이 끝남 0개, 남음 0개"),
            self.move(remove="yes"))

    def test_fails_when_a_process_stays(self):
        code, report = self.move(stuck="999999992")
        self.assertEqual(1, code)
        self.assertIn("남은 프로세스 있음", report)
        self.assertTrue(report.endswith("남음 1개"))

    def test_fails_when_the_list_cannot_be_read(self):
        code, report = self.move(deny="deny")
        self.assertEqual(1, code)
        self.assertIn("옮긴 프로세스 없음", report)

    def test_fails_when_nothing_was_moved(self):
        self.assertEqual(1, self.move(members="")[0])


if __name__ == "__main__":
    unittest.main()
