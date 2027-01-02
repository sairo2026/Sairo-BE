import base64,gzip,hashlib,json,os,re,sys,tempfile,time
HERE=os.path.dirname(os.path.abspath(__file__))
sys.path[:0]=[HERE,os.environ.get('CHECK_ROUTE_TOOL') or os.path.join(HERE,'..','contracts','0102-tools','v23')]
import route_run as route
def command(want,image):
    with open(os.path.join(HERE,'unnamed_check.sh'),'rb') as f: text=f.read().rstrip(b'\n')
    if b'\r' in text: route.refuse('unnamed_check.sh has Windows line ends')
    body=base64.b64encode(gzip.compress(text,9,mtime=0)).decode()
    return ("s=$(printf %s '"+body+"' | base64 -d | gzip -dc) && [ \"$(printf %s \"$s\" | sha256sum | cut -c1-64)\" = "+hashlib.sha256(text).hexdigest()
        +" ] || { echo '[setting] the script did not arrive intact' >&2; exit 3; }; exec bash -c \"$s\" setting "+want+' '+image)
def main(words):
    if len(words)!=2 or words[0] not in("present","again","absent","original") or not re.fullmatch('[0-9a-f]{40}',words[1]): route.refuse('give present, again, absent or original, and the full SHA of the image that should run')
    import kst_window
    kst_window.require(2)
    request={'DocumentName':'AWS-RunShellScript','InstanceIds':[route.IID],'Comment':'SAIRO read-only setting check','TimeoutSeconds':60,'Parameters':{'commands':[command(*words)],'executionTimeout':['120']}}
    handle,path=tempfile.mkstemp(prefix='ssm-setting-',suffix='.json')
    try:
        with os.fdopen(handle,'w',encoding='ascii') as f: json.dump(request,f)
        end=time.monotonic()+240
        cid=route.aws('ssm','send-command','--cli-input-json','file://'+path.replace('\\','/'),timeout=60)['Command']['CommandId']
        print('command',cid,flush=True); answer=route.wait(cid,end)
    except Exception as e: print('NOT CONFIRMED: the check could not be read:',type(e).__name__); return 3
    finally: os.unlink(path)
    if answer is None: print('NOT CONFIRMED: no answer yet'); return 3
    for line in (answer.get('StandardOutputContent') or '').splitlines():
        if re.fullmatch(r'\[setting\] [A-Za-z0-9 :,._=-]{1,400}',line): print(line)
    code=answer.get('ResponseCode')
    if answer['Status']=='Success' and code==0: return 0
    print('NOT CONFIRMED:',answer['Status'],code); return 5 if answer['Status']=='Failed' and code==5 else 3
if __name__=='__main__': sys.exit(main(sys.argv[1:]))
