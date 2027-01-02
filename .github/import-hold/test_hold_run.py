import contextlib,io,os,subprocess,sys,types,unittest
HERE=os.path.dirname(os.path.abspath(__file__))
class First: pass
fake=types.ModuleType('route_run'); fake.IID='i-0'; fake.First=First
def refuse(why): raise SystemExit('REFUSED: '+why)
fake.refuse=refuse; sys.modules['route_run']=fake
sys.path.insert(0,HERE)
import hold_run
SHA='a'*40
class Runner(unittest.TestCase):
    def go(self,*args,code=0,status=None,seen=None,locked=False,result=True):
        sent=[]; self.sent=sent
        def lock_end(a):
            if locked: refuse('shared release lock')
        fake.lock_end=lock_end
        fake.aws=lambda *a,timeout: sent.append(a) or {'Command':{'CommandId':'c'}}
        fake.wait=lambda cid,end: result and {'Status':status or ('Success' if code==0 else 'Failed'),'ResponseCode':code,'StandardOutputContent':'out','StandardErrorContent':''} or None
        hold_run.outside=lambda method,path: (seen or {}).get(method,401)
        sys.argv=['hold_run.py',*args]; self.text=io.StringIO()
        with contextlib.redirect_stdout(self.text): return hold_run.main()
    release=('--run-id','r','--sha',SHA)
    def test_on(self):
        self.assertEqual(self.go('on',*self.release,seen={'POST':'held'}),0); self.assertIn('CONFIRMED ON',self.text.getvalue())
        self.assertEqual(self.go('on',*self.release,seen={'POST':401}),2); self.assertIn('Do not start the release',self.text.getvalue())
        self.assertEqual(self.go('on',*self.release,seen={'POST':'held','GET':502}),2)
        self.assertEqual(self.go('on',*self.release,code=3),3); self.assertNotIn('CONFIRMED',self.text.getvalue())
    def test_off_and_status(self):
        self.assertEqual(self.go('off',*self.release),0); self.assertIn('CONFIRMED OFF',self.text.getvalue())
        self.assertEqual(self.go('off',*self.release,seen={'POST':'held'}),2)
        self.assertEqual(self.go('status',code=10,seen={'POST':'held'}),10)
        self.assertEqual(self.go('status',code=10),2)
        self.assertEqual(self.go('status',code=11),11)
        self.assertEqual(self.go('status'),0)
        self.assertEqual(self.go('retired',SHA,code=5),5)
    def test_unknown(self):
        self.assertEqual(self.go('on',*self.release,result=False),4)
        self.assertEqual(self.go('on',*self.release,code=-1,status='TimedOut'),4)
    def test_nothing_is_sent_when_refused(self):
        for args,locked in ((('on',),False),(('off','--run-id','r'),False),(('retired',),False),(('retired','abc'),False),(('on',SHA,*self.release),False),(('on',*self.release),True)):
            with self.assertRaises(SystemExit): self.go(*args,locked=locked)
            self.assertEqual(self.sent,[])
    def test_the_script_arrives_intact(self):
        text=hold_run.command(['retired','abc'])
        r=subprocess.run([os.environ.get('TEST_BASH','bash'),'-c',text],capture_output=True,text=True)
        self.assertEqual(r.returncode,1); self.assertIn('give the full SHA',r.stderr)
        r=subprocess.run([os.environ.get('TEST_BASH','bash'),'-c',text.replace("printf %s '","printf %s 'H4",1)],capture_output=True,text=True)
        self.assertEqual(r.returncode,1); self.assertIn('did not arrive intact',r.stderr)
if __name__=='__main__': unittest.main()
