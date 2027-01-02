"""읽기 전용. 적용을 보내기 직전에 돌린다.
사용: python -I -X utf8 running_work.py <setting|m|m-resume|n>
m-resume은 M이 마이그레이션 뒤 권한 단계에서 멈췄을 때만 쓴다. 배포 스크립트가 이어 하기를 허용하는 조건과 같다.
서버의 기록이 정확히 V132에서 V169로 가던 같은 M이고, 실패한 이력이 0이고, 권한 표시가 132일 때만 W8의 어긋남을 받아들인다. 나머지 칸은 m과 같다.
SSM이 Success이고 응답 코드가 0이며, W1~W12가 정확히 한 번씩 나오고 다른 줄이 없고 end reached가 있을 때만 판정한다.
종료 0은 보낼 단계의 칸이 모두 통과(또는 -), 1은 멈춤이 있음, 4는 읽지 못함이다. 읽은 지 5분이 지나면 다시 돌린다."""
import base64, gzip, json, os, pathlib, re, subprocess, sys, time
HERE = pathlib.Path(__file__).resolve().parent
TOOLS = HERE.parent.parent / 'tools'
IID = 'i-0'
STAGES = {'setting': 2, 'm': 3, 'n': 4}
M = '4b053317ba104830b46d8e101f9ad20a5d9555dc'
RESUME = """BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '10s';
WITH applied AS (
  SELECT max(version::int) AS version FROM public.flyway_schema_history
  WHERE success AND version ~ '^[0-9]+$'
), coverage AS (
  SELECT coalesce(substring(obj_description('public.flyway_schema_history'::regclass, 'pg_class')
         FROM '^sairo-split-grants-through=([0-9]+)$')::int, -1) AS version
)
SELECT 'resume|' || (applied.version BETWEEN 133 AND 169
   AND coverage.version BETWEEN 52 AND applied.version - 1
   AND coverage.version = 132
   AND NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
   AND to_regclass('public.customer_exact_phone_pair') IS NOT NULL)
FROM applied CROSS JOIN coverage;
COMMIT;
"""
FILES = '''for f in minimum-runtime-schema pending-split-schema; do p=/opt/sairo/$f; k=none; if [ -L "$p" ]; then k=link; elif [ -f "$p" ]; then k=file; fi
printf 'file|%s|%s|%s\\n' "$f" "$k" "$(head -c 200 "$p" 2>/dev/null | base64 -w0)"; done
'''
LINE = re.compile(r'W(\d{1,2}) [^|]+\|[^|]*\|설정 적용 (통과|멈춤|-)\|M (통과|멈춤)\|N (통과|멈춤)')


def judge(answer, stage):
    if answer.get('Status') != 'Success' or answer.get('ResponseCode') != 0:
        return 4, '읽지 못함: %s %s' % (answer.get('Status'), answer.get('ResponseCode'))
    lines = [line for line in (answer.get('StandardOutputContent') or '').splitlines() if line.strip()]
    more = []
    if stage == 'm-resume':
        lines, more = lines[:-3], lines[-3:]
    if not lines or not re.fullmatch(r'end reached\|\d{4}-\d\d-\d\d \d\d:\d\d:\d\d[^|]*', lines[-1]):
        return 4, '읽지 못함: 마지막 줄이 없음'
    found = [LINE.fullmatch(line) for line in lines[:-1]]
    if not all(found) or [int(m.group(1)) for m in found] != list(range(1, 13)):
        return 4, '읽지 못함: W1~W12가 한 번씩 나오지 않음'
    if stage == 'm-resume':
        return resume(lines, found, more)
    stopped = ['W' + m.group(1) for m in found if m.group(STAGES[stage]) == '멈춤']
    return (1, '멈춤: ' + ', '.join(stopped)) if stopped else (0, '통과')


def resume(lines, found, more):
    floor = base64.b64encode(b'169\n').decode()
    pending = base64.b64encode(('132 169 %s\n' % M).encode()).decode()
    stopped = ['W' + m.group(1) for m in found if m.group(STAGES['m']) == '멈춤' and m.group(1) != '8']
    if lines[7].split('|')[1] != '0, 132' or not 133 <= int(lines[6].split('|')[1]) <= 169:
        stopped.append('이어 보낼 상태가 아님(W7, W8)')
    if more[0] != 'resume|true':
        stopped.append('배포 스크립트의 이어 하기 조건')
    if more[1:] != ['file|minimum-runtime-schema|file|' + floor, 'file|pending-split-schema|file|' + pending]:
        stopped.append('서버의 기록이 V132에서 V169로 가던 같은 M이 아님')
    return (1, '멈춤: ' + ', '.join(stopped)) if stopped else (0, '통과. 같은 M을 그대로 다시 보낸다')


def aws(*words):
    done = subprocess.run(['aws', *words, '--region', 'ap-northeast-2', '--output', 'json', '--no-cli-pager'], capture_output=True, timeout=90)
    if done.returncode:
        raise RuntimeError('aws %s' % words[1])
    return json.loads(done.stdout.decode('utf-8', 'replace'))


def read(sql=None, comment='SAIRO read-only running work', after=''):
    prelude = (TOOLS / 'ssm_verify_db_ro.sh').read_text(encoding='utf-8')
    body = base64.b64encode(gzip.compress(sql or (HERE / 'running-work.sql').read_bytes(), 9, mtime=0)).decode()
    script = 'set -eu\n' + prelude.rstrip('\n') + "\nsql=$(printf %s '" + body + "' | base64 -d | gzip -dc)\nprintf '%s\\n' \"$sql\" | q\n" + after
    words = base64.b64encode(script.encode()).decode()
    command = "s=$(printf %s '" + words + "' | base64 -d) && exec bash -c \"$s\""
    sent = aws('ssm', 'send-command', '--instance-ids', IID, '--document-name', 'AWS-RunShellScript', '--comment', comment,
               '--parameters', json.dumps({'commands': [command], 'executionTimeout': ['150']}))['Command']['CommandId']
    for _ in range(80):
        time.sleep(2)
        try:
            answer = aws('ssm', 'get-command-invocation', '--command-id', sent, '--instance-id', IID)
        except (RuntimeError, ValueError, subprocess.TimeoutExpired):
            continue
        if answer.get('Status') not in ('Pending', 'InProgress', 'Delayed', 'Cancelling'):
            return answer
    return {}


def after(stage):
    return "q <<'RESUME'\n" + RESUME + 'RESUME\n' + FILES if stage == 'm-resume' else ''


def main(words):
    if len(words) != 1 or words[0] not in (*STAGES, 'm-resume'):
        raise SystemExit('setting, m, m-resume, n 가운데 하나를 적는다')
    sys.path.insert(0, str(TOOLS))
    import kst_window
    kst_window.require(2)
    try:
        answer = read(after=after(words[0]))
    except Exception as problem:
        print('읽지 못함:', type(problem).__name__)
        return 4
    print(re.sub(r'\b\d{12}\b', '*', answer.get('StandardOutputContent') or ''))
    code, text = judge(answer, words[0])
    print('판정(%s): %s' % (words[0], text))
    return code


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
