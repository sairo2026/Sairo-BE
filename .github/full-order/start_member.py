import base64,gzip,hashlib,json,os,re,sys,tempfile,time
HERE=os.path.dirname(os.path.abspath(__file__))
sys.path[:0]=[HERE,os.environ.get('CHECK_ROUTE_TOOL') or os.path.join(HERE,'..','contracts','0102-tools','v23')]
import route_run as route
def command(image,mode):
    with open(os.path.join(HERE,'start_member.sh'),'rb') as f: text=f.read().rstrip(b'\n')
    if b'\r' in text: route.refuse('start_member.sh has Windows line ends')
    if mode=='check':
        text=text[:text.index(b'[ "$mode" = start ] || exit 4\n')].rstrip(b'\n')
        if any(word in text for word in (b'docker stop',b'docker start',b'LOCK TABLE',b'coproc')): route.refuse('check must not hold a command that stops or starts a server')
    body=base64.b64encode(gzip.compress(text,9,mtime=0)).decode()
    return ("s=$(printf %s '"+body+"' | base64 -d | gzip -dc) && [ \"$(printf %s \"$s\" | sha256sum | cut -c1-64)\" = "+hashlib.sha256(text).hexdigest()
        +" ] || { echo '[start] the script did not arrive intact' >&2; exit 4; }; exec bash -c \"$s\" start "+image+" "+mode)
def main(words):
    if len(words) not in (1,2) or not re.fullmatch('[0-9a-f]{40}',words[0]) or words[1:] not in ([],['check']): route.refuse('give the full SHA that is being applied, and check to only read')
    import kst_window
    kst_window.require(8)
    request={'DocumentName':'AWS-RunShellScript','InstanceIds':[route.IID],'Comment':'SAIRO start the routed member server','TimeoutSeconds':60,'Parameters':{'commands':[command(words[0],(words[1:] or ['start'])[0])],'executionTimeout':['450']}}
    handle,path=tempfile.mkstemp(prefix='ssm-start-',suffix='.json')
    try:
        with os.fdopen(handle,'w',encoding='ascii') as f: json.dump(request,f)
        end=time.monotonic()+480
        cid=route.aws('ssm','send-command','--cli-input-json','file://'+path.replace('\\','/'),timeout=60)['Command']['CommandId']
        print('command',cid,flush=True); answer=route.wait(cid,end)
    except Exception as e: print('RESULT UNKNOWN:',type(e).__name__); return 4
    finally: os.unlink(path)
    if answer is None: print('RESULT UNKNOWN: no answer yet'); return 4
    for line in (answer.get('StandardOutputContent') or '').splitlines():
        if re.fullmatch(r'\[start\] [A-Za-z0-9 :,._=-]{1,400}',line): print(line)
    code=answer.get('ResponseCode')
    if answer['Status']=='Success' and code==0: return 0
    print('NOT DONE:',answer['Status'],code); return code if answer['Status']=='Failed' and code in(1,3) else 4
if __name__=='__main__': sys.exit(main(sys.argv[1:]))
