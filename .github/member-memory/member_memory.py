"""읽기 전용. 서버 여유, swap, 회원과 운영 서버의 메모리와 다시 시작한 횟수를 읽어 기준과 견준다.
사용: python -I -X utf8 member_memory.py
종료 0은 정상, 1은 주의, 2는 메모리 되돌림 기준(1분 간격으로 세 번 이어지면 되돌림), 3은 다시 시작함(한 번이면 되돌림), 4는 읽지 못함이다."""
import json, pathlib, re, subprocess, sys, time
HERE = pathlib.Path(__file__).resolve().parent
TOOLS = HERE.parent.parent / 'tools'
SERVER = re.compile(r'S\|(sairo-api(-ops)?(?:-alt)?-1)\|([\d.]+)(B|KiB|MiB|GiB)\|(\d+)\|(\d+)\|(true|false)\|(\w+)')
HOST_WATCH, HOST_BACK, SWAP_WATCH = 2600, 2200, 300
MEMBER_WATCH, MEMBER_BACK = 676, 826
UNITS = {'B': 1 / 1048576, 'KiB': 1 / 1024, 'MiB': 1, 'GiB': 1024}


def judge(text):
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    host = re.fullmatch(r'H\|(\d+)\|(\d+)', lines[0]) if lines else None
    servers = [SERVER.fullmatch(line) for line in lines[1:-1]]
    if not host or lines[-1] != 'end reached' or not servers or not all(servers):
        return 4, ['읽지 못함: 줄의 모양이 다름']
    members = [s for s in servers if not s.group(2)]
    if not members or len(members) == len(servers):
        return 4, ['읽지 못함: 회원이나 운영 서버가 없음']
    left, swap = int(host.group(1)), int(host.group(2))
    code, said = 0, []

    def found(level, words):
        nonlocal code
        code = max(code, level)
        said.append({1: '주의: ', 2: '되돌림 기준: ', 3: '다시 시작함: '}[level] + words)

    for s in servers:
        name, used, heap = s.group(1), round(float(s.group(3)) * UNITS[s.group(4)]), int(s.group(5))
        if s.group(6) != '0' or s.group(7) == 'true' or s.group(8) != 'running':
            found(3, '%s %s번, 메모리로 꺼짐 %s, 상태 %s' % (name, s.group(6), s.group(7), s.group(8)))
        if s in members and used >= heap + MEMBER_WATCH:
            found(2 if used >= heap + MEMBER_BACK else 1, '%s %dMB (힙 %dMB, 주의 %d, 되돌림 %d)' % (name, used, heap, heap + MEMBER_WATCH, heap + MEMBER_BACK))
    if len(servers) > 2:
        said.append('서버 %d대가 떠 있어 여유 %dMB는 적기만 한다' % (len(servers), left))
    elif left < HOST_WATCH:
        found(2 if left < HOST_BACK else 1, '서버 여유 %dMB (주의 %d, 되돌림 %d)' % (left, HOST_WATCH, HOST_BACK))
    if swap >= SWAP_WATCH:
        found(1, 'swap %dMB (주의 %d)' % (swap, SWAP_WATCH))
    return code, said or ['정상']


def aws(*words):
    run = subprocess.run(['aws', *words, '--region', 'ap-northeast-2', '--output', 'json', '--no-cli-pager'], capture_output=True)
    if run.returncode:
        raise RuntimeError('aws %s' % words[1])
    return json.loads(run.stdout.decode('utf-8', 'replace'))


def read():
    server = (TOOLS / 'ssm_prod_iid.txt').read_text(encoding='utf-8').strip()
    script = (HERE / 'member-memory.sh').read_bytes().decode('utf-8').replace('\r\n', '\n')
    sent = aws('ssm', 'send-command', '--instance-ids', server, '--document-name', 'AWS-RunShellScript', '--comment', 'SAIRO read-only memory',
               '--parameters', json.dumps({'commands': [script]}))['Command']['CommandId']
    for _ in range(20):
        time.sleep(2)
        answer = aws('ssm', 'get-command-invocation', '--command-id', sent, '--instance-id', server)
        if answer['Status'] not in ('Pending', 'InProgress', 'Delayed'):
            break
    if answer['Status'] != 'Success':
        raise RuntimeError('ssm %s' % answer['Status'])
    return answer['StandardOutputContent']


def main(words):
    if words[:1] == ['--from'] and len(words) == 2:
        text = pathlib.Path(words[1]).read_text(encoding='utf-8')
    elif words:
        raise SystemExit('인자를 받지 않는다')
    else:
        sys.path.insert(0, str(TOOLS))
        import kst_window
        kst_window.require(2)
        try:
            text = read()
        except Exception as problem:
            print('읽지 못함:', type(problem).__name__, problem)
            return 4
    code, said = judge(text)
    print(text.strip())
    print(time.strftime('%H:%M:%S'), code, '; '.join(said))
    return code


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
