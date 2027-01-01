import json, os, pathlib, select, socket, sys, threading, time
here = pathlib.Path(__file__).parent
state = json.loads((here / 'state.json').read_text())
with open(here / 'children.log', 'a') as log:
    log.write(json.dumps({'argv': sys.argv, 'env': dict(os.environ)}) + '\n')
what = ' '.join(sys.argv[1:3])
if state.get('fail') == what:
    print('secret-looking output', file=sys.stderr)
    sys.exit(3)
if what == 'sts get-caller-identity':
    print(json.dumps({'Account': state['account']}))
elif what == 'rds describe-db-instances':
    print(json.dumps({'DBInstances': [state['db']]}))
elif what == 'secretsmanager get-secret-value':
    print(json.dumps({'SecretString': json.dumps({'username': state.get('username', 'boss'), 'password': state['password']})}))
elif what == 'configure get':
    history = state.get('history', {'out': '', 'code': 1})
    print(history['out'], end='')
    sys.exit(history['code'])
elif what == 'ssm terminate-session':
    (here / 'terminated').write_text(sys.argv[sys.argv.index('--session-id') + 1])
elif what == 'ssm describe-sessions':
    ended = (here / 'terminated').exists() and not state.get('never_ends')
    print(json.dumps({'Sessions': [{'SessionId': 'tester-0abc', 'Status': 'Terminated'}] if ended else []}))
elif what == 'ssm start-session':
    if state.get('tunnel') == 'silent':
        time.sleep(600)
    asked = json.loads(sys.argv[sys.argv.index('--parameters') + 1])
    local = int(asked['localPortNumber'][0])
    (here / 'tunnel.pid').write_text(str(os.getpid()))
    server = socket.create_server(('127.0.0.1', local))
    print('\nStarting session with SessionId: tester-0abc', flush=True)
    print(f'Port {local} opened for sessionId tester-0abc.', flush=True)
    def pump(a):
        b = socket.create_connection(('127.0.0.1', state['pg_port']))
        try:
            while True:
                for s in select.select([a, b], [], [])[0]:
                    while (here / 'stall').exists():
                        time.sleep(0.1)
                    data = s.recv(65536)
                    if not data:
                        return
                    (b if s is a else a).sendall(data)
        except OSError:
            pass
        finally:
            a.close(); b.close()
    while True:
        threading.Thread(target=pump, args=(server.accept()[0],), daemon=True).start()
