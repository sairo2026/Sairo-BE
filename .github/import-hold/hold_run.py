import argparse,base64,datetime,gzip,hashlib,json,os,re,sys,tempfile,time,urllib.error,urllib.request
HERE=os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0,os.environ.get('HOLD_ROUTE_TOOL') or os.path.join(HERE,'..','..','0102-tools','v23'))
import route_run as route
MODES=('on','off','status','retired'); COMMENT='SAIRO import and export hold '
def arguments():
    p=argparse.ArgumentParser(); p.add_argument('mode',choices=MODES); p.add_argument('old',nargs='?')
    p.add_argument('--run-id'); p.add_argument('--sha')
    a=p.parse_args()
    if (a.mode=='retired')!=bool(a.old and re.fullmatch('[0-9a-f]{40}',a.old)): route.refuse('retired, and only retired, takes the full SHA of the old image')
    if a.mode in('on','off') and not(a.run_id and re.fullmatch('[0-9a-f]{40}',a.sha or '')): route.refuse('--run-id and --sha of the release that owns the shared lock are required')
    return a
def owned(a,minutes):
    sys.path[:0]=[route.T,route.T+'/gate']
    import kst_window,release_gate as gate
    kst_window.require(minutes)
    try:
        hub=gate.GitHub(); gate.verify(hub,'be',a.run_id,a.sha,minutes*60)
        gate.Lock(hub).require_owner(gate.live_now(hub),a.run_id,'be',minutes*60)
    except (gate.Refused,gate.Unsafe) as e: route.refuse('shared release lock: %s'%e)
def command(words):
    text=open(os.path.join(HERE,'hold.sh'),'rb').read().rstrip(b'\n')
    if b'\r' in text: route.refuse('hold.sh has Windows line ends')
    body=base64.b64encode(gzip.compress(text,9,mtime=0)).decode()
    return ("s=$(printf %s '"+body+"' | base64 -d | gzip -dc) && [ \"$(printf %s \"$s\" | sha256sum | cut -c1-64)\" = "+hashlib.sha256(text).hexdigest()
        +" ] && printf %s \"$s\" | bash -n || { echo '[hold] refused: the script did not arrive intact' >&2; exit 1; }; exec bash -c \"$s\" hold "+' '.join(words))
def send(words,limit,end):
    req={'DocumentName':'AWS-RunShellScript','InstanceIds':[route.IID],'Comment':COMMENT+words[0],'TimeoutSeconds':60,'Parameters':{'commands':[command(words)],'executionTimeout':[str(limit)]}}
    handle,path=tempfile.mkstemp(prefix='ssm-hold-',suffix='.json')
    try:
        with os.fdopen(handle,'w',encoding='ascii') as f: json.dump(req,f)
        return route.aws('ssm','send-command','--cli-input-json','file://'+path.replace('\\','/'),timeout=min(120,end-time.monotonic()))['Command']['CommandId']
    finally: os.unlink(path)
def commands():
    since=(datetime.datetime.now(datetime.timezone.utc)-datetime.timedelta(hours=24)).strftime('%Y-%m-%dT%H:%M:%SZ')
    found=route.aws('ssm','list-commands','--instance-id',route.IID,'--filters','key=InvokedAfter,value='+since,timeout=60)
    if found.get('NextToken'): raise RuntimeError('the command list is not complete')
    return {c['CommandId']:c['Status'] for c in found['Commands'] if (c.get('Comment') or '').startswith(COMMENT)}
def unfinished(found): return sorted(c for c,status in found.items() if status not in('Success','Failed','TimedOut','Cancelled'))
def earlier():
    try: found=commands()
    except Exception as e: return None,'the command list could not be read: '+ascii(e)
    left=unfinished(found)
    return found,'commands of this tool that have not finished: '+' '.join(left) if left else ''
def alone(found,why,cid):
    if why: return why
    now,why=earlier()
    if why: return why
    if cid not in now: return 'this command is not in the command list yet'
    new=sorted(set(now)-set(found)-{cid})
    return 'commands of this tool were sent meanwhile: '+' '.join(new) if new else ''
def outside(method,path):
    request=urllib.request.Request('https://api.sairo.agency'+path,data=b'' if method=='POST' else None,method=method,headers={'User-Agent':'release-check'})
    try: r=urllib.request.build_opener(route.First).open(request,timeout=10)
    except urllib.error.HTTPError as e: r=e
    except Exception as e: return type(e).__name__
    return 'held' if r.status==503 and (r.headers.get('X-Sairo-Hold') or '').startswith('hold-') else r.status
def seen_outside(on):
    good=True
    for method,path in (('POST','/api/exports'),('POST','/api/import-batches'),('GET','/api/exports/0'),('GET','/api/me'),('GET','/api/ops/me')):
        seen=[outside(method,path) for _ in range(2)]
        fits=all(s=='held' if on else s in(401,403) for s in seen) if method=='POST' else all(s==401 for s in seen)
        good=good and fits
        print('from outside',method,path,seen,'' if fits else '<- UNEXPECTED')
    return good
def main():
    for stream in (sys.stdout,sys.stderr):
        if hasattr(stream,'reconfigure'): stream.reconfigure(errors='backslashreplace')
    a=arguments(); limit=600 if a.mode in('on','off') else 180
    found,why=earlier()
    if a.mode in('on','off'):
        if why: route.refuse('nothing was sent, '+why)
        owned(a,15 if a.mode=='on' else 5)
    try: return follow(a,limit,found,why)
    except (Exception,KeyboardInterrupt) as e: print('RESULT UNKNOWN: the command may have been sent, run status before anything else:',ascii(e)); return 4
def follow(a,limit,found,why):
    end=time.monotonic()+limit+180
    cid=send([a.mode]+([a.old] if a.old else []),limit,end)
    print('command',cid,flush=True)
    r=route.wait(cid,end)
    if r is None: print('RESULT UNKNOWN: command %s may still be running, run status before anything else'%cid); return 4
    clean=lambda s:re.sub(r'\b\d{12}\b','*',s)
    print(r['Status'],r['ResponseCode']); print(clean(r['StandardOutputContent'])[-6000:]); print(clean(r['StandardErrorContent'])[-3000:])
    code=r['ResponseCode']
    if not(r['Status']=='Success' and code==0) and not(r['Status']=='Failed' and code in(1,2,3,5,10,11)): print('RESULT UNKNOWN: %s, run status before anything else'%r['Status']); return 4
    if a.mode=='retired' or not(code==0 or a.mode=='status' and code==10): return code
    on=a.mode=='on' or code==10
    why=alone(found,why,cid)
    if why: print('STATE: NOT CONFIRMED, the server reports %s but %s. Run status again'%('ON' if on else 'OFF',why)); return 11
    if not seen_outside(on):
        print('ACTION REQUIRED: the server reports %s but it does not look so from outside. Do not start the release, run status'%('ON' if on else 'OFF')); return 2
    print('STATE: ON' if on else 'STATE: OFF')
    if a.mode=='on': print('CONFIRMED ON. It stays until both servers of the old version are stopped')
    if a.mode=='off': print('CONFIRMED OFF')
    return code
if __name__=='__main__': sys.exit(main())
