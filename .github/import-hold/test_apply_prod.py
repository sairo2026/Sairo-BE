import contextlib,io,json,os,runpy,subprocess,sys,tempfile,time,types,unittest
TOOL=os.environ.get('APPLY_TOOL') or os.path.join(os.path.dirname(os.path.abspath(__file__)),'apply_prod.py')
SHA,PIN='a'*40,'b'*40
def answer(code,text=b'',error=b''): return subprocess.CompletedProcess([],code,text,error)
class Apply(unittest.TestCase):
    def go(self,*polls,send=None,gate=0,active=()):
        self.sent=[]; polls=list(polls); text=io.StringIO()
        def run(args,**_):
            if args[0]=='git':
                last=args[-1]
                return answer(0,(SHA+'\trefs/heads/main').encode() if 'ls-remote' in args else PIN.encode() if last.endswith('compat-runtime-sha') else b'x\n')
            if args[0]!='aws': return answer(gate)
            if args[2]=='batch-get-image': return answer(0,json.dumps({'images':[{'imageId':{'imageDigest':'sha256:1'}}]}).encode())
            if args[2]=='list-commands': return answer(0,json.dumps({'Commands':[{'Status':s} for s in active]}).encode())
            if args[2]=='send-command':
                self.sent.append(args)
                if isinstance(send,BaseException): raise send
                return send or answer(0,b'{"Command":{"CommandId":"cid"}}')
            a=polls.pop(0) if len(polls)>1 else polls[0]
            if isinstance(a,BaseException): raise a
            return answer(255,b'',b'no answer') if a is None else answer(0,json.dumps({'Status':a[0],'ResponseCode':a[1],'StandardOutputContent':'out','StandardErrorContent':'err'}).encode())
        kst=types.ModuleType('kst_window'); kst.require=lambda minutes: None
        old=(subprocess.run,time.sleep,sys.argv,os.environ.get('TEMP'),sys.modules.get('kst_window'))
        with tempfile.TemporaryDirectory() as folder:
            subprocess.run,time.sleep,sys.argv,os.environ['TEMP'],sys.modules['kst_window']=run,lambda s: None,['apply_prod.py',SHA,'--send','--run-id','r'],folder,kst
            try:
                with contextlib.redirect_stdout(text):
                    try: runpy.run_path(TOOL,run_name='__main__'); code=0
                    except SystemExit as e: code=e.code if isinstance(e.code,int) else 0 if e.code is None else 1
            finally:
                subprocess.run,time.sleep,sys.argv=old[:3]; sys.modules.pop('kst_window')
                if old[3] is None: os.environ.pop('TEMP')
                else: os.environ['TEMP']=old[3]
        self.text=text.getvalue(); return code
    def test_success_needs_status_and_code(self):
        self.assertEqual(self.go(('Pending',-1),('InProgress',-1),None,('Success',0)),0); self.assertIn('RESULT: APPLIED',self.text)
        for odd in (('Success',1),('Success',-1),('Success',None),('Failed',0),('Failed',-1),('Failed',4),('Failed',None)):
            self.assertEqual(self.go(odd),4,odd); self.assertIn('RESULT UNKNOWN',self.text); self.assertNotIn('APPLIED',self.text)
    def test_the_code_of_the_server_is_kept(self):
        for code in (1,2,3,126,127,137,255):
            self.assertEqual(self.go(('InProgress',-1),('Failed',code)),code); self.assertIn('ended with code %d'%code,self.text)
    def test_an_unknown_end_has_its_own_code(self):
        for status in ('TimedOut','Cancelled','DeliveryTimedOut','ExecutionTimedOut','Undeliverable','Terminated'): self.assertEqual(self.go((status,-1)),4,status)
        for polls in ((None,),(('InProgress',-1),),(KeyboardInterrupt(),),(OSError('x'),)):
            self.assertEqual(self.go(*polls),4); self.assertIn('command cid',self.text)
        for send in (answer(255,b'',b'timeout'),answer(0,b'not json'),answer(0,b'{}'),KeyboardInterrupt(),OSError('x')):
            self.assertEqual(self.go(('Success',0),send=send),4); self.assertEqual(len(self.sent),1); self.assertIn('may have been sent',self.text)
    def test_a_refusal_before_sending_has_no_result_line(self):
        for change in ({'gate':1},{'active':('InProgress',)}):
            self.assertEqual(self.go(('Success',0),**change),1); self.assertEqual(self.sent,[]); self.assertNotIn('RESULT',self.text)
if __name__=='__main__': unittest.main(verbosity=2)
