"""읽기 전용. 떠 있는 서버마다 큰 파일 스위치 세 값, 미리보기 값, 힙과 자바 옵션이 바라는 대로인지,
1/4에 켜지 않는 새 스위치 열두 개가 모두 꺼져 있는지 본다.
사용: python -I -X utf8 server_switches.py <떠 있어야 하는 전체 SHA> off|on
종료 0은 그 SHA의 회원 1대와 운영 1대만 떠 있고 값이 모두 맞음, 1은 다름, 4는 읽지 못함이다."""
import json, pathlib, re, subprocess, sys, time
HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / '0103'))
import running_work as work
NAMES = {'SAIRO_MIGRATION_SESSIONS_ENABLED': ('false', 'true'), 'SAIRO_IMPORT_LARGE_UPLOAD_ENABLED': ('false', 'true'),
         'SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES': ('52428800', '209715200'), 'SAIRO_MIGRATION_PREVIEW_SLOTS': ('1', '1')}
OFF_BOTH = ('SAIRO_BILLING_REVOKED_OFFICE_SETTLEMENT_ENABLED', 'SAIRO_BILLING_HELD_ORDER_RELEASE_ENABLED',
            'SAIRO_IMPORT_XLS_CHUNKS_ENABLED', 'SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED',
            'SAIRO_CONTRACT_NOTICE_TIMING_ENABLED', 'SAIRO_OFFICE_CO_OWNER_ENABLED')
OFF_MEMBER = ('SAIRO_PROPERTY_PHOTO_PART_UPLOAD_ENABLED', 'SAIRO_AUTH_ACCOUNT_MERGE_ENABLED',
              'SAIRO_MEMBERSHIP_RESULT_NOTICE_ENABLED', 'SAIRO_OFFICE_PRIVATE_INVITATIONS_ENABLED')
OFF_OPERATOR = ('SAIRO_PROPERTY_PHOTO_DELETION_RETRY_ENABLED', 'SAIRO_OFFICE_REGISTRATION_RESULT_NOTICE_ENABLED')
JAVA = ('-Xmx1024m', '-XX:GCLockerRetryAllocationCount=1000')
SCRIPT = r'''for c in $(docker ps --format '{{.Names}}' | grep '^sairo-api' | sort); do echo "S|$c|$(docker inspect -f '{{.Config.Image}}' "$c" | sed 's/.*://')"
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$c" | grep -E '^(@NAMES@)='; done
echo "end reached"'''.replace('@NAMES@', '|'.join((*NAMES, *OFF_BOTH, *OFF_MEMBER, *OFF_OPERATOR, 'JAVA_TOOL_OPTIONS')))


def judge(text, sha, on):
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if not lines or lines[-1] != 'end reached':
        return 4, ['읽지 못함: 마지막 줄이 없음']
    servers = []
    for line in lines[:-1]:
        if line.startswith('S|'):
            servers.append((*line.split('|')[1:3], {}))
        elif servers:
            name, value = line.split('=', 1)
            servers[-1][2][name] = value
    wrong = []
    members = [s for s in servers if '-ops' not in s[0]]
    if len(servers) != 2 or len(members) != 1:
        wrong.append('회원 1대와 운영 1대가 아님: %d대' % len(servers))
    for name, image, values in servers:
        if image != sha:
            wrong.append(name + ' 이미지가 다름')
        for key, pair in NAMES.items():
            if values.get(key) != pair[on]:
                wrong.append('%s %s=%s' % (name, key, values.get(key, '없음')))
        mine, other = (OFF_OPERATOR, OFF_MEMBER) if '-ops' in name else (OFF_MEMBER, OFF_OPERATOR)
        for key in OFF_BOTH + mine:
            if values.get(key) != 'false':
                wrong.append('%s %s=%s, false여야 함' % (name, key, values.get(key, '없음')))
        for key in other:
            if key in values:
                wrong.append('%s %s=%s, 이 서버에는 없어야 함' % (name, key, values[key]))
        options = values.get('JAVA_TOOL_OPTIONS', '').split()
        if '-ops' not in name and not all(option in options for option in JAVA):
            wrong.append(name + ' 힙이나 자바 옵션이 다름')
    return (1, wrong) if wrong else (0, ['모두 맞음'])


def main(words):
    if len(words) != 2 or not re.fullmatch('[0-9a-f]{40}', words[0]) or words[1] not in ('off', 'on'):
        raise SystemExit('전체 SHA와 off나 on을 적는다')
    try:
        sent = work.aws('ssm', 'send-command', '--instance-ids', work.IID, '--document-name', 'AWS-RunShellScript',
                        '--comment', 'SAIRO read-only switch values', '--parameters', json.dumps({'commands': [SCRIPT]}))['Command']['CommandId']
        answer = {}
        for _ in range(30):
            time.sleep(2)
            try:
                answer = work.aws('ssm', 'get-command-invocation', '--command-id', sent, '--instance-id', work.IID)
            except (RuntimeError, ValueError, subprocess.TimeoutExpired):
                continue
            if answer.get('Status') not in ('Pending', 'InProgress', 'Delayed', 'Cancelling'):
                break
    except Exception as problem:
        print('읽지 못함:', type(problem).__name__)
        return 4
    if answer.get('Status') != 'Success':
        print('읽지 못함:', answer.get('Status'))
        return 4
    code, notes = judge(answer.get('StandardOutputContent') or '', words[0], words[1] == 'on')
    for note in notes:
        print(note)
    print('판정: %d' % code)
    return code


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
