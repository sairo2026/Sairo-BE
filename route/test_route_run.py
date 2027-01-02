import contextlib,gzip,base64,io,json,os,pathlib,re,subprocess,sys,tempfile,types,unittest
sys.path.insert(0,os.path.dirname(os.path.abspath(__file__)))
import route_run as tool
NEW,OLD='1'*40,'2'*40
class Run(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup); self.sent=[]; self.limits=[]; self.answers=[('Success',0)]; self.fail=None; self.codes=[401]
        self.reply={'Command':{'CommandId':'c'}}
        self.old=(tool.aws,tool.time,tool.outside,tool.lock_end,sys.argv,tempfile.tempdir); self.addCleanup(self.back)
        now=[0]
        tool.time=types.SimpleNamespace(sleep=lambda s:now.__setitem__(0,now[0]+s),monotonic=lambda:now[0])
        tool.aws=self.aws; tool.outside=lambda p:self.codes[0]; tool.lock_end=lambda a:1798840800; tempfile.tempdir=self.temp.name
    def back(self): tool.aws,tool.time,tool.outside,tool.lock_end,sys.argv,tempfile.tempdir=self.old
    def aws(self,*a,timeout):
        self.limits.append((a[1],timeout))
        if a[1]=='send-command':
            path=pathlib.Path(a[3][7:]); self.sent.append((path,json.loads(path.read_text())))
            if self.fail: raise RuntimeError(self.fail)
            if isinstance(self.reply,BaseException): raise self.reply
            return self.reply
        s=self.answers.pop(0) if len(self.answers)>1 else self.answers[0]
        if s is None: raise RuntimeError('not yet')
        return {'Status':s[0],'ResponseCode':s[1],'StandardOutputContent':'','StandardErrorContent':''}
    def run_tool(self,*a):
        sys.argv=['route_run.py',*a]
        with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(io.StringIO()):
            try: code=tool.main()
            except SystemExit as e: code=e.code
        self.out=out.getvalue(); return code
    restore=('restore','8081','8083',NEW,'--run-id','r'*32,'--sha',NEW)
    def test_each_call_has_its_own_file_and_removes_it(self):
        self.assertEqual(self.run_tool('check'),0); self.assertEqual(self.run_tool(*self.restore),0)
        a,b=self.sent
        self.assertNotEqual(a[0],b[0]); self.assertEqual(os.listdir(self.temp.name),[])
        self.assertTrue(a[1]['Parameters']['commands'][0].endswith(' route check'))
        self.assertTrue(b[1]['Parameters']['commands'][0].endswith(' route restore 8081 8083 '+NEW+' 1798840800 '+NEW+' none'))
        self.fail='timeout'; self.assertEqual(self.run_tool(*self.restore),4); self.assertEqual(os.listdir(self.temp.name),[])
    def test_remote_failure_reaches_the_exit_code(self):
        for answer,code in ((('Failed',1),1),(('Failed',2),2),(('Failed',3),3),(('Failed',137),4),(('TimedOut',-1),4),(('Cancelled',-1),4),(('Undeliverable',-1),4),(('Success',0),0)):
            with self.subTest(answer=answer): self.answers=[None,('InProgress',-1),answer]; self.assertEqual(self.run_tool(*self.restore),code)
        for forever in (None,('InProgress',-1)): self.answers=[forever]; self.assertEqual(self.run_tool(*self.restore),4)
        self.answers=[('Success',0)]; self.codes=[502]; self.assertEqual(self.run_tool(*self.restore),2)
    def test_anything_unreadable_after_sending_is_unknown(self):
        for reply in (json.JSONDecodeError('x','',0),{},{'Command':None},OSError('x'),KeyboardInterrupt()):
            with self.subTest(reply=reply): self.reply=reply; self.assertEqual(self.run_tool(*self.restore),4); self.assertIn('RESULT UNKNOWN',self.out)
        self.reply={'Command':{'CommandId':'c'}}; self.answers=[('Success',None)]; self.assertEqual(self.run_tool(*self.restore),4)
    def test_nothing_is_asked_after_the_shared_deadline(self):
        for spent,questions in ((350,3),(355,1),(356,1),(357,0),(358,0),(400,0)):
            with self.subTest(spent=spent):
                start=tool.time.monotonic(); asked=[]
                def aws(*a,timeout):
                    if a[1]=='send-command': tool.time.sleep(spent)
                    else: asked.append(tool.time.monotonic()+timeout)
                    return self.aws(*a,timeout=timeout)
                tool.aws=aws; self.answers=[('InProgress',-1)]
                self.assertEqual(self.run_tool('check'),4); self.assertIn('RESULT UNKNOWN',self.out)
                self.assertEqual(len(asked),questions); self.assertTrue(all(end<=start+360 for end in asked),asked)
    def test_broken_answer_to_the_send_call_is_unknown(self):
        tool.aws=self.old[0]; run=tool.subprocess.run
        try:
            for out in (b'',b'{"Command"',b'[]'):
                tool.subprocess.run=lambda *a,**k:types.SimpleNamespace(returncode=0,stdout=out,stderr=b'')
                with self.subTest(out=out): self.assertEqual(self.run_tool(*self.restore),4)
        finally: tool.subprocess.run=run
    def test_confirmed_only_after_the_outside_check(self):
        self.assertEqual(self.run_tool(*self.restore),0); self.assertIn('CONFIRMED',self.out)
        self.codes=[404]; self.assertEqual(self.run_tool(*self.restore),2); self.assertNotIn('CONFIRMED',self.out)
        self.codes=[401]; self.answers=[('Failed',2)]; self.assertEqual(self.run_tool(*self.restore),2); self.assertNotIn('CONFIRMED',self.out); self.assertIn('from outside',self.out)
        self.codes=[502]
        for answer in (('Success',0),('Failed',2),('Failed',3)):
            with self.subTest(answer=answer):
                sent=len(self.sent); self.answers=[answer]; self.assertEqual(self.run_tool(*self.restore),2); self.assertIn('ACTION REQUIRED',self.out)
                self.assertIn('route_run.py check',self.out); self.assertIn('route_run.py restore 8080 8082 <full image SHA',self.out); self.assertEqual(len(self.sent),sent+1)
    def test_refusal_asks_for_the_same_request_again(self):
        self.codes=[502]; self.answers=[('Failed',1)]
        for extra in ((),('--rollback-sha',OLD)):
            with self.subTest(extra=extra):
                self.sent.clear(); self.assertEqual(self.run_tool(*self.restore,*extra),2); self.assertEqual(len(self.sent),1)
                self.assertIn('ACTION REQUIRED',self.out); self.assertLess(self.out.index('route_run.py check'),self.out.index('route_run.py restore'))
                self.assertIn('\nroute_run.py '+' '.join(self.restore+extra)+'\n',self.out); self.assertEqual(self.out.count('route_run.py restore'),1); self.assertNotIn('restore 8080 8082',self.out)
    def test_a_call_that_does_not_end_is_unknown(self):
        self.answers=[None,('Success',0)]; self.assertEqual(self.run_tool(*self.restore),0)
        self.assertEqual(self.limits[0],('send-command',120)); self.assertTrue(all(0<t<=60 for _,t in self.limits[1:]))
        for stuck in ('send-command','get-command-invocation'):
            def hang(*a,timeout):
                if a[1]==stuck: tool.time.sleep(timeout); raise subprocess.TimeoutExpired('aws',timeout)
                return Run.aws(self,*a,timeout=timeout)
            tool.aws=hang; self.limits=[]; self.assertEqual(self.run_tool(*self.restore),4); self.assertIn('RESULT UNKNOWN',self.out)
            self.assertTrue(all(t>0 for _,t in self.limits))
        import time as real
        started=real.monotonic(); saved=subprocess.run
        def slow(args,**k): return saved([sys.executable,'-c','import time; time.sleep(20)'],**k)
        tool.subprocess=types.SimpleNamespace(run=slow,TimeoutExpired=subprocess.TimeoutExpired); self.addCleanup(setattr,tool,'subprocess',subprocess)
        with self.assertRaises(subprocess.TimeoutExpired): self.old[0]('ssm','x',timeout=1)
        self.assertLess(real.monotonic()-started,15)
    def test_earlier_image_needs_its_own_full_sha(self):
        base=('restore','8081','8083',OLD,'--run-id','r'*32,'--sha',NEW)
        for extra in ((),('--rollback-sha','3'*40),('--rollback-sha',OLD[:12]),('--rollback-sha',NEW)): self.assertIn('--rollback-sha',str(self.run_tool(*base,*extra))); self.assertEqual(self.sent,[])
        self.assertIn('--rollback-sha',str(self.run_tool(*self.restore,'--rollback-sha',NEW))); self.assertEqual(self.sent,[])
        self.assertEqual(self.run_tool(*base,'--rollback-sha',OLD),0); self.assertIn('before 22222222',self.sent[0][1]['Comment']); self.assertTrue(self.sent[0][1]['Parameters']['commands'][0].endswith(' route restore 8081 8083 '+OLD+' 1798840800 '+NEW+' '+OLD))
        self.assertEqual(self.run_tool(*self.restore,'--rollback-sha',OLD),0); self.assertTrue(self.sent[1][1]['Parameters']['commands'][0].endswith(' '+NEW+' '+OLD))
    def test_incomplete_arguments_send_nothing(self):
        for a in (('restore',),('restore','8082','8083',NEW,'--run-id','r','--sha',NEW),('restore','8081','8083',NEW[:12],'--run-id','r','--sha',NEW),('restore','8081','8083',NEW,'--sha',NEW),('restore','8081 8083',NEW,'--run-id','r','--sha',NEW),('restore','8081 8083 '+NEW,'--run-id','r','--sha',NEW),('restore','8081','8083 '+NEW,'--run-id','r','--sha',NEW),('check','8081')):
            self.assertIn('REFUSED',str(self.run_tool(*a)))
        self.assertEqual(self.sent,[])
    def test_lock_is_read_just_before_sending(self):
        def closed(a): raise SystemExit('REFUSED: shared release lock')
        tool.lock_end=closed; self.assertIn('REFUSED',str(self.run_tool(*self.restore))); self.assertEqual(self.sent,[])
    def test_damaged_script_never_runs(self):
        bash=os.environ.get('TEST_BASH','bash'); whole=tool.command(['nothing'])
        script_file=pathlib.Path(self.temp.name,'sent.sh')
        def run(text): script_file.write_bytes(text.encode()); return subprocess.run([bash,script_file.as_posix()],capture_output=True,text=True)
        body=re.search("'([A-Za-z0-9+/=]{100,})'",whole).group(1)
        self.assertEqual(run(whole).returncode,1)
        script=gzip.decompress(base64.b64decode(body)).decode(); wrong=base64.b64encode(gzip.compress(script.replace('exit 1','exit 0').encode())).decode()
        for bad in (body[:-40],body[:200],wrong,''):
            r=run(whole.replace(body,bad))
            self.assertEqual(r.returncode,1); self.assertIn('did not arrive intact',r.stderr)
    def test_lock_end_comes_from_the_shared_record(self):
        class Refused(Exception): pass
        class Unsafe(Exception): pass
        seen=[]
        gate=types.ModuleType('release_gate'); gate.Refused,gate.Unsafe=Refused,Unsafe; gate.GitHub=lambda:'hub'; gate.live_now=lambda h:0
        gate.verify=lambda h,t,r,s,n:seen.append((t,r,s,n))
        gate.Lock=lambda h:types.SimpleNamespace(require_owner=lambda *a:{'expires_at':'2027-01-02T07:00:00+09:00'})
        kst=types.ModuleType('kst_window'); kst.require=lambda m:seen.append(m)
        sys.modules.update(release_gate=gate,kst_window=kst)
        a=types.SimpleNamespace(run_id='r',sha=NEW); self.assertEqual(self.old[3](a),1798840800); self.assertEqual(seen,[15,('be','r',NEW,900)])
        def no(*a): raise Refused('x')
        gate.verify=no
        with self.assertRaises(SystemExit): self.old[3](a)
class Outside(unittest.TestCase):
    def test_first_answer_counts_and_redirects_are_not_followed(self):
        import http.server,threading
        class Site(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(302 if self.path=='/api/me' else 401)
                if self.path=='/api/me': self.send_header('Location','/login')
                self.end_headers()
            def log_message(self,*a): pass
        site=http.server.HTTPServer(('127.0.0.1',0),Site); self.addCleanup(site.server_close); self.addCleanup(site.shutdown)
        threading.Thread(target=site.serve_forever,daemon=True).start()
        kind=tool.urllib.request.Request; self.addCleanup(setattr,tool.urllib.request,'Request',kind)
        tool.urllib.request.Request=lambda url,*a,**k:kind(url.replace('https://api.boundary.invalid','http://127.0.0.1:%d'%site.server_port),*a,**k)
        self.assertEqual(tool.outside('/api/me'),302); self.assertEqual(tool.outside('/api/ops/me'),401)
if __name__=='__main__': unittest.main()
