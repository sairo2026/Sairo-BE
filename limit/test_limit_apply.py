import contextlib, hashlib, io, textwrap, time, json, os, pathlib, secrets, shutil, signal, socket, subprocess, sys, tempfile, types, unittest
here = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(here))
import kst_window, limit_apply as tool

BIN = pathlib.Path(tool.LIBPQ).parent if os.name == 'nt' else pathlib.Path(sorted(pathlib.Path('/usr/lib/postgresql').iterdir())[-1]) / 'bin'
PASSWORD = 'pw-' + secrets.token_hex(12)
HOST = 'db.limit.test'
SHA = 'a' * 40
CHANGE = ['--run-id', 'run-1', '--sha', SHA]


def sh(*args, **kw):
    done = subprocess.run([str(a) for a in args], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120, **kw)
    if done.returncode:
        raise RuntimeError(done.stdout.decode('utf-8', 'replace'))
    return done.stdout.decode('utf-8', 'replace')


def setUpModule():
    global work, data, port, originals
    work = pathlib.Path(tempfile.mkdtemp())
    data = work / 'data'
    (work / 'pw').write_text(PASSWORD)
    conf = work / 'openssl.cnf'
    conf.write_text('[req]\ndistinguished_name=dn\n[dn]\n[ca]\nbasicConstraints=critical,CA:TRUE\n')
    for name in ('ca', 'otherca'):
        sh('openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2', '-subj', f'/CN={name}', '-config', conf,
           '-extensions', 'ca', '-keyout', work / f'{name}.key', '-out', work / f'{name}.pem')
    sh('openssl', 'req', '-newkey', 'rsa:2048', '-nodes', '-subj', f'/CN={HOST}', '-config', conf, '-keyout', work / 'server.key', '-out', work / 'server.csr')
    (work / 'ext').write_text(f'subjectAltName=DNS:{HOST}\n')
    sh('openssl', 'x509', '-req', '-in', work / 'server.csr', '-CA', work / 'ca.pem', '-CAkey', work / 'ca.key', '-CAcreateserial',
       '-days', '2', '-extfile', work / 'ext', '-out', work / 'server.pem')
    sh(BIN / 'initdb', '-D', data, '-U', 'boss', '-A', 'scram-sha-256', f'--pwfile={work / "pw"}', '-E', 'UTF8', '--no-locale')
    shutil.copy(work / 'server.pem', data / 'server.crt')
    shutil.copy(work / 'server.key', data / 'server.key')
    os.chmod(data / 'server.key', 0o600)
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        port = probe.getsockname()[1]
    with open(data / 'postgresql.conf', 'a') as f:
        f.write(f"\nport={port}\nssl=on\nlisten_addresses='127.0.0.1'\nlog_statement='all'\nlog_connections=on\n")
        if os.name != 'nt':
            f.write(f"unix_socket_directories='{work}'\n")
    with open(data / 'pg_hba.conf', 'w') as f:
        f.write('hostssl all all 127.0.0.1/32 scram-sha-256\n')
    start = subprocess.run([str(BIN / 'pg_ctl'), '-D', str(data), '-l', str(work / 'server.log'), '-w', 'start'],
                           stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=120)
    assert start.returncode == 0
    admin('CREATE DATABASE sairo', db='postgres')
    admin('CREATE ROLE sairo_member_runtime LOGIN CONNECTION LIMIT 25')
    admin('CREATE ROLE sairo_operator_runtime LOGIN CONNECTION LIMIT 10')
    tool.AWS = [sys.executable, str(here / 'fake_aws.py')]
    tool.GATE = [sys.executable, str(here / 'fake_gate.py')]
    tool.CA_FILE = work / 'ca.pem'
    tool.CA_SHA256 = hashlib.sha256((work / 'ca.pem').read_bytes()).hexdigest()
    originals = {name: getattr(tool, name) for name in ('CA_FILE', 'CA_SHA256', 'USAGE', 'DB_NAME', 'TRANSACTION_SECONDS')}


def tearDownModule():
    sh(BIN / 'pg_ctl', '-D', data, '-m', 'immediate', '-w', 'stop')


def admin(sql, db='sairo', quiet=False):
    env = dict(os.environ, PGPASSWORD=PASSWORD, **({'PGOPTIONS': '-c log_statement=none'} if quiet else {}))
    return sh(BIN / 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-c', sql, f'host=127.0.0.1 port={port} user=boss dbname={db} sslmode=require', env=env).strip()


class LimitTest(unittest.TestCase):
    def setUp(self):
        for name in ('children.log', 'terminated', 'gate', 'tunnel.pid', 'stall'):
            (here / name).unlink(missing_ok=True)
        for name, value in originals.items():
            setattr(tool, name, value)
        kst_window.left = 99
        kst_window.calls.clear()
        self.query = tool.Database.query
        self.addCleanup(setattr, tool.Database, 'query', self.query)
        self.addCleanup(signal.signal, signal.SIGINT, signal.getsignal(signal.SIGINT))
        self.limits(25, 10)
        self.logged = len((work / 'server.log').read_text(encoding='utf-8', errors='replace'))
        self.state()

    def state(self, **changes):
        db = {'DbiResourceId': tool.DB_RESOURCE, 'DBName': 'sairo',
              'DBInstanceArn': f'arn:aws:rds:{tool.REGION}:{tool.ACCOUNT}:db:{tool.DB_ID}',
              'Endpoint': {'Address': HOST, 'Port': 5432}, 'MasterUserSecret': {'SecretArn': 'arn:secret'}}
        db.update(changes.pop('db', {}))
        (here / 'state.json').write_text(json.dumps({'account': tool.ACCOUNT, 'db': db, 'password': PASSWORD, 'pg_port': port, **changes}))

    def limits(self, member, operator):
        admin(f'ALTER ROLE sairo_member_runtime CONNECTION LIMIT {member}')
        admin(f'ALTER ROLE sairo_operator_runtime CONNECTION LIMIT {operator}')

    def now(self):
        return admin("SELECT string_agg(rolconnlimit::text, '/' ORDER BY rolname) FROM pg_roles WHERE rolname LIKE 'sairo%runtime'")

    def go(self, *argv, code, left, says=''):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            got = tool.main(list(argv))
        text = out.getvalue()
        self.assertEqual((got, self.now()), (code, left), text)
        self.assertIn(says, text)
        self.assertNotIn(PASSWORD, text)
        children = (here / 'children.log').read_text() if (here / 'children.log').exists() else ''
        self.assertNotIn(PASSWORD, children)
        for line in children.splitlines():
            self.assertEqual([k for k in json.loads(line)['env'] if k.upper().startswith('PG')], [])
        return text

    def test_check_accepts_only_the_two_known_pairs_and_never_writes(self):
        self.go('check', code=0, left='25/10', says='회원 25, 운영 10')
        self.limits(35, 25)
        self.go('check', code=0, left='35/25')
        for pair in ((35, 10), (25, 25), (-1, 10), (0, 0)):
            self.limits(*pair)
            self.go('check', code=4, left='%d/%d' % pair, says='아는 값이 아님')
        self.assertFalse((here / 'gate').exists())
        self.assertEqual(set(kst_window.calls), {5})

    def test_forward_and_back_change_both_and_a_repeat_changes_nothing(self):
        os.environ['PGPASSWORD'] = 'other'
        os.environ['PGHOST'] = '203.0.113.1'
        before = admin("SELECT md5(string_agg(r::text, ',' ORDER BY rolname)) FROM pg_roles r")
        text = self.go('forward', *CHANGE, code=0, left='35/25', says='다시 읽은 한도: 회원 35, 운영 25')
        self.assertIn('연결: 전체', text)
        self.assertEqual((here / 'terminated').read_text(), 'tester-0abc')
        self.go('forward', *CHANGE, code=20, left='35/25', says='시작값이 다름')
        self.go('back', *CHANGE, code=0, left='25/10')
        self.go('back', *CHANGE, code=20, left='25/10', says='시작값이 다름')
        self.assertEqual(admin("SELECT md5(string_agg(r::text, ',' ORDER BY rolname)) FROM pg_roles r"), before)

    def test_wrong_usage_is_refused_before_anything_runs(self):
        for argv in ((), ('now',), ('forward',), ('forward', '--run-id', 'x', '--sha', 'abc'), ('check', 'x')):
            self.go(*argv, code=20, left='25/10', says='사용법')
            self.assertFalse((here / 'children.log').exists())

    def test_other_account_database_or_name_is_refused(self):
        for change in ({'account': '999999999999'}, {'db': {'DbiResourceId': 'db-X'}}, {'db': {'DBName': 'other'}},
                       {'db': {'DBInstanceArn': 'arn:aws:rds:us-east-1:1:db:sairo-db'}}):
            self.state(**change)
            self.go('forward', *CHANGE, code=20, left='25/10', says='다름')
            self.assertFalse((here / 'tunnel.pid').exists())
        self.state()
        real = tool.Database.query
        tool.Database.query = lambda db, text, *a: (['other'], '') if 'current_database' in text else real(db, text, *a)
        self.go('forward', *CHANGE, code=20, left='25/10', says='DB 이름이 다름')

    def test_server_certificate_is_verified(self):
        tool.CA_SHA256 = '0' * 64
        self.go('check', code=4, left='25/10', says='인증서 묶음 파일이 다름')
        tool.CA_FILE = work / 'otherca.pem'
        tool.CA_SHA256 = hashlib.sha256(tool.CA_FILE.read_bytes()).hexdigest()
        self.go('forward', *CHANGE, code=20, left='25/10', says='서버 인증서가 맞지 않음')
        tool.CA_FILE, tool.CA_SHA256 = originals['CA_FILE'], originals['CA_SHA256']
        self.state(db={'Endpoint': {'Address': 'elsewhere.limit.test', 'Port': 5432}})
        self.go('forward', *CHANGE, code=20, left='25/10', says='서버 인증서가 맞지 않음')

    def test_window_and_lock_are_checked_again_right_before_the_change(self):
        for left in range(6):
            kst_window.left = left
            self.go('forward', *CHANGE, code=20, left='25/10', says='window is closed')
        kst_window.left = 99
        kst_window.calls.clear()
        kst_window.left = 6
        self.go('forward', *CHANGE, code=0, left='35/25')
        self.limits(25, 10)
        kst_window.left = 99
        for passes in (0, 1):
            (here / 'gate').write_text(str(passes))
            self.go('forward', *CHANGE, code=20, left='25/10', says='공동 잠금 확인')
        kst_window.left = 0
        self.go('check', code=4, left='25/10', says='window is closed')

    def test_capacity_and_current_connections_stop_the_change(self):
        for usage, ok in (('SELECT 70, 3, 0, 0, 7', True), ('SELECT 70, 3, 0, 0, 8', False)):
            tool.USAGE = usage
            self.go('forward', *CHANGE, code=0 if ok else 20, left='35/25' if ok else '25/10', says='' if ok else '여유가 없음')
            self.limits(25, 10)
        self.limits(35, 25)
        for usage in ('SELECT 200, 3, 26, 0, 1', 'SELECT 200, 3, 0, 11, 1'):
            tool.USAGE = usage
            self.go('back', *CHANGE, code=20, left='35/25', says='되돌릴 한도보다 많음')

    def after(self, start, action):
        real = self.query
        def wrapped(db, text, *a):
            answer = real(db, text, *a)
            if text.startswith(start):
                action()
            return answer
        tool.Database.query = wrapped

    def test_connections_are_counted_after_the_lock_is_held(self):
        for mode, pair, full, says in (('forward', (25, 10), 'SELECT 70, 3, 0, 0, 8', '여유가 없음'),
                                       ('back', (35, 25), 'SELECT 200, 3, 0, 11, 1', '되돌릴 한도보다 많음')):
            self.limits(*pair)
            tool.USAGE = 'SELECT 200, 3, 0, 0, 1'
            self.after('BEGIN;', lambda: setattr(tool, 'USAGE', full))
            self.go(mode, *CHANGE, code=20, left='%d/%d' % pair, says=says)

    def test_write_connection_opens_after_the_long_lock_check(self):
        order, command, init = [], tool.command, tool.Database.__init__
        self.addCleanup(setattr, tool, 'command', command)
        self.addCleanup(setattr, tool.Database, '__init__', init)
        tool.command = lambda args, seconds, what: (command(args, seconds, what), order.append(what))[0]
        tool.Database.__init__ = lambda db, *a: (order.append('write' if a[-1] else 'read'), init(db, *a))[1]
        self.go('forward', *CHANGE, code=0, left='35/25')
        self.assertEqual([x for x in order if not x.startswith('aws')], ['공동 잠금 확인', 'read', '공동 잠금 확인', 'write', 'read'])

    def test_lock_check_may_be_slow_but_not_old(self):
        self.assertLess(tool.LOCK_SECONDS + tool.TRANSACTION_SECONDS, tool.NEED_MINUTES * 60 / 2)
        real, late, command = time.monotonic, [], tool.command
        self.addCleanup(setattr, time, 'monotonic', real)
        self.addCleanup(setattr, tool, 'command', command)
        time.monotonic = lambda: real() + sum(late)
        def slow(args, seconds, what):
            answer = command(args, seconds, what)
            if what == '공동 잠금 확인':
                self.assertEqual(args[-2:], ['--need-minutes', '40'])
                late.append(wait)
            return answer
        tool.command = slow
        wait = 445
        self.go('forward', *CHANGE, code=0, left='35/25')
        self.limits(25, 10)
        self.logged = len((work / 'server.log').read_text(encoding='utf-8', errors='replace'))
        wait = 600
        self.go('forward', *CHANGE, code=20, left='25/10', says='잠금 확인을 시작한 지 600초가 지남')
        wait = 0
        self.after('BEGIN;', lambda: late.append(600))
        self.go('forward', *CHANGE, code=20, left='25/10', says='잠금 확인을 시작한 지 600초가 지남')
        self.assertNotIn('ALTER ROLE', (work / 'server.log').read_text(encoding='utf-8', errors='replace')[self.logged:])

    def test_limits_are_not_reported_while_another_change_is_open(self):
        def holder(*more):
            db = tool.Database(HOST, port, 'boss', PASSWORD, True)
            self.addCleanup(db.close)
            self.query(db, '; '.join([f'BEGIN; SELECT pg_advisory_xact_lock({tool.ROLE_KEY})', *more]))
            return db
        tool.TRANSACTION_SECONDS = 120
        other = holder('ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35', 'ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 25')
        for argv in (('check',), ('forward', *CHANGE)):
            text = self.go(*argv, code=4, left='25/10', says='결과 미확정: 다른 변경이 끝난 것을 확인하지 못함(DB 오류 SQLSTATE 55P03)')
            self.assertNotIn('지금 한도', text)
            self.assertNotIn('바꾼 것 없음', text)
        self.query(other, 'COMMIT')
        self.go('check', code=0, left='35/25', says='지금 한도: 회원 35, 운영 25')
        self.after('COMMIT', holder)
        text = self.go('back', *CHANGE, code=4, left='25/10', says='결과 미확정')
        self.assertNotIn('다시 읽은 한도', text)

    def test_server_ends_a_change_that_takes_too_long(self):
        timeouts, real = [], self.query
        tool.Database.query = lambda db, text, *a: (text.startswith('BEGIN;') and timeouts.append(real(db, 'SHOW transaction_timeout')[0]), real(db, text, *a))[1]
        self.go('rehearse', *CHANGE, code=0, left='25/10')
        self.assertEqual(timeouts, [['30s']])
        tool.TRANSACTION_SECONDS = 6
        for start, code in (('ALTER', 20), ('ROLLBACK', 20), ('COMMIT', 4)):
            def paused(db, text, *a):
                if text.startswith(start):
                    time.sleep(8)
                return real(db, text, *a)
            tool.Database.query = paused
            text = self.go('rehearse' if start == 'ROLLBACK' else 'forward', *CHANGE, code=code, left='25/10')
            self.assertEqual('바꾼 것 없음' in text, code == 20)
        log = (work / 'server.log').read_text(encoding='utf-8', errors='replace')[self.logged:]
        self.assertEqual(log.count('terminating connection due to transaction timeout'), 3)

    def test_a_read_cut_off_after_the_lock_is_unknown(self):
        real = self.query
        tool.Database.query = lambda db, text, *a: real(db, 'SELECT 1/0' if text == tool.LIMITS else text, *a)
        for argv in (('check',), ('rehearse', *CHANGE), ('forward', *CHANGE)):
            text = self.go(*argv, code=4, left='25/10', says='결과 미확정: 다른 변경이 끝난 것을 확인하지 못함(DB 오류 SQLSTATE 22012)')
            self.assertNotIn('바꾼 것 없음', text)

    def test_rehearsal_that_finds_another_value_afterwards_is_unknown(self):
        self.after('ROLLBACK', lambda: self.limits(30, 10))
        self.go('rehearse', *CHANGE, code=4, left='30/10', says='결과 미확정: 다시 읽은 값이 다름')

    def test_expired_wait_stops_at_once(self):
        self.addCleanup(setattr, tool, 'select', tool.select)
        tool.select = types.SimpleNamespace(select=lambda *a: ([], [], []))
        self.go('check', code=4, left='25/10', says='안에 답하지 않음')

    def test_tunnel_is_cleaned_when_its_reader_cannot_start(self):
        real = tool.threading.Thread
        self.addCleanup(setattr, tool.threading, 'Thread', real)
        def thread(*args, **kw):
            if getattr(kw.get('target'), '__module__', '') == 'limit_apply':
                raise RuntimeError('no thread')
            return real(*args, **kw)
        tool.threading.Thread = thread
        self.go('check', code=4, left='25/10', says='터널 종료 미확인: 세션 ID를 받지 못함')

    def test_sending_has_the_same_limit(self):
        real, took = self.query, []
        def stalled(db, text, *a):
            if not text.startswith('BEGIN;'):
                return real(db, text, *a)
            (here / 'stall').touch()
            began = time.monotonic()
            try:
                return real(db, 'SELECT 1' + ' ' * 80_000_000, 3)
            finally:
                took.append(time.monotonic() - began)
        tool.Database.query = stalled
        self.go('forward', *CHANGE, code=20, left='25/10', says='3초 안에 답하지 않음')
        self.assertLess(took[0], 10)

    def test_connection_is_closed_when_the_name_cannot_be_read(self):
        closed, close = [], tool.Database.close
        self.addCleanup(setattr, tool.Database, 'close', close)
        tool.Database.close = lambda db: (closed.append(bool(db.conn)), close(db))[1]
        real = self.query
        tool.Database.query = lambda db, text, *a: real(db, 'SELECT 1/0' if 'current_database' in text else text, *a)
        self.go('check', code=4, left='25/10', says='SQLSTATE 22012')
        self.assertEqual(closed, [True])

    def test_secret_is_not_read_when_the_cli_keeps_history(self):
        for history in ({'out': 'enabled', 'code': 0}, {'out': 'Enabled', 'code': 0}, {'out': '', 'code': 255}, {'out': 'other', 'code': 0}):
            (here / 'children.log').unlink(missing_ok=True)
            self.state(history=history)
            self.go('forward', *CHANGE, code=20, left='25/10', says='aws 이력 기록')
            self.assertNotIn('get-secret-value', (here / 'children.log').read_text())
        self.state(history={'out': 'disabled', 'code': 0})
        self.go('check', code=0, left='25/10')

    def test_only_a_refused_connection_means_the_port_is_closed(self):
        self.addCleanup(lambda: delattr(socket.socket, 'connect_ex'))
        for answer in (0, 10035, 11, 110):
            socket.socket.connect_ex = lambda s, a: answer
            self.go('check', code=5, left='25/10', says='터널 종료 미확인: 터널 포트가 닫힌 것을 확인하지 못함')

    def test_broken_output_never_hides_a_sent_commit(self):
        runner = textwrap.dedent('''
            import json, os, pathlib, signal, sys
            given = json.loads(sys.argv[1])
            sys.path.insert(0, given['here'])
            import limit_apply as tool
            tool.AWS, tool.GATE, tool.CA_SHA256 = given['aws'], given['gate'], given['sha']
            tool.CA_FILE = pathlib.Path(given['ca'])
            real = tool.Database.query
            def query(db, text, *a):
                answer = real(db, text, *a)
                if text == given['at']:
                    r, w = os.pipe()
                    os.close(r)
                    os.dup2(w, 1)
                    if given['raises']:
                        raise KeyboardInterrupt
                return answer
            tool.Database.query = query
            tool.finish(given['argv'])
        ''')
        for at, raises, code, left in (('COMMIT', False, 0, '35/25'), ('COMMIT', True, 4, '35/25'), ('SELECT current_database()', False, 4, '25/10')):
            with self.subTest(at=at, raises=raises):
                self.limits(25, 10)
                given = {'here': str(here), 'aws': tool.AWS, 'gate': tool.GATE, 'sha': tool.CA_SHA256, 'ca': str(tool.CA_FILE),
                         'at': at, 'raises': raises, 'argv': ['forward', *CHANGE]}
                done = subprocess.run([sys.executable, '-c', runner, json.dumps(given)], stdin=subprocess.DEVNULL, capture_output=True, timeout=120)
                self.assertEqual((done.returncode, self.now()), (code, left), done.stderr)

    def test_end_without_an_answer_from_main_is_unknown(self):
        runner = ('import sys; sys.path.insert(0, sys.argv[1]); import limit_apply as tool\n'
                  'def broken(*a):\n    raise MemoryError\n'
                  'def cut(text):\n    raise KeyboardInterrupt\n'
                  'setattr(tool, sys.argv[2], broken if sys.argv[2] == "main" else cut)\n'
                  'tool.finish(["wrong"])')
        for name in ('main', 'say'):
            self.assertEqual(subprocess.run([sys.executable, '-c', runner, str(here), name], capture_output=True, timeout=60).returncode, 4)

    def test_unexpected_failure_while_reading_or_changing_is_unknown(self):
        real = self.query
        for error in (OSError, KeyboardInterrupt):
            for argv, at in ((('check',), 'SELECT max(rolconnlimit)'), (('forward', *CHANGE), 'SELECT max(rolconnlimit)'),
                             (('rehearse', *CHANGE), 'BEGIN ISOLATION'), (('forward', *CHANGE), 'ALTER')):
                def broken(db, text, *a):
                    if text.startswith(at):
                        raise error('must not be shown')
                    return real(db, text, *a)
                tool.Database.query = broken
                text = self.go(*argv, code=4, left='25/10', says=error.__name__)
                self.assertNotIn('must not be shown', text)
                self.assertNotIn('바꾼 것 없음', text)

    def test_interrupt_while_the_result_is_printed_is_unknown(self):
        real = tool.say
        self.addCleanup(setattr, tool, 'say', real)
        def cut(start):
            def say(text):
                if text.startswith(start):
                    raise KeyboardInterrupt
                real(text)
            return say
        for start, mode, left in (('다시 읽은 한도', 'rehearse', '25/10'), ('다시 읽은 한도', 'forward', '35/25'), ('완료', 'back', '25/10')):
            tool.say = cut(start)
            self.go(mode, *CHANGE, code=4, left=left, says='결과 미확정: KeyboardInterrupt')

    def test_lost_commit_answer_is_reported_as_unknown_and_never_retried(self):
        real = self.query
        for sent, left in ((False, '25/10'), (True, '35/25')):
            self.limits(25, 10)
            asked = []
            def lost(db, text, *a):
                if text != 'COMMIT':
                    return real(db, text, *a)
                asked.append(text)
                if sent:
                    real(db, text, *a)
                os.kill(int((here / 'tunnel.pid').read_text()), signal.SIGTERM)
                return real(db, 'SELECT 1' if sent else text, *a)
            tool.Database.query = lost
            self.go('forward', *CHANGE, code=4, left=left, says='결과 미확정')
            self.assertEqual(asked, ['COMMIT'])
            tool.Database.query = real
            self.go('check', code=0, left=left)

    def test_interrupt_after_the_commit_is_unknown(self):
        real = self.query
        def stop(db, text, *a):
            if text == 'COMMIT':
                real(db, text, *a)
                raise KeyboardInterrupt
            return real(db, text, *a)
        tool.Database.query = stop
        self.go('forward', *CHANGE, code=4, left='35/25', says='결과 미확정: KeyboardInterrupt')

    def test_failure_between_the_two_changes_leaves_the_old_pair(self):
        real = self.query
        def broken(db, text, *a):
            return real(db, text.replace('sairo_operator_runtime CONNECTION', 'missing_role CONNECTION'), *a)
        tool.Database.query = broken
        self.go('forward', *CHANGE, code=20, left='25/10', says='SQLSTATE 42704')

    def test_start_value_is_read_again_inside_the_transaction(self):
        real = self.query
        def moved(db, text, *a):
            if text.startswith('BEGIN;'):
                self.limits(30, 10)
            return real(db, text, *a)
        tool.Database.query = moved
        self.go('forward', *CHANGE, code=20, left='30/10', says='시작값이 다름')

    def test_waiting_has_a_limit(self):
        real = self.query
        def slow(db, text, *a):
            return real(db, 'SELECT pg_sleep(6)', 1) if text.startswith('BEGIN;') else real(db, text, *a)
        tool.Database.query = slow
        self.go('forward', *CHANGE, code=20, left='25/10', says='1초 안에 답하지 않음')

    def test_errors_show_only_allowed_information(self):
        self.state(password='wrong-' + PASSWORD[3:])
        self.go('check', code=4, left='25/10', says='인증 거절')
        for what in ('sts get-caller-identity', 'rds describe-db-instances', 'secretsmanager get-secret-value'):
            self.state(fail=what)
            text = self.go('check', code=4, left='25/10', says=f'aws {what}: 실패(종료 코드 3)')
            self.assertNotIn('secret-looking', text)

    def test_tunnel_end_is_confirmed(self):
        real_sleep = tool.time.sleep
        tool.time.sleep = lambda s: None
        self.addCleanup(setattr, tool.time, 'sleep', real_sleep)
        self.state(never_ends=True)
        self.go('forward', *CHANGE, code=5, left='35/25', says='터널 종료 미확인: 세션이 끝난 기록이 없음')
        self.state(fail='ssm terminate-session')
        self.go('check', code=5, left='35/25', says='터널 종료 미확인: aws ssm terminate-session')
        self.state(fail='ssm start-session')
        self.go('check', code=4, left='35/25', says='터널이 열리지 않음')

    def test_owner_without_superuser_can_change_only_what_it_manages(self):
        admin(f"CREATE ROLE owner LOGIN CREATEROLE PASSWORD '{PASSWORD}'", quiet=True)
        self.addCleanup(admin, 'DROP ROLE owner')
        admin('GRANT pg_monitor TO owner')
        self.state(username='owner')
        for mode in ('rehearse', 'forward'):
            self.go(mode, *CHANGE, code=20, left='25/10', says='SQLSTATE 42501')
        admin('GRANT sairo_member_runtime, sairo_operator_runtime TO owner WITH ADMIN OPTION')
        self.addCleanup(admin, 'REVOKE sairo_member_runtime, sairo_operator_runtime FROM owner')
        self.go('forward', *CHANGE, code=0, left='35/25')

    def test_rehearsal_tries_both_changes_and_keeps_nothing(self):
        before = admin("SELECT md5(string_agg(r::text, ',' ORDER BY rolname)) FROM pg_roles r")
        asked, real = [], self.query
        tool.Database.query = lambda db, text, *a: (asked.append(text), real(db, text, *a))[1]
        text = self.go('rehearse', *CHANGE, code=0, left='25/10', says='예행: 두 역할을 바꿀 수 있음')
        self.assertIn('다시 읽은 한도: 회원 25, 운영 10', text)
        self.assertEqual(sum('ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35; ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 25' in t for t in asked), 1)
        self.assertIn('ROLLBACK', asked)
        self.assertNotIn('COMMIT', asked)
        tool.Database.query = real
        self.assertEqual(admin("SELECT md5(string_agg(r::text, ',' ORDER BY rolname)) FROM pg_roles r"), before)
        (here / 'gate').write_text('1')
        self.go('rehearse', *CHANGE, code=20, left='25/10', says='공동 잠금 확인')
        (here / 'gate').unlink()
        self.limits(35, 25)
        self.go('rehearse', *CHANGE, code=20, left='35/25', says='시작값이 다름')

    def test_tunnel_that_never_opens_is_given_up(self):
        self.state(tunnel='silent')
        self.go('check', code=4, left='25/10', says='터널 종료 미확인: 세션 ID를 받지 못함')

    def test_password_is_not_in_the_database_log_or_the_work_files(self):
        self.go('forward', *CHANGE, code=0, left='35/25')
        log = (work / 'server.log').read_text(encoding='utf-8', errors='replace')
        self.assertIn('sairo_operator_runtime CONNECTION LIMIT 25', log)
        self.assertNotIn(PASSWORD, log)


if __name__ == '__main__':
    unittest.main(verbosity=2, warnings='ignore')
