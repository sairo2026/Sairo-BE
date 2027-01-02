import subprocess,json,sys,re,time,gzip,base64,pathlib,os
REPO=str(pathlib.Path.home()/'.sairo-automation/recovery-be-1227/wt-import-staff-1229')
IID='i-0'
def aws(*a):
    r=subprocess.run(['aws',*a,'--region','ap-northeast-2','--output','json','--no-cli-pager'],capture_output=True)
    if r.returncode: raise SystemExit('aws %s failed: %s'%(a[1],r.stderr.decode('cp949','replace')[-300:]))
    return json.loads(r.stdout.decode('cp949','replace'))
def git(*a): return subprocess.run(['git','-C',REPO,*a],capture_output=True,check=True).stdout
UNKNOWN=4
def unknown(why): print('RESULT UNKNOWN: '+why+'. Look at the SSM command list and run the route check before anything else',flush=True); sys.exit(UNKNOWN)
def outcome(a):
    status,code=a.get('Status'),a.get('ResponseCode')
    if status=='Success' and code==0: return 0
    if status=='Failed' and isinstance(code,int) and 0<code<256 and code!=UNKNOWN: return code
    return None
tag=sys.argv[1]; send='--send' in sys.argv
git('fetch','--quiet','origin','main')
assert re.fullmatch('[0-9a-f]{40}',tag)
main=git('ls-remote','origin','refs/heads/main').split()[0].decode()
back='--rollback' in sys.argv
source=main if back else tag
pin=git('show',source+':deploy/db-runtime/compat-runtime-sha').decode().strip()
if back: assert tag!=main and (tag==pin or subprocess.run(['git','-C',REPO,'merge-base','--is-ancestor',tag,main]).returncode==0),'rollback image must be the pinned runtime or an earlier main commit'
images={}
for t in (tag,pin):
    d=aws('ecr','batch-get-image','--repository-name','sairo-be','--image-ids','imageTag='+t)
    images[t]=d['images'][0]['imageId']['imageDigest'] if d['images'] else None
active=[c for c in aws('ssm','list-commands','--instance-id',IID,'--max-results','30')['Commands'] if c['Status'] in('InProgress','Pending','Delayed','Cancelling')]
enc=lambda p:base64.b64encode(gzip.compress(git('show',source+':'+p),9,mtime=0)).decode()
script=git('show',source+':deploy/deploy.sh'); assert b'\r' not in script
print('mode','rollback' if back else 'release','scripts',source[:8]); print('main==tag',main==tag,'| candidate',images[tag],'| rollback',pin[:8],images[pin],'| active ssm',len(active))
ok=(back or main==tag) and all(images.values()) and not active
print('READY' if ok else 'NOT READY')
if not send or not ok: sys.exit(0 if not send else 1)
sys.path.insert(0,os.path.dirname(os.path.abspath(__file__))); import kst_window; kst_window.require(75)
rid=sys.argv[sys.argv.index('--run-id')+1]
gate=subprocess.run([sys.executable,'-X','utf8',r''+os.environ['TEMP']+r'/gate/release_gate.py','verify','--target','be','--run-id',rid,'--sha',main,'--need-minutes','75'])
if gate.returncode: raise SystemExit('REFUSED: shared release lock')
req={'DocumentName':'sairo-be-deploy','InstanceIds':[IID],'Comment':'SAIRO reviewed release '+tag[:8],'Parameters':{'imageTag':[tag],'deployScriptGzipBase64':[enc('deploy/deploy.sh')],'composeGzipBase64':[enc('deploy/docker-compose.prod.yml')]}}
f=pathlib.Path(os.environ['TEMP'])/'ssm-send.json'; f.write_text(json.dumps(req),encoding='ascii')
print('request bytes',f.stat().st_size,flush=True)
try: cid=aws('ssm','send-command','--cli-input-json','file://'+f.as_posix())['Command']['CommandId']
except (SystemExit,Exception,KeyboardInterrupt) as e: unknown('the command may have been sent, '+ascii(e)[:300])
print('command',cid,flush=True)
a=None; misses=0
try:
    for _ in range(2200):
        time.sleep(5)
        try: a=aws('ssm','get-command-invocation','--command-id',cid,'--instance-id',IID); misses=0
        except (SystemExit,ValueError) as e:
            misses+=1
            if misses%12==1: print('status unavailable',misses,str(e)[:160],flush=True)
            if misses>=120: unknown('command %s may still be running'%cid)
            continue
        if a['Status'] not in('Pending','InProgress','Delayed','Cancelling'): break
    else: unknown('command %s is still running'%cid)
except (Exception,KeyboardInterrupt) as e: unknown('command %s may still be running, %s'%(cid,ascii(e)[:200]))
for stream in (sys.stdout,sys.stderr):
    if hasattr(stream,'reconfigure'): stream.reconfigure(errors='backslashreplace')
print(a['Status'],'ResponseCode',a.get('ResponseCode'))
clean=lambda s:re.sub(r'(?i)(password|secret|token)\S*','*',re.sub(r'\b\d{12}\b','*',s or ''))
print(clean(a.get('StandardOutputContent'))[-5000:]); print(clean(a.get('StandardErrorContent'))[-2500:])
code=outcome(a)
if code is None: unknown('command %s ended as %s with ResponseCode %s'%(cid,a['Status'],a.get('ResponseCode')))
print('RESULT: APPLIED' if code==0 else 'RESULT: FAILED, the server ended with code %d. Run the route check before anything else'%code)
sys.exit(code)
