import subprocess,json,sys,re,time,gzip,base64,hashlib,pathlib,os
REPO=str(pathlib.Path.home()/'.sairo-automation/recovery-be-1227/wt-import-staff-1229')
IID='i-0'
def aws(*a):
    r=subprocess.run(['aws',*a,'--region','ap-northeast-2','--output','json','--no-cli-pager'],capture_output=True)
    if r.returncode: raise SystemExit('aws %s failed: %s'%(a[1],r.stderr.decode('cp949','replace')[-300:]))
    return json.loads(r.stdout.decode('cp949','replace'))
def git(*a): return subprocess.run(['git','-C',REPO,*a],capture_output=True,check=True).stdout
UNKNOWN=4
UNNAMED_IMAGE='c5d3b4d84199eb1ed2e3afc37f32a50d40fecb22'
UNNAMED_SCRIPT=pathlib.Path(__file__).resolve().parent/'deploy-c5d3b4d8-setting.sh'
UNNAMED_SHA256='275261efffeeb1574c7fc2d638d38f6a4c09bb4fda954aa776cd66d7634dbff7'
UNNAMED_COMPOSE=UNNAMED_SCRIPT.with_name('deploy-c5d3b4d8-setting.compose.yml')
UNNAMED_COMPOSE_SHA256='0d7ad73eed4534bd7c517a3ac160b6938e3f1f309df56331813a4ec274e59c26'
UNNAMED_SECRETS=('sairo/be/app-secrets','sairo/db/app','sairo/db/migrator','sairo/db/member-runtime','sairo/db/operator-runtime')
UNNAMED_SECRETS_BEFORE='2026-01-01T00:00:00+09:00'
def secrets_changed_since():
    import datetime as d
    limit=d.datetime.fromisoformat(UNNAMED_SECRETS_BEFORE); late=[]
    for name in UNNAMED_SECRETS:
        seen=aws('secretsmanager','describe-secret','--secret-id',name,'--query','{changed:LastChangedDate}').get('changed')
        when=d.datetime.fromtimestamp(seen,d.timezone.utc) if isinstance(seen,(int,float)) else d.datetime.fromisoformat(seen.replace('Z','+00:00')) if seen else None
        if when is None or when.tzinfo is None or when>=limit: late.append(name)
    return late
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
unnamed='--unnamed' in sys.argv
if unnamed and (back or tag!=UNNAMED_IMAGE or main!=UNNAMED_IMAGE): raise SystemExit('REFUSED: --unnamed is only for c5d3b4d8 while it is still main')
pin=git('show',source+':deploy/db-runtime/compat-runtime-sha').decode().strip()
if back: assert tag!=main and (tag==pin or subprocess.run(['git','-C',REPO,'merge-base','--is-ancestor',tag,main]).returncode==0),'rollback image must be the pinned runtime or an earlier main commit'
images={}
for t in (tag,pin):
    d=aws('ecr','batch-get-image','--repository-name','sairo-be','--image-ids','imageTag='+t)
    images[t]=d['images'][0]['imageId']['imageDigest'] if d['images'] else None
active=[c for c in aws('ssm','list-commands','--instance-id',IID,'--max-results','30')['Commands'] if c['Status'] in('InProgress','Pending','Delayed','Cancelling')]
enc=lambda data:base64.b64encode(gzip.compress(data,9,mtime=0)).decode()
reviewed=lambda path: path.read_bytes() if path.is_file() else b''
script=reviewed(UNNAMED_SCRIPT) if unnamed else git('show',source+':deploy/deploy.sh')
compose=reviewed(UNNAMED_COMPOSE) if unnamed else git('show',source+':deploy/docker-compose.prod.yml')
if unnamed and hashlib.sha256(script).hexdigest()!=UNNAMED_SHA256: raise SystemExit('REFUSED: the script of --unnamed is not the reviewed one')
if unnamed and hashlib.sha256(compose).hexdigest()!=UNNAMED_COMPOSE_SHA256: raise SystemExit('REFUSED: the compose file of --unnamed is not the reviewed one')
assert b'\r' not in script
if unnamed:
    late=secrets_changed_since()
    if late: raise SystemExit('REFUSED: changed since the running servers started, or unread: '+', '.join(late))
    print('the five secrets are older than the running servers')
print('mode','rollback' if back else 'same image, unnamed statements' if unnamed else 'release','scripts',source[:8] if not unnamed else 'pinned '+UNNAMED_SHA256[:8]); print('main==tag',main==tag,'| candidate',images[tag],'| rollback',pin[:8],images[pin],'| active ssm',len(active))
ok=(back or main==tag) and all(images.values()) and not active
print('READY' if ok else 'NOT READY')
if not send or not ok: sys.exit(0 if not send else 1)
sys.path.insert(0,os.path.dirname(os.path.abspath(__file__))); import kst_window; kst_window.require(75)
rid=sys.argv[sys.argv.index('--run-id')+1]
gate=subprocess.run([sys.executable,'-X','utf8',r''+os.environ['TEMP']+r'/gate/release_gate.py','verify','--target','be','--run-id',rid,'--sha',main,'--need-minutes','75'])
if gate.returncode: raise SystemExit('REFUSED: shared release lock')
req={'DocumentName':'sairo-be-deploy','InstanceIds':[IID],'Comment':'SAIRO reviewed release '+tag[:8],'Parameters':{'imageTag':[tag],'deployScriptGzipBase64':[enc(script)],'composeGzipBase64':[enc(compose)]}}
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
