import contextlib, ctypes, ctypes.util, errno, hashlib, json, os, pathlib, re, select, signal, socket, subprocess, sys, threading, time
HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import kst_window

ACCOUNT, REGION, INSTANCE = '000000000000', 'ap-northeast-2', 'i-00000000000000000'
DB_ID, DB_RESOURCE, DB_NAME = 'sairo-db', 'db-TEST', 'sairo'
CA_FILE = HERE / 'rds-ap-northeast-2-bundle.pem'
CA_SHA256 = '913fb5b814f17af79d4c1622584a8d0ceddf5b0d76fe353d0c7d1186cdd6b229'
AWS = ['aws']
GATE = [sys.executable, '-X', 'utf8', os.path.join(os.environ.get('TEMP', ''), 'gate', 'release_gate.py')]
LIBPQ = r'C:\Program Files\PostgreSQL\17\bin\libpq.dll'
OLD, NEW = (25, 10), (35, 25)
NEED_MINUTES, LOCK_SECONDS, TRANSACTION_SECONDS = 40, 600, 30
ROLE_KEY = "hashtextextended('sairo.role_connection_limits', 0)"
STEPS = {'rehearse': (OLD, NEW), 'forward': (OLD, NEW), 'back': (NEW, OLD)}
LIMITS = ("SELECT max(rolconnlimit) FILTER (WHERE rolname = 'sairo_member_runtime'),"
          " max(rolconnlimit) FILTER (WHERE rolname = 'sairo_operator_runtime') FROM pg_roles")
USAGE = ("SELECT current_setting('max_connections')::int,"
         " current_setting('superuser_reserved_connections')::int"
         " + coalesce(nullif(current_setting('reserved_connections', true), '')::int, 0)"
         " + coalesce(nullif(current_setting('rds.rds_superuser_reserved_connections', true), '')::int, 0),"
         " count(*) FILTER (WHERE usename = 'sairo_member_runtime'),"
         " count(*) FILTER (WHERE usename = 'sairo_operator_runtime'),"
         " count(*) FILTER (WHERE coalesce(usename, '') NOT IN ('sairo_member_runtime', 'sairo_operator_runtime'))"
         " FROM pg_stat_activity WHERE coalesce(backend_type, 'client backend') = 'client backend'")


class Refused(Exception):
    pass


class Unsettled(Refused):
    pass


def say(text):
    try:
        print(text, flush=True)
    except (OSError, ValueError):
        pass


def command(args, seconds, what):
    try:
        done = subprocess.run(args, capture_output=True, stdin=subprocess.DEVNULL, timeout=seconds)
    except subprocess.TimeoutExpired:
        raise Refused(f'{what}: {seconds}초 안에 끝나지 않음') from None
    if done.returncode:
        raise Refused(f'{what}: 실패(종료 코드 {done.returncode})')
    return done.stdout.decode('utf-8', 'replace')


def aws(*args):
    text = command([*AWS, *args, '--region', REGION, '--no-cli-pager', '--output', 'json'], 60, f'aws {args[0]} {args[1]}')
    return json.loads(text) if text.strip() else {}


def refuse_cli_history():
    try:
        done = subprocess.run([*AWS, 'configure', 'get', 'cli_history'], capture_output=True, stdin=subprocess.DEVNULL, timeout=60)
    except subprocess.TimeoutExpired:
        raise Refused('aws 이력 기록 설정을 읽지 못함') from None
    value = done.stdout.strip().lower()
    if (done.returncode, value, done.stderr.strip()) != (1, b'', b'') and (done.returncode, value) != (0, b'disabled'):
        raise Refused('aws 이력 기록이 켜져 있거나 설정을 읽지 못함')


class Database:
    def __init__(self, host, port, user, password, write):
        if os.name == 'nt':
            os.add_dll_directory(os.path.dirname(LIBPQ))
        self.pq = pq = ctypes.CDLL(LIBPQ if os.name == 'nt' else ctypes.util.find_library('pq'))
        for name in ('PQconnectdbParams', 'PQgetResult'):
            getattr(pq, name).restype = ctypes.c_void_p
        for name in ('PQresultErrorField', 'PQgetvalue', 'PQcmdStatus', 'PQerrorMessage'):
            getattr(pq, name).restype = ctypes.c_char_p
        options = '-c statement_timeout=10000 -c lock_timeout=3000 -c client_min_messages=error'
        options += f' -c transaction_timeout={TRANSACTION_SECONDS * 1000}' if write else ' -c default_transaction_read_only=on'
        settings = {'host': host, 'hostaddr': '127.0.0.1', 'port': str(port), 'dbname': DB_NAME, 'user': user,
                    'password': password, 'sslmode': 'verify-full', 'sslrootcert': str(CA_FILE), 'gssencmode': 'disable',
                    'connect_timeout': '10', 'application_name': 'limit_apply',
                    'options': options}
        names = (ctypes.c_char_p * (len(settings) + 1))(*[key.encode() for key in settings], None)
        values = (ctypes.c_char_p * (len(settings) + 1))(*[value.encode() for value in settings.values()], None)
        self.conn = ctypes.c_void_p(pq.PQconnectdbParams(names, values, 0))
        if pq.PQstatus(self.conn) != 0:
            text = (pq.PQerrorMessage(self.conn) or b'').lower()
            self.close()
            raise Refused('DB 접속 실패: ' + ('서버 인증서가 맞지 않음' if b'certificate' in text else
                                          '인증 거절' if b'authentication' in text else '연결되지 않음'))
        try:
            if pq.PQsetnonblocking(self.conn, 1) != 0:
                raise Refused('DB 연결을 설정하지 못함')
            if self.query('SELECT current_database()')[0] != [DB_NAME]:
                raise Refused('DB 이름이 다름')
        except BaseException:
            self.close()
            raise

    def close(self):
        if self.conn:
            self.pq.PQfinish(self.conn)
            self.conn = None

    def query(self, text, seconds=20):
        pq, until, row, tag, state = self.pq, time.monotonic() + seconds, None, '', None

        def wait(sending):
            sock = [pq.PQsocket(self.conn)]
            readable, writable, _ = select.select(sock, sock if sending else [], [], max(0, until - time.monotonic()))
            if not (readable or writable) or time.monotonic() >= until:
                raise Refused(f'DB가 {seconds}초 안에 답하지 않음')
            if readable and not pq.PQconsumeInput(self.conn):
                raise Refused('DB 연결이 끊김')

        if not pq.PQsendQuery(self.conn, text.encode()):
            raise Refused('DB 연결이 끊김')
        while (unsent := pq.PQflush(self.conn)) == 1:
            wait(True)
        if unsent:
            raise Refused('DB 연결이 끊김')
        while True:
            while pq.PQisBusy(self.conn):
                wait(False)
            result = pq.PQgetResult(self.conn)
            if not result:
                break
            result = ctypes.c_void_p(result)
            if pq.PQresultStatus(result) not in (1, 2):
                state = state or (pq.PQresultErrorField(result, ord('C')) or b'-----').decode('ascii', 'replace')
            elif pq.PQntuples(result) == 1:
                row = [pq.PQgetvalue(result, 0, n).decode('utf-8', 'replace') for n in range(pq.PQnfields(result))]
            tag = (pq.PQcmdStatus(result) or b'').decode('ascii', 'replace')
            pq.PQclear(result)
        if state:
            raise Refused(f'DB 오류 SQLSTATE {state}')
        return row, tag

    def numbers(self, text):
        row = self.query(text)[0]
        if not row or not all(re.fullmatch(r'-?\d+', value) for value in row):
            raise Refused('DB 답을 읽을 수 없음')
        return tuple(int(value) for value in row)


@contextlib.contextmanager
def tunnel(host, port, problems):
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        local = probe.getsockname()[1]
    seen, opened = [], threading.Event()
    def read():
        for line in process.stdout:
            found = re.search(rb'SessionId: ([A-Za-z0-9_.@=,+-]+)', line)
            if found:
                seen.append(found.group(1).decode())
                say(f'터널 세션 {seen[0]}')
            if b'Port %d opened' % local in line:
                opened.set()

    process = subprocess.Popen(
        [*AWS, 'ssm', 'start-session', '--target', INSTANCE, '--region', REGION,
         '--document-name', 'AWS-StartPortForwardingSessionToRemoteHost', '--parameters',
         json.dumps({'host': [host], 'portNumber': [str(port)], 'localPortNumber': [str(local)]})],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL)
    try:
        threading.Thread(target=read, daemon=True).start()
        until = time.monotonic() + 60
        while not opened.wait(1) and process.poll() is None and time.monotonic() < until:
            pass
        if not opened.is_set() or not seen or process.poll() is not None:
            raise Refused('터널이 열리지 않음')
        yield local, process
    finally:
        try:
            if not seen:
                raise Refused('세션 ID를 받지 못함')
            aws('ssm', 'terminate-session', '--session-id', seen[0])
            for _ in range(6):
                found = aws('ssm', 'describe-sessions', '--state', 'History', '--filters',
                            f'key=SessionId,value={seen[0]}').get('Sessions', [])
                if [(item.get('SessionId'), item.get('Status')) for item in found] == [(seen[0], 'Terminated')]:
                    break
                time.sleep(5)
            else:
                raise Refused('세션이 끝난 기록이 없음')
        except BaseException as error:
            problems.append(str(error) if isinstance(error, Refused) else type(error).__name__)
        try:
            if process.poll() is None and os.name == 'nt':
                subprocess.run(['taskkill', '/PID', str(process.pid), '/T', '/F'], capture_output=True, timeout=30)
            elif process.poll() is None:
                process.kill()
            process.wait(30)
            with socket.socket() as probe:
                probe.settimeout(10)
                if probe.connect_ex(('127.0.0.1', local)) != errno.ECONNREFUSED:
                    problems.append('터널 포트가 닫힌 것을 확인하지 못함')
        except BaseException as error:
            problems.append(type(error).__name__)


def settled_limits(db):
    try:
        db.query(f'BEGIN ISOLATION LEVEL READ COMMITTED READ ONLY; SELECT pg_advisory_xact_lock_shared({ROLE_KEY})')
        return db.numbers(LIMITS)
    except BaseException as error:
        reason = error if isinstance(error, Refused) else type(error).__name__
        raise Unsettled(f'다른 변경이 끝난 것을 확인하지 못함({reason})') from None


def change(db, start, want, checked, sent, keep):
    db.query(f'BEGIN; SELECT pg_advisory_xact_lock({ROLE_KEY})')
    if time.monotonic() - checked[0] >= LOCK_SECONDS:
        raise Refused(f'잠금 확인을 시작한 지 {LOCK_SECONDS}초가 지남')
    kst_window.require(NEED_MINUTES)
    if db.numbers(LIMITS) != start:
        raise Refused('시작값이 다름')
    limit, reserved, member, operator, others = db.numbers(USAGE)
    usage = f'연결: 전체 {limit}, 예약 {reserved}, 회원 {member}, 운영 {operator}, 그 밖 {others}'
    if want == NEW and sum(want) + reserved + others > limit:
        raise Refused(f'DB 전체 연결 한도에 여유가 없음({usage})')
    if want == OLD and (member > want[0] or operator > want[1]):
        raise Refused(f'지금 연결 수가 되돌릴 한도보다 많음({usage})')
    db.query(f'ALTER ROLE sairo_member_runtime CONNECTION LIMIT {want[0]};'
             f' ALTER ROLE sairo_operator_runtime CONNECTION LIMIT {want[1]}')
    say(usage)
    if db.numbers(LIMITS) != want:
        raise Refused('바꾼 값이 다름')
    if not keep:
        if db.query('ROLLBACK')[1] != 'ROLLBACK':
            raise Refused('되돌린 것을 확인하지 못함')
        say('예행: 두 역할을 바꿀 수 있음, ROLLBACK 함')
        return
    kst_window.require(NEED_MINUTES)
    signal.signal(signal.SIGINT, signal.SIG_IGN)
    sent.append(True)
    if db.query('COMMIT')[1] != 'COMMIT':
        raise Refused('커밋되지 않음')


def run(argv, problems, sent):
    mode, checked = argv[0] if argv else '', []
    if mode == 'check' and len(argv) == 1:
        guard = lambda: kst_window.require(5)
    elif mode in STEPS and len(argv) == 5 and argv[1] == '--run-id' and argv[3] == '--sha' \
            and re.fullmatch(r'[0-9a-f]{40}', argv[4]):
        def guard():
            kst_window.require(NEED_MINUTES)
            began = time.monotonic()
            command([*GATE, 'verify', '--target', 'be', '--run-id', argv[2], '--sha', argv[4],
                     '--need-minutes', str(NEED_MINUTES)], 450, '공동 잠금 확인')
            checked[:] = [began]
            kst_window.require(NEED_MINUTES)
    else:
        raise Refused('사용법: check | rehearse, forward, back 중 하나와 --run-id ID --sha SHA40')
    guard()
    if hashlib.sha256(CA_FILE.read_bytes()).hexdigest() != CA_SHA256:
        raise Refused('인증서 묶음 파일이 다름')
    if aws('sts', 'get-caller-identity').get('Account') != ACCOUNT:
        raise Refused('AWS 계정이 다름')
    found = aws('rds', 'describe-db-instances', '--db-instance-identifier', DB_ID)['DBInstances']
    if len(found) != 1 or (found[0].get('DbiResourceId'), found[0].get('DBName'), found[0].get('DBInstanceArn')) != (
            DB_RESOURCE, DB_NAME, f'arn:aws:rds:{REGION}:{ACCOUNT}:db:{DB_ID}'):
        raise Refused('DB가 다름')
    host, port = found[0]['Endpoint']['Address'], found[0]['Endpoint']['Port']
    refuse_cli_history()
    secret = json.loads(aws('secretsmanager', 'get-secret-value', '--secret-id',
                            found[0]['MasterUserSecret']['SecretArn'])['SecretString'])
    with tunnel(host, port, problems) as (local, process):
        def connect(write=False):
            if process.poll() is not None:
                raise Refused('터널이 끊김')
            return contextlib.closing(Database(host, local, secret['username'], secret['password'], write))
        with connect() as db:
            now = settled_limits(db)
        say(f'지금 한도: 회원 {now[0]}, 운영 {now[1]}')
        if now not in (OLD, NEW):
            raise Refused('아는 값이 아님')
        if mode == 'check':
            return
        start, want = STEPS[mode]
        if now != start:
            raise Refused('시작값이 다름')
        guard()
        with connect(write=True) as db:
            change(db, start, want, checked, sent, mode != 'rehearse')
        with connect() as db:
            now = settled_limits(db)
        if now != (start if mode == 'rehearse' else want):
            raise Unsettled('다시 읽은 값이 다름')
        say(f'다시 읽은 한도: 회원 {now[0]}, 운영 {now[1]}')


def main(argv):
    for name in [name for name in os.environ if name.upper().startswith('PG')]:
        del os.environ[name]
    problems, sent, code = [], [], 4
    try:
        run(argv, problems, sent)
        say('완료')
        code = 0
    except BaseException as error:
        refused = isinstance(error, (Refused, SystemExit))
        if refused and not isinstance(error, Unsettled) and not sent and argv != ['check']:
            code = 20
        reason = error if refused else type(error).__name__
        say(f'멈춤: {reason}. 바꾼 것 없음' if code == 20 else f'결과 미확정: {reason}. check로 다시 읽기 전에는 이어 가지 않는다')
    for problem in problems:
        say(f'터널 종료 미확인: {problem}')
    return code or (5 if problems else 0)


def finish(argv):
    code = 4
    try:
        code = main(argv)
    finally:
        os._exit(code)


if __name__ == '__main__':
    finish(sys.argv[1:])
