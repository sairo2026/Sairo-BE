import argparse,base64,datetime,gzip,hashlib,json,os,re,subprocess,sys,tempfile,time,urllib.error,urllib.request
IID='i-00000000000000000'
T=os.environ['TEMP']
HERE=os.path.dirname(os.path.abspath(__file__))
def aws(*a,timeout):
    r=subprocess.run(['aws',*a,'--region','ap-northeast-2','--output','json','--no-cli-pager'],capture_output=True,timeout=max(1,timeout))
    if r.returncode: raise RuntimeError('aws %s failed: %s'%(a[1],r.stderr.decode('cp949','replace')[-300:]))
    return json.loads(r.stdout.decode('utf-8','replace'))
def refuse(why): raise SystemExit('REFUSED: '+why)
def arguments():
    p=argparse.ArgumentParser(); p.add_argument('mode',choices=['check','restore']); p.add_argument('route',nargs='*')
    p.add_argument('--run-id'); p.add_argument('--sha'); p.add_argument('--rollback-sha')
    a=p.parse_args()
    if a.mode=='check':
        if a.route: refuse('check takes no route')
        return a
    if len(a.route)!=3 or not re.fullmatch('(8080|8081) (8082|8083) [0-9a-f]{40}',' '.join(a.route)): refuse('give the member port, the operator port and the full image SHA')
    if not a.run_id or not re.fullmatch('[0-9a-f]{40}',a.sha or ''): refuse('--run-id and --sha are required')
    if a.rollback_sha is not None and (not re.fullmatch('[0-9a-f]{40}',a.rollback_sha) or a.rollback_sha==a.sha): refuse('--rollback-sha must be the full SHA of the image before the released one')
    if a.route[2] not in(a.sha,a.rollback_sha): refuse('another image than --sha needs --rollback-sha with the same full SHA')
    return a
def lock_end(a):
    sys.path[:0]=[T,T+'/gate']
    import kst_window,release_gate as gate
    kst_window.require(15)
    try:
        hub=gate.GitHub(); gate.verify(hub,'be',a.run_id,a.sha,900)
        record=gate.Lock(hub).require_owner(gate.live_now(hub),a.run_id,'be',900)
        return int(datetime.datetime.fromisoformat(record['expires_at']).timestamp())
    except (gate.Refused,gate.Unsafe) as e: refuse('shared release lock: %s'%e)
def command(words):
    text=open(os.path.join(HERE,'route_fix.sh'),'rb').read().rstrip(b'\n')
    if b'\r' in text: refuse('route_fix.sh has Windows line ends')
    body=base64.b64encode(gzip.compress(text,9,mtime=0)).decode()
    return ("s=$(printf %s '"+body+"' | base64 -d | gzip -dc) && [ \"$(printf %s \"$s\" | sha256sum | cut -c1-64)\" = "+hashlib.sha256(text).hexdigest()
        +" ] && printf %s \"$s\" | bash -n || { echo '[route] refused: the script did not arrive intact' >&2; exit 1; }; exec bash -c \"$s\" route "+' '.join(words))
def send(words,comment,limit,end):
    req={'DocumentName':'AWS-RunShellScript','InstanceIds':[IID],'Comment':comment[:100],'TimeoutSeconds':60,'Parameters':{'commands':[command(words)],'executionTimeout':[str(limit)]}}
    handle,path=tempfile.mkstemp(prefix='ssm-route-',suffix='.json')
    try:
        with os.fdopen(handle,'w',encoding='ascii') as f: json.dump(req,f)
        return aws('ssm','send-command','--cli-input-json','file://'+path.replace('\\','/'),timeout=min(120,end-time.monotonic()))['Command']['CommandId']
    finally: os.unlink(path)
def wait(cid,end):
    while True:
        time.sleep(3); left=end-time.monotonic()
        if left<1: return None
        try: a=aws('ssm','get-command-invocation','--command-id',cid,'--instance-id',IID,timeout=min(60,left))
        except (RuntimeError,ValueError,subprocess.TimeoutExpired): continue
        if a['Status'] not in('Pending','InProgress','Delayed','Cancelling'): return a
class First(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*a,**k): return None
def outside(path):
    try: return urllib.request.build_opener(First).open(urllib.request.Request('https://api.boundary.invalid'+path,headers={'User-Agent':'release-check'}),timeout=10).status
    except urllib.error.HTTPError as e: return e.code
    except Exception as e: return type(e).__name__
def main():
    for stream in (sys.stdout,sys.stderr):
        if hasattr(stream,'reconfigure'): stream.reconfigure(errors='backslashreplace')
    a=arguments(); words=[a.mode]; comment='SAIRO route check'; limit=180
    if a.mode=='restore':
        words+=a.route+[str(lock_end(a)),a.sha,a.rollback_sha or 'none']; limit=3600
        comment='SAIRO route restore %s %s %s run %s release %s before %s'%(*a.route[:2],a.route[2][:8],a.run_id[:8],a.sha[:8],(a.rollback_sha or 'none')[:8])
    try: return follow(a,words,comment,limit)
    except (Exception,KeyboardInterrupt) as e: print('RESULT UNKNOWN: the command may have been sent, look at the command list and run check before anything else:',ascii(e)); return 4
def advise(a,code):
    if code==1:
        print('ACTION REQUIRED: the server refused and changed nothing, and it does not answer 401 from outside. First run: route_run.py check')
        print('Then remove the reason of the refusal printed above and repeat the same request:')
        print('route_run.py restore %s %s %s --run-id %s --sha %s%s'%(*a.route,a.run_id,a.sha,' --rollback-sha '+a.rollback_sha if a.rollback_sha else ''))
        return 2
    member,ops='8081' if a.route[0]=='8080' else '8080','8083' if a.route[1]=='8082' else '8082'
    print('ACTION REQUIRED: it does not answer 401 from outside, nothing is put back by itself. First run: route_run.py check')
    print('Then a person decides. The pair this command did not ask for is put in place with:')
    print('route_run.py restore %s %s <full image SHA that check shows for both> --run-id %s --sha %s --rollback-sha %s'%(member,ops,a.run_id,a.sha,a.rollback_sha or '<full SHA of the image before the release>'))
    return 2
def follow(a,words,comment,limit):
    end=time.monotonic()+limit+180
    cid=send(words,comment,limit,end)
    print('command',cid,flush=True)
    r=wait(cid,end)
    if r is None: print('RESULT UNKNOWN: command %s may still be running, check it before anything else'%cid); return 4
    clean=lambda s:re.sub(r'\b\d{12}\b','*',s)
    print(r['Status'],r['ResponseCode']); print(clean(r['StandardOutputContent'])[-6000:]); print(clean(r['StandardErrorContent'])[-3000:])
    done=r['Status']=='Success' and r['ResponseCode']==0
    if not done and not(r['Status']=='Failed' and r['ResponseCode'] in(1,2,3)):
        print('RESULT UNKNOWN: %s, run check before anything else'%r['Status']); return 4
    if a.mode=='restore':
        seen=[(outside('/api/me'),outside('/api/ops/me')) for _ in range(3)]
        print('from outside (member, operator):',seen)
        if any(s!=(401,401) for s in seen): return advise(a,r['ResponseCode'])
        if done: print('CONFIRMED: both answer 401 from outside')
    return r['ResponseCode']
if __name__=='__main__': sys.exit(main())
