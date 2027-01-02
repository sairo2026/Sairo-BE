"""읽기 전용. 받은 큰 파일을 나누는 일과 묶음 실행이 끝났는지 본다. 비밀에서 스위치를 뺀 뒤, 서버를 바꾸기 직전에 돌린다.
사용: python -I -X utf8 large_work.py
줄마다 건수와 마지막으로 움직인 뒤 지난 분이 나온다. 올리는 중인 파일(L1)은 막지 않는다.
확인한 뒤 새로 시작한 일은 막지 못한다. 종료 0은 남은 일이 없음, 1은 남아 있음, 4는 읽지 못함이다."""
import pathlib, re, sys
HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / '0103'))
import running_work as work
LINE = re.compile(r'L(\d) [^|]+\|(\d+)\|(\d+|-)')


def judge(answer):
    if answer.get('Status') != 'Success' or answer.get('ResponseCode') != 0:
        return 4, '읽지 못함: %s %s' % (answer.get('Status'), answer.get('ResponseCode'))
    lines = [line for line in (answer.get('StandardOutputContent') or '').splitlines() if line.strip()]
    if not lines or not re.fullmatch(r'end reached\|\d{4}-\d\d-\d\d \d\d:\d\d:\d\d[^|]*', lines[-1]):
        return 4, '읽지 못함: 마지막 줄이 없음'
    found = [LINE.fullmatch(line) for line in lines[:-1]]
    if not all(found) or [m.group(1) for m in found] != list('1234'):
        return 4, '읽지 못함: L1~L4가 한 번씩 나오지 않음'
    left = ['L' + m.group(1) for m in found if m.group(1) != '1' and m.group(2) != '0']
    return (1, '남아 있음: ' + ', '.join(left)) if left else (0, '남은 일이 없음')


def main(words):
    if words:
        raise SystemExit('인자를 받지 않는다')
    sys.path.insert(0, str(work.TOOLS))
    import kst_window
    kst_window.require(2)
    try:
        answer = work.read(sql=(HERE / 'large-work.sql').read_bytes(), comment='SAIRO read-only large import work')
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
