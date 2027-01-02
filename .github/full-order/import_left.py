"""읽기 전용. 서버를 바꾸기 직전에 도는 가져오기와 남은 줄 수, 끝날 때까지 걸릴 분을 본다.
사용: python -I -X utf8 import_left.py
남은 분은 최근 10분의 속도로 나눈 어림이라 두 배로 잡는다. '-'는 속도를 알 수 없다는 뜻이고 0이 아니다.
확인한 뒤 새로 시작한 가져오기는 막지 못한다. 종료 0은 남은 가져오기가 없음, 1은 남아 있음, 4는 읽지 못함이다."""
import pathlib, re, sys
HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / '0103'))
import running_work as work
LINE = re.compile(r'G(\d) [^|]+\|(\d+|-)')


def judge(answer):
    if answer.get('Status') != 'Success' or answer.get('ResponseCode') != 0:
        return 4, '읽지 못함: %s %s' % (answer.get('Status'), answer.get('ResponseCode'))
    lines = [line for line in (answer.get('StandardOutputContent') or '').splitlines() if line.strip()]
    if not lines or not re.fullmatch(r'end reached\|\d{4}-\d\d-\d\d \d\d:\d\d:\d\d[^|]*', lines[-1]):
        return 4, '읽지 못함: 마지막 줄이 없음'
    found = [LINE.fullmatch(line) for line in lines[:-1]]
    if not all(found) or [m.group(1) for m in found] != list('1234567') or '-' in [m.group(2) for m in found[:6]]:
        return 4, '읽지 못함: G1~G7이 한 번씩 나오지 않음'
    values = [m.group(2) for m in found]
    if values[0] == values[2] == values[3] == '0':
        return 0, '남은 가져오기가 없음'
    return 1, '남아 있음: ' + ('남은 시간을 알 수 없음' if values[6] == '-' or values[3] != '0' else '어림 %s분, 두 배로 잡으면 %d분' % (values[6], int(values[6]) * 2))


def main(words):
    if words:
        raise SystemExit('인자를 받지 않는다')
    sys.path.insert(0, str(work.TOOLS))
    import kst_window
    kst_window.require(2)
    try:
        answer = work.read(sql=(HERE / 'import-left.sql').read_bytes(), comment='SAIRO read-only import rows left')
    except Exception as problem:
        print('읽지 못함:', type(problem).__name__)
        return 4
    code, text = judge(answer)
    if code != 4:
        print(answer['StandardOutputContent'])
    print('판정: ' + text)
    return code


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
