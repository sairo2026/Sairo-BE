# 읽기 전용. 사용: python -I -X utf8 live-payment-env.py <떠 있어야 하는 서버의 전체 SHA>
# 그 SHA의 회원 서버 1대와 운영 서버 1대만 떠 있고, 모든 값이 적혀 있고 기준과 같을 때만 종료 0.
# 설정 적용이 코드 3으로 끝나 다시 보내기 전에는 끝에 resend를 더한다. 역할마다 1대나 2대를 허용하고 떠 있는 모든 서버의 값을 본다.
import sys as _s,re as _r
RESEND=_s.argv[2:]==['resend']
if (len(_s.argv)!=2 and not RESEND) or not _r.fullmatch('[0-9a-f]{40}',_s.argv[1]): raise SystemExit('전체 SHA를 하나 적는다')
import json,subprocess,time,re
IID='i-0'
def aws(*a):
    r=subprocess.run(['aws',*a,'--region','ap-northeast-2','--output','json','--no-cli-pager'],capture_output=True)
    if r.returncode: raise SystemExit('aws %s failed: %s'%(a[1],r.stderr.decode('cp949','replace')[-300:]))
    return json.loads(r.stdout.decode('utf-8','replace'))
script=r'''for c in $(docker ps --format '{{.Names}}' | grep '^sairo-api' | sort); do echo "== $c $(docker inspect -f '{{.Config.Image}}' $c | sed 's/.*://' | cut -c1-12)"; docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $c | grep -iE '^SAIRO_[A-Z0-9_]*(PUBLIC_LIVE_BILLING_ENABLED|CHARGING_STARTED|OFFICE_IDS|SUPPORT_PAYMENT[A-Z_]*)=(true|false|[0-9, ]*)$' | sort; echo "OTHER_ENV=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $c | grep -E '^(SPRING_APPLICATION_JSON|JAVA_TOOL_OPTIONS|JAVA_OPTS|JDK_JAVA_OPTIONS|SPRING_CONFIG_[A-Z_]*)=' | grep -ciE 'sairo|billing|support-payment|config')"; docker inspect -f '{{range .Args}}{{println .}}{{end}}{{range .Config.Cmd}}{{println .}}{{end}}' $c | grep -ciE 'support-payment|live-billing' | sed 's/^/ARGS=/'; done'''
cid=aws('ssm','send-command','--instance-ids',IID,'--document-name','AWS-RunShellScript','--comment','SAIRO read-only host check','--parameters',json.dumps({'commands':[script]}))['Command']['CommandId']
for _ in range(20):
    time.sleep(2)
    a=aws('ssm','get-command-invocation','--command-id',cid,'--instance-id',IID)
    if a['Status'] not in('Pending','InProgress','Delayed'): break
print(a['Status']); print(re.sub(r'\b\d{12}\b','*',a['StandardOutputContent'])); print(re.sub(r'\b\d{12}\b','*',a['StandardErrorContent'])[-500:])


bad=[]
if a['Status']!='Success': bad.append('명령이 성공하지 않음 '+a['Status'])
need={'SAIRO_BILLING_PUBLIC_LIVE_BILLING_ENABLED':'false','SAIRO_BILLING_LIVE_BILLING_TEST_OFFICE_IDS':'4','SAIRO_BILLING_LAUNCH_PAID_PROMOTION_TEST_OFFICE_IDS':'4','OTHER_ENV':'0','ARGS':'0'}
seen=[]
for b in a['StandardOutputContent'].split('== ')[1:]:
    lines=b.split('\n'); n=lines[0].split(); v=dict(l.split('=',1) for l in lines[1:] if '=' in l); name=n[0]
    seen.append('ops' if '-ops' in name else 'member')
    if len(n)!=2 or n[1]!=_s.argv[1][:12]: bad.append(name+' 이미지가 예상과 다름')
    for k,w in need.items():
        if k not in v: bad.append(name+' '+k+' 값이 없음')
        elif v[k].replace(' ','')!=w: bad.append(name+' '+k+' 값이 다름')
    bad+=[name+' '+k+' 켜짐' for k,x in v.items() if 'SUPPORT_PAYMENT' in k and x!='false']
if (sorted(set(seen))!=['member','ops'] or max(seen.count(r) for r in set(seen))>2) if RESEND else sorted(seen)!=['member','ops']: bad.append('떠 있는 서버의 수가 예상과 다름: '+str(sorted(seen)))
print('결과:', '기준과 같음' if not bad else '다름 '+'; '.join(bad)); raise SystemExit(1 if bad else 0)