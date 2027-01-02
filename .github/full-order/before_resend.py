"""읽기 전용. 적용이 코드 3으로 끝난 뒤 같은 명령을 다시 보내도 되는지 한 번에 읽는다.
사용: python -I -X utf8 before_resend.py <m|n>
m은 running_work.py m이 멈춤이면 이어서 m-resume도 읽는다. 둘 가운데 하나가 0이면 된다. 컨테이너 번호와 기록 이름도 함께 저장하며, 저장이 안 되면 알리기만 하고 막지 않는다.
실행 중인 작업과 결제를 읽는다. 0일 때만 0으로 끝나고 다시 보내도 된다. 아니면 1이다. 설정 적용은 다시 보내지 않으므로 받지 않는다. 걸린 시간도 나온다."""
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))


def wanted(stage):
    return [[os.path.join(HERE, 'running_work.py'), stage]]


def told(line, job, end):
    try:
        text = job.communicate(timeout=max(1, end - time.monotonic()))[0].decode('utf-8', 'replace')
        code = job.returncode
    except subprocess.TimeoutExpired:
        job.kill()
        text, code = '', 'timeout'
    print('== %s %s 종료 코드 %s' % (os.path.basename(line[0]), ' '.join(line[1:2]), code))
    print(text.rstrip())
    return code


def start(line):
    return subprocess.Popen([sys.executable, '-I', '-X', 'utf8', *line], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


def main(words):
    if len(words) != 1 or words[0] not in ('m', 'n'):
        raise SystemExit('m이나 n을 적는다. 설정 적용은 다시 보내지 않는다')
    began = time.monotonic()
    end, stage = began + 240, words[0]
    jobs = [(line, start(line)) for line in wanted(stage)]
    kept = [os.path.join(HERE, 'cached_plan_check.py'), 'save']
    keeping = start(kept) if stage == 'm' else None
    codes = [told(line, job, end) for line, job in jobs]
    if stage == 'm' and codes == [1]:
        line = [os.path.join(HERE, 'running_work.py'), 'm-resume']
        codes = [told(line, start(line), end)]
    good = all(code == 0 for code in codes)
    if keeping and told(kept, keeping, end) != 0:
        print('주의: 컨테이너 번호를 저장하지 못함. 회원이 끊긴 동안이면 그대로 보내고, 아니면 save를 다시 돌린다. 저장 없이 보내면 N을 시작하지 못할 수 있음')
    print('걸린 시간 %.0f초' % (time.monotonic() - began))
    print('다시 보내도 됨' if good else '보내지 않음')
    return 0 if good else 1


if __name__ == '__main__':
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, 'reconfigure'):
            stream.reconfigure(errors='backslashreplace')
    sys.exit(main(sys.argv[1:]))
