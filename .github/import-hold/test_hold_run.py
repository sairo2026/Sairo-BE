import contextlib,io,os,subprocess,sys,types,unittest
HERE=os.path.dirname(os.path.abspath(__file__))
class First: pass
fake=types.ModuleType('route_run'); fake.IID='i-0'; fake.First=First
def refuse(why): raise SystemExit('REFUSED: '+why)
fake.refuse=refuse; fake.T=HERE; sys.modules['route_run']=fake
class Refused(Exception): pass
class Unsafe(Exception): pass
clock=types.ModuleType('kst_window'); gate=types.ModuleType('release_gate'); gate.Refused=Refused; gate.Unsafe=Unsafe
gate.GitHub=lambda: 'hub'; gate.live_now=lambda hub: 'now'
sys.modules['kst_window']=clock; sys.modules['release_gate']=gate
sys.path.insert(0,HERE)
import hold_run
SHA='a'*40
class Runner(unittest.TestCase):
    def go(self,*args,code=0,status=None,seen=None,locked=False,result=True,left=60,lists=None):
        sent=[]; self.sent=sent
        self.asked=[]
        def require(minutes):
            self.asked.append(('window',minutes))
            if left<=minutes: raise SystemExit('REFUSED: production change window is closed')
        def verify(hub,target,run_id,sha,seconds):
            self.asked.append((target,run_id,sha,seconds))
            if locked: raise Refused('owned by another run')
        class Lock:
            def __init__(lock,hub): pass
            def require_owner(lock,now,run_id,target,seconds): self.asked.append(('owner',run_id,target,seconds))
        clock.require=require; gate.verify=verify; gate.Lock=Lock
        lists=list(lists or ([],[('c','on','Success')]))
        def aws(*a,timeout):
            if a[1]=='list-commands':
                self.assertEqual(a[2:5],('--instance-id','i-0','--filters')); self.assertRegex(a[5],r'^key=InvokedAfter,value=\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$')
                answer=lists.pop(0)
                if isinstance(answer,Exception): raise answer
                return {'Commands':[{'CommandId':i,'Comment':('SAIRO reviewed release ' if m=='other' else hold_run.COMMENT)+m,'Status':s} for i,m,s in answer]}
            sent.append(a); return {'Command':{'CommandId':'c'}}
        fake.aws=aws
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
    def test_off_is_allowed_until_five_minutes_before_the_end_and_on_until_fifteen(self):
        self.assertEqual(self.go('off',*self.release,left=6),0)
        self.assertEqual(self.asked,[('window',5),('be','r',SHA,300),('owner','r','be',300)])
        for mode,left in (('off',5),('on',15),('on',6)):
            with self.assertRaises(SystemExit): self.go(mode,*self.release,left=left)
            self.assertEqual(self.sent,[])
        self.assertEqual(self.go('on',*self.release,left=16,seen={'POST':'held'}),0)
        self.assertEqual(self.asked,[('window',15),('be','r',SHA,900),('owner','r','be',900)])
        for mode in ('on','off'):
            with self.assertRaises(SystemExit): self.go(mode,*self.release,locked=True)
            self.assertEqual(self.sent,[])
    def test_a_state_is_confirmed_only_when_no_other_command_of_the_tool_is_open(self):
        own=('c','status','Success')
        for state in ('Pending','InProgress','Delayed','Cancelling','SomethingNew'):
            lost=('lost','on',state)
            for lists in (([lost],[lost,own]),([],[lost,own]),([lost],[('lost','on','Success'),own])):
                self.assertEqual(self.go('status',lists=lists),11); self.assertIn('NOT CONFIRMED',self.text.getvalue()); self.assertNotIn('STATE: OFF',self.text.getvalue())
            with self.assertRaises(SystemExit) as refused: self.go('off',*self.release,lists=([lost],))
            self.assertIn('lost',str(refused.exception)); self.assertEqual(self.sent,[])
            with self.assertRaises(SystemExit): self.go('on',*self.release,lists=([lost],))
            self.assertEqual(self.go('off',*self.release,lists=([],[lost,own])),11); self.assertNotIn('CONFIRMED OFF',self.text.getvalue())
        self.assertEqual(self.go('status',lists=([],[('lost','on','Success'),own])),11); self.assertIn('sent meanwhile',self.text.getvalue())
        self.assertEqual(self.go('status',code=10,seen={'POST':'held'},lists=([('x','off','InProgress')],[own])),11)
        self.assertEqual(self.go('status',lists=([],[])),11)
        for lists in ((RuntimeError('no answer'),[own]),([],RuntimeError('no answer'))):
            self.assertEqual(self.go('status',lists=lists),11); self.assertIn('could not be read',self.text.getvalue())
        with self.assertRaises(SystemExit): self.go('off',*self.release,lists=(RuntimeError('no answer'),))
        self.assertEqual(self.sent,[])
        done=[('a','on','Success'),('b','status','Failed'),('d','on','TimedOut'),('e','off','Cancelled'),('f','other','InProgress')]
        self.assertEqual(self.go('status',lists=(done,done+[own])),0); self.assertIn('STATE: OFF',self.text.getvalue())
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
        self.assertEqual(r.returncode,1); self.assertIn('this tool is for c5d3b4d8',r.stderr)
        r=subprocess.run([os.environ.get('TEST_BASH','bash'),'-c',text.replace("printf %s '","printf %s 'H4",1)],capture_output=True,text=True)
        self.assertEqual(r.returncode,1); self.assertIn('did not arrive intact',r.stderr)
if __name__=='__main__': unittest.main()
