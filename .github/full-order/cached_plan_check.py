"""읽기 전용. M 적용 동안의 DB 기록과 모든 서버 기록을 모아 0A000을 센다. N을 시작하기 전에 돌린다.
사용: python -I -X utf8 cached_plan_check.py ready        창이 열리면 한 번. 서버 안 기록과 DB의 기록 설정을 읽을 수 있는지, 이미 꺼진 서버의 기록이 CloudWatch에 마지막 줄까지 있는지, DB의 시간별 파일을 끝까지 받을 수 있는지 본다.
      python -I -X utf8 cached_plan_check.py save         설정 적용이 끝난 뒤 M을 처음 보내기 직전에 반드시 한 번, M을 다시 보내기 직전에도 한 번(다시 보낼 때는 before_resend.py m이 대신 돌린다). 컨테이너 번호와 줄 수를 servers-0103에 남긴다.
      python -I -X utf8 cached_plan_check.py <시작 KST 'YYYY-MM-DD HH:MM'> <끝 KST> <새 폴더> <옛 이미지 SHA> <새 이미지 SHA>
시작은 M을 처음 보낸 시각이나 그보다 앞으로 적는다. 도구가 SSM의 요청 시각과 견준다. 끝은 마지막 옛 서버가 꺼진 시각에서 10분이 지난 뒤로 적는다.
주된 근거는 DB 기록이다. 0A000은 DB가 내는 오류라 앱이 삼키거나 다시 보내도 DB 기록에 남는다. 그 설정이 남기는 값인지, 시간별 파일을 끝까지 받았는지도 함께 읽는다.
저장할 때 돌던 서버가 그 뒤에 없어졌으면 마지막 줄 수를 알 수 없어 4다. 그때는 N을 시작하지 않고 M에서 멈춘다.
종료 0은 빠짐없이 모았고 0건, 1은 1건 이상, 4는 하나라도 모으지 못함이다. 0일 때만 N을 시작한다.
기록에는 내부 정보가 있으므로 저장소나 PR에 올리지 않는다."""
import datetime as d, glob, json, os, re, subprocess, sys, tempfile, time
HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.join(HERE, '..', '..', 'tools')
SAVED = os.path.join(HERE, 'servers-0103')
R = ['--region', 'ap-northeast-2', '--no-cli-pager', '--output', 'json']
G = '/sairo/be/app'
IID = 'i-0'
K = d.timezone(d.timedelta(hours=9))
U = d.timezone.utc
ERROR = re.compile(r'cached plan must not change result type|\b0A000\b')
CLOSED = re.compile(r'HikariPool-\d+ - Shutdown completed')
CUT = '[Your log message was truncated]'
LOGGED = ('debug5', 'debug4', 'debug3', 'debug2', 'debug1', 'info', 'notice', 'warning', 'error')
SETTINGS = """BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '10s';
SELECT 'setting|' || name || '|' || setting FROM pg_settings WHERE name IN ('log_min_messages', 'log_min_error_statement', 'lc_messages') ORDER BY name;
SELECT 'override|' || count(*) FROM pg_db_role_setting, unnest(setconfig) AS item WHERE item ~* '^(log_min_messages|log_min_error_statement|lc_messages)=';
COMMIT;
SELECT 'end reached', now();
"""
COUNT = r"""{ if ($1 !~ /^20[0-9][0-9]-[0-9-]*T[0-9:.]*Z$/) bad = 1; if (length($0) > length($1) + 1) n++; if ($1 > last) last = $1 }
/cached plan must not change result type/ || /(^|[^0-9A-Za-z_])0A000([^0-9A-Za-z_]|$)/ { e++ }
/HikariPool-[0-9]+ - Shutdown completed/ { shut = $1 }
END { if (bad) print "-1|-1|-|-"; else printf "%d|%d|%s|%s\n", n, e, last == "" ? "-" : last, shut == "" ? "-" : shut }"""


class Missing(Exception):
    pass


def aws(*words):
    done = subprocess.run(['aws', *words, *R], capture_output=True, timeout=90, env={**os.environ, 'PYTHONUTF8': '1', 'PYTHONIOENCODING': 'utf-8', 'AWS_CLI_OUTPUT_ENCODING': 'UTF-8'})
    if done.returncode:
        raise Missing('aws %s %s' % words[:2])
    for name in ('utf-8', 'cp949'):
        try:
            return json.loads(done.stdout.decode(name) or '{}')
        except UnicodeDecodeError:
            continue
    raise Missing('aws %s %s 응답의 글자 방식을 모름' % words[:2])


def moment(text):
    m = re.fullmatch(r'(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d+))?Z', text)
    if not m:
        raise Missing('서버의 시각 형식이 다름')
    return d.datetime.fromisoformat(m.group(1)).replace(tzinfo=U) + d.timedelta(milliseconds=int((m.group(2) or '0').ljust(3, '0')[:3]))


def millis(at):
    return (at - d.datetime(1970, 1, 1, tzinfo=U)) // d.timedelta(milliseconds=1)


def script(begin, end):
    span = '--since ' + begin.astimezone(U).strftime('%Y-%m-%dT%H:%M:%SZ') + (' --until ' + end.astimezone(U).strftime('%Y-%m-%dT%H:%M:%SZ') if end else '')
    return ("ids=$(docker ps -a -q --no-trunc) || { echo UNREAD; exit 9; }\nf=$(mktemp) || { echo UNREAD; exit 9; }\ntrap 'rm -f \"$f\"' EXIT\nn=0\n"
            "echo \"DOCKER $(docker version -f '{{.Server.Version}}')\"\nfor i in $ids; do\n"
            "  line=$(docker inspect -f '{{.Id}}|{{.Name}}|{{.Config.Image}}|{{.State.Status}}|{{.State.StartedAt}}|{{.State.FinishedAt}}' $i) || { echo UNREAD; exit 9; }\n"
            "  seen='-1|-1|-|-'\n  case \"$line\" in *'|/sairo-api'*) if docker logs -t " + span + " $i > \"$f\" 2>&1; then seen=$(awk '" + COUNT + "' \"$f\"); fi ;; esac\n"
            "  echo \"$line|$seen\"; n=$((n + 1))\ndone\necho \"END $n\"")


def containers(begin, end):
    sent = aws('ssm', 'send-command', '--instance-ids', IID, '--document-name', 'AWS-RunShellScript', '--comment', 'SAIRO read-only container list',
               '--parameters', json.dumps({'commands': [script(begin, end)]}))['Command']['CommandId']
    answer = {}
    for _ in range(40):
        time.sleep(2)
        try:
            answer = aws('ssm', 'get-command-invocation', '--command-id', sent, '--instance-id', IID)
        except Missing:
            continue
        if answer.get('Status') not in ('Pending', 'InProgress', 'Delayed'):
            break
    lines = (answer.get('StandardOutputContent') or '').split('\n')
    rows = [line.split('|') for line in lines if line.count('|') == 9]
    if answer.get('Status') != 'Success' or answer.get('ResponseCode') != 0 or 'UNREAD' in lines or 'END %d' % len(rows) not in lines:
        raise Missing('컨테이너 목록을 다 읽지 못함')
    print(*[line for line in lines if line.startswith('DOCKER ')])
    found = []
    for number, name, image, state, started, finished, kept, errors, last, shut in rows:
        if not name.startswith('/sairo-api'):
            continue
        sha = re.search(r':([0-9a-f]{40})$', image)
        found.append({'id': number[:12], 'name': name[1:], 'image': sha.group(1) if sha else 'unknown', 'state': state, 'started': moment(started),
                      'finished': None if state == 'running' else moment(finished), 'kept': int(kept), 'errors': max(int(errors), 0),
                      'last': None if last == '-' else moment(last), 'shut': None if shut == '-' else moment(shut), 'since': begin, 'gone': False})
    return found


def save(folder, now, hours=6):
    now = now.replace(microsecond=0)
    found = containers(now - d.timedelta(hours=hours), now)
    os.makedirs(folder, exist_ok=True)
    path = os.path.join(folder, now.astimezone(K).strftime('%Y%m%d-%H%M%S') + '.json')
    with open(path + '.part', 'x', encoding='utf-8', newline='\n') as f:
        json.dump({'at': now.isoformat(), 'servers': found}, f, default=lambda t: t.isoformat(), indent=1)
    os.replace(path + '.part', path)
    for c in found:
        print('%s/%s %s %s 서버 안 %s' % (c['name'], c['id'], c['image'][:8], c['state'], '%d줄' % c['kept'] if c['kept'] >= 0 else '못 읽음'))
    print('저장', path)
    return found


def saved(folder):
    sets = []
    for path in sorted(glob.glob(os.path.join(folder, '*.json'))):
        with open(path, encoding='utf-8') as f:
            one = json.load(f)
        for c in one['servers']:
            for key in ('started', 'finished', 'last', 'shut', 'since'):
                c[key] = c[key] and d.datetime.fromisoformat(c[key])
        sets.append((d.datetime.fromisoformat(one['at']), one['servers']))
    return sets


def sends(begin, sha):
    listed = aws('ssm', 'list-commands', '--instance-id', IID, '--filters', 'key=InvokedAfter,value=' + (begin - d.timedelta(hours=12)).astimezone(U).strftime('%Y-%m-%dT%H:%M:%SZ'),
                 '--query', 'Commands[].{at:RequestedDateTime,tag:Parameters.imageTag}')
    at = lambda c: d.datetime.fromtimestamp(c['at'], U) if isinstance(c['at'], (int, float)) else d.datetime.fromisoformat(c['at'])
    times = sorted(at(c) for c in listed if c.get('tag') == [sha])
    return times, max([at(c) for c in listed if c.get('tag') and c['tag'] != [sha] and times and at(c) < times[0]], default=None)


def sent_in_time(times, other, begin, sets, old):
    if not times:
        return ['M을 보낸 기록이 SSM에 없음']
    at = lambda t: t.astimezone(K).strftime('%H:%M:%S')
    print('M을 보낸 시각', ', '.join(map(at, times)))
    wrong = ['시작이 M을 처음 보낸 %s보다 늦음' % at(times[0])] if begin > times[0] else []
    first = max(other or times[0] - d.timedelta(hours=1), times[0] - d.timedelta(hours=1))
    both = lambda some: {'-ops' in c['name'] for c in some if c['image'] == old and c['finished'] is None} == {True, False}
    if not any(first < when <= times[0] and both(some) for when, some in sets):
        wrong.append('%s에 M을 처음 보내기 전, 앞선 적용 뒤의 저장이 없음' % at(times[0]))
    return wrong + ['%s에 다시 보내기 전의 저장이 없음' % at(t) for before, t in zip(times, times[1:]) if not any(before < when <= t for when, _ in sets)]


def with_gone(found, sets, begin, end):
    known = {c['id'] for c in found}
    gone = {}
    for when, servers in sets:
        for c in servers:
            if c['id'] not in known and begin - d.timedelta(hours=12) <= when <= end:
                gone[c['id']] = dict(c, gone=True, seen=when)
    return [c for c in [*found, *gone.values()] if c['started'] <= end and (c['finished'] is None or c['finished'] >= begin)]


def expected(inside, end, old, new):
    wrong = []
    for sha in (old, new):
        for role in ('member', 'operator'):
            if not any(c['image'] == sha and ('-ops' in c['name']) == (role == 'operator') for c in inside):
                wrong.append('%s %s 서버가 구간에 없음' % (sha[:8], role))
    for c in inside:
        if c['image'] not in (old, new):
            wrong.append(c['name'] + ' 이미지가 예상과 다름')
    still = [c['name'] for c in inside if c['image'] == old and c['finished'] is None]
    if still:
        wrong.append('옛 서버가 꺼지지 않음 ' + ', '.join(still))
    ended = [c['finished'] for c in inside if c['image'] == old and c['finished']]
    if ended and end < max(ended) + d.timedelta(minutes=10):
        wrong.append('끝이 마지막 옛 서버가 꺼진 %s에서 10분이 지나지 않음' % max(ended).astimezone(K).strftime('%H:%M:%S'))
    return wrong


def app_logs(inside, begin, end, old, out):
    high, wrong, total = millis(end), [], 0
    for c in inside:
        name = c['name'] + '/' + c['id']
        low = min(begin, c['since']) if c['gone'] else begin
        until = millis(c['seen']) if c['gone'] else high
        if c['gone'] and (c['finished'] is None or c['finished'] > c['seen']):
            wrong.append('%s 저장한 %s 뒤에도 돌던 서버가 없어져 마지막 줄 수를 모름' % (name, c['seen'].astimezone(K).strftime('%H:%M:%S')))
        listed = aws('logs', 'describe-log-streams', '--log-group-name', G, '--log-stream-name-prefix', name, '--no-paginate')['logStreams']
        if [s['logStreamName'] for s in listed] != [name]:
            wrong.append(c['name'] + ' 기록이 없음')
            continue
        lines, last, shut, token = 0, 0, None, None
        with open(os.path.join(out, name.replace('/', '_') + '.log'), 'w', encoding='utf-8', newline='\n') as f:
            while True:
                part = aws('logs', 'get-log-events', '--log-group-name', G, '--log-stream-name', name, '--start-time', str(millis(low) // 1000 * 1000), '--start-from-head',
                           '--no-paginate', *(['--next-token', token] if token else []))
                for event in part['events']:
                    text = event['message'].replace('\r', '').rstrip('\n')
                    f.write(text + '\n')
                    last = max(last, event['timestamp'])
                    if CLOSED.search(text):
                        shut = max(shut or 0, event['timestamp'])
                    total += bool(ERROR.search(text))
                    if event['timestamp'] < until:
                        lines += 1
                if part['nextForwardToken'] == token:
                    break
                token = part['nextForwardToken']
        total += c['errors']
        where = ('%s에 저장한 서버 안' % c['seen'].astimezone(K).strftime('%H:%M:%S')) if c['gone'] else '서버 안'
        print('%s %s %d줄, %s %s' % (name, c['image'][:8], lines, where, '%d줄' % c['kept'] if c['kept'] >= 0 else '못 읽음'))
        if c['kept'] < 0:
            wrong.append('%s 서버 안 기록을 읽지 못함' % name)
        elif lines < c['kept'] or c['last'] and last < millis(c['last']):
            wrong.append('%s 기록이 서버보다 적음' % name)
        if (c['gone'] or c['image'] in old) and not (shut and shut >= millis(c['started']) and c['shut'] and c['shut'] >= c['started']):
            wrong.append('%s 꺼질 때의 마지막 줄이 없음' % name)
    return wrong, total


def db_log(begin, out):
    names = aws('rds', 'describe-db-instances', '--query', 'DBInstances[].DBInstanceIdentifier')
    if len(names) != 1:
        raise Missing('DB가 하나가 아님')
    hour, last, total, wrong = begin.astimezone(U).replace(minute=0, second=0, microsecond=0), None, 0, []
    with open(os.path.join(out, 'db.log'), 'w', encoding='utf-8', newline='\n') as f:
        while hour <= d.datetime.now(U):
            name, marker, got = 'error/postgresql.log.' + hour.strftime('%Y-%m-%d-%H'), '0', 0
            told = [x for x in aws('rds', 'describe-db-log-files', '--db-instance-identifier', names[0], '--filename-contains', name)['DescribeDBLogFiles'] if x['LogFileName'] == name]
            if not told and hour + d.timedelta(minutes=10) > d.datetime.now(U):
                break
            if len(told) != 1:
                raise Missing('DB 기록 %s시 파일이 없음' % hour.astimezone(K).strftime('%H'))
            while True:
                part = aws('rds', 'download-db-log-file-portion', '--db-instance-identifier', names[0], '--log-file-name', name, '--no-paginate', '--marker', marker)
                text = part.get('LogFileData') or ''
                f.write(text)
                got += len(text.encode('utf-8', 'surrogatepass'))
                total += len(ERROR.findall(text))
                if CUT in text:
                    wrong.append('DB 기록 %s시 파일의 줄이 잘려서 옴' % hour.astimezone(K).strftime('%H'))
                for found in re.findall(r'^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) UTC', text, re.M):
                    last = max(last or found, found)
                if not part.get('AdditionalDataPending'):
                    break
                if part['Marker'] == marker:
                    raise Missing('DB 기록을 끝까지 읽지 못함')
                marker = part['Marker']
            print('DB 기록 %s시 파일 %d바이트 가운데 %d바이트' % (hour.astimezone(K).strftime('%H'), told[0]['Size'], got))
            if got < told[0]['Size']:
                wrong.append('DB 기록 %s시 파일을 끝까지 받지 못함' % hour.astimezone(K).strftime('%H'))
            hour += d.timedelta(hours=1)
    if last is None:
        raise Missing('DB 기록에 시각이 없음')
    return d.datetime.fromisoformat(last).replace(tzinfo=U), total, wrong


def judge_settings(text):
    lines = [line for line in text.splitlines() if line.strip()]
    found = dict(line.split('|')[1:] for line in lines if re.fullmatch(r'setting\|[a-z_]+\|[^|]*', line))
    if len(lines) != 5 or len(found) != 3 or not lines[-1].startswith('end reached|'):
        raise Missing('DB의 기록 설정을 읽지 못함')
    print('DB의 기록 설정', ', '.join('%s=%s' % item for item in sorted(found.items())), lines[3].replace('|', ' '))
    wrong = ['DB의 %s가 %s라 오류가 남지 않을 수 있음' % (name, found[name]) for name in ('log_min_messages', 'log_min_error_statement') if found[name] not in LOGGED]
    if not re.fullmatch(r'|C|POSIX|C\.utf-?8|en_[A-Z]{2}(\.[a-z0-9-]+)?', found['lc_messages'], re.I):
        wrong.append('DB의 lc_messages가 %s라 문구가 다를 수 있음' % found['lc_messages'])
    if lines[3] != 'override|0':
        wrong.append('계정이나 DB에 따로 정한 기록 설정이 있음')
    return wrong


def settings():
    sys.path.insert(0, HERE)
    import running_work
    try:
        answer = running_work.read(SETTINGS.encode(), 'SAIRO read-only log settings')
    except RuntimeError as problem:
        raise Missing(str(problem))
    if answer.get('Status') != 'Success' or answer.get('ResponseCode') != 0:
        raise Missing('DB의 기록 설정을 읽지 못함')
    return judge_settings(answer.get('StandardOutputContent') or '')


def window():
    sys.path.insert(0, TOOLS)
    import kst_window
    kst_window.require(2)


def prepare(word):
    window()
    wrong = []
    try:
        now = d.datetime.now(U)
        found = save(SAVED, now, 30 if word == 'ready' else 6)
        if not found or any(c['kept'] < 0 for c in found):
            wrong.append('서버 안 기록을 읽지 못함')
        if word == 'ready':
            wrong += settings()
            ended = [c for c in found if c['finished'] and c['finished'] > now - d.timedelta(hours=30)]
            print('30시간 안에 꺼진 서버 %d대의 기록을 CloudWatch와 견줌' % len(ended))
            with tempfile.TemporaryDirectory() as folder:
                wrong += app_logs(ended, now - d.timedelta(hours=30), now, {c['image'] for c in ended}, folder)[0]
                wrong += db_log(now - d.timedelta(hours=2), folder)[2]
    except (Missing, KeyError, ValueError, OSError, subprocess.TimeoutExpired) as problem:
        wrong.append(str(problem) or type(problem).__name__)
    for item in wrong:
        print('빠짐:', item)
    print('읽을 수 있음' if not wrong else '그대로 두면 N을 시작하지 못함')
    return 4 if wrong else 0


def main(words):
    if words in (['ready'], ['save']):
        return prepare(words[0])
    if len(words) != 5 or not all(re.fullmatch('[0-9a-f]{40}', x) for x in words[3:]):
        raise SystemExit('ready나 save, 또는 시작, 끝, 새 폴더, 옛 이미지 SHA, 새 이미지 SHA를 적는다')
    begin, end = (d.datetime.strptime(x, '%Y-%m-%d %H:%M').replace(tzinfo=K) for x in words[:2])
    if not begin < end or end > d.datetime.now(K) - d.timedelta(minutes=2):
        raise SystemExit('끝은 시작보다 뒤이고 지금보다 2분 이상 앞이어야 한다')
    window()
    out, wrong, total = words[2], [], 0
    old, new = words[3:]
    os.makedirs(out)
    try:
        wrong += settings()
        sets = saved(SAVED)
        wrong += sent_in_time(*sends(begin, new), begin, sets, old)
        inside = with_gone(containers(begin, end), sets, begin, end)
        more, total = app_logs(inside, begin, end, (old,), out)
        wrong += more + expected(inside, end, old, new)
        last, count, more = db_log(begin, out)
        total += count
        wrong += more
        print('DB 기록 %d건, 마지막 시각 %s' % (count, last.astimezone(K).strftime('%H:%M:%S')))
        if last < end:
            wrong.append('DB 기록이 구간 끝까지 없음')
    except (Missing, KeyError, ValueError, OSError, subprocess.TimeoutExpired) as problem:
        wrong.append(str(problem) or type(problem).__name__)
    print('0A000 %d건' % total)
    for item in wrong:
        print('빠짐:', item)
    if not wrong:
        print('모두 모음')
    return 1 if total else 4 if wrong else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
