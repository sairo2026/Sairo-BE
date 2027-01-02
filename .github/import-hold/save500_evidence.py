"""c5d3b4d8에서 난 0A000을 하나씩 가려 예외에 드는지 본다. 읽기만 한다.
사용: python -I -X utf8 save500_evidence.py <save500_collect.py가 만든 폴더>
종료 코드: 0 모두 예외 안이고 DB 기록과 하나씩 맞음 / 1 예외 밖, 애매함, 빠진 기록이 있음(N을 시작하지 않음) / 3 예외 쪽은 맞지만 다른 DB 오류가 있어 사람이 읽어야 함
한 건이 예외에 들려면 모두 맞아야 한다.
 - 그 로그를 쓴 컨테이너의 이미지가 c5d3b4d8
 - HikariCP ProxyConnection의 WARN, SQLSTATE(0A000), 첫 예외 줄이 아래 문구와 똑같음
 - 호출 기록에 자동 번호 표에 새 행을 넣는 Hibernate 코드가 있음
 - 가장 안쪽의 우리 코드가 아래 목록의 그 파일 그 줄(c5d3b4d8 기준). 다른 우리 코드가 더 안쪽에 있으면 예외 밖
 - 가져오기 코드를 거치지 않음. 가져오기와 내보내기는 막아 두므로 거기서 나면 예상 밖
 - 같은 DB 계정으로 2초 안에 난 DB 오류 한 줄과 짝이 맞음"""
import datetime as d,json,os,re,sys
A='c5d3b4d84199eb1ed2e3afc37f32a50d40fecb22'
TEXT='org.postgresql.util.PSQLException: ERROR: cached plan must not change result type'
DB_TEXT='cached plan must not change result type'
LINES={
 'auth.service.EmailSignupService:107':'app_user','auth.service.KakaoLoginService:77':'app_user',
 'billing.service.InvoiceIssuer:119':'billing_invoice',
 'customer.service.CustomerConsultationService:106':'customer_consultation',
 'customer.service.CustomerConsultationService:164':'customer_consultation_revision',
 'customer.service.CustomerMergeService:149':'customer_consultation_revision',
 'customer.service.DemandConditionService:88':'customer_demand_condition',
 'ops.service.OperatorRegistrationReviewService:209':'office',
 'office.service.InternalTestOfficeApplicationService:198':'office',
 'property.service.PropertyCommandService:122':'property'}
HEAD=re.compile(r'^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3})(Z|[+-]\d\d:\d\d)\s+([A-Z]+) \[([^\]]*)\] (\S+) : (.*)$')
FRAME=re.compile(r'^\s+at (?:[\w.@-]+/)*com\.sairo\.be\.([\w.$]+)\.[\w$<>]+\((?:([\w$]+)\.java:(\d+)|[^)]*)\)')
DBLINE=re.compile(r'^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) UTC:[^:]*:([^@:]*)@([^:]*):\[(\d+)\]:(ERROR|FATAL|PANIC):\s+(.*)$')
def events(path):
    cur=None
    with open(path,encoding='utf-8',errors='strict') as f:
        for raw in f:
            line=raw.rstrip('\n'); m=HEAD.match(line)
            if m:
                if cur: yield cur
                cur=(m.groups(),[])
            elif cur: cur[1].append(line)
    if cur: yield cur
def when(a,z): return d.datetime.fromisoformat(a+('+00:00' if z=='Z' else z)).astimezone(d.timezone.utc)
def judge(head,body):
    at,zone,level,trace,logger,text=head; why=[]
    if level!='WARN' or not logger.endswith('hikari.pool.ProxyConnection'): why.append('연결 풀의 경고가 아님')
    first=next((b for b in body if b.strip()),'')
    if first!=TEXT: why.append('문구가 다름')
    frames=[]
    for b in body:
        if b.startswith('Caused by:'): break
        m=FRAME.match(b)
        if m and '$$' not in m.group(1): frames.append((m.group(1).replace('domain.','',1) if m.group(1).startswith('domain.') else m.group(1),m.group(2),m.group(3)))
    table=None
    if not frames: why.append('우리 코드가 호출 기록에 없음')
    else:
        name,file,number=frames[0]; table=LINES.get(f'{name}:{number}')
        if not table or name.rsplit('.',1)[-1]!=file: table=None; why.append(f'목록에 없는 줄 {name}:{number}')
        if any(n.startswith('migration.') for n,_,_ in frames): why.append('막아 둔 가져오기나 내보내기에서 남')
    if not any(b.lstrip().startswith('at org.hibernate.id.insert.') for b in body): why.append('자동 번호 표에 새 행을 넣는 저장이 아님')
    return table,why
def main(folder):
    meta=json.load(open(os.path.join(folder,'meta.json'),encoding='utf-8')); bad=[]
    lo,hi=[d.datetime.fromisoformat(meta[k]) for k in('from','to')]; kinds={c['id']:c for c in meta['containers']}
    olds=[c for c in kinds.values() if c['image']==A]
    if sorted('ops' in c['name'] for c in olds)!=[False,True]: bad.append('c5d3b4d8 컨테이너가 회원 1개와 운영 1개가 아님')
    for c in olds:
        if not c.get('lines'): bad.append(f"{c['name']} {c['id']}의 로그가 이 시간대에 없음")
    seen=[]
    for c in kinds.values():
        if not c.get('file'): continue
        plain=mentions=0
        for head,body in events(os.path.join(folder,c['file'])):
            if re.search(r'SQLState: 0A000',head[5]): plain+=1
            if '0A000' not in head[5] or 'SQLState: 0A000' in head[5]: continue
            if 'sqlState=0A000' in head[5]: mentions+=1; continue
            table,why=judge(head,body)
            if c['image']!=A: why.append('c5d3b4d8이 아닌 서버에서 남')
            seen.append({'at':when(head[0],head[1]),'role':'sairo_operator_runtime' if 'ops' in c['name'] else 'sairo_member_runtime','name':c['name'],'table':table,'why':why})
        mine=sum(1 for s in seen if s['name']==c['name'])
        if plain>mine or mentions>mine: bad.append(f"{c['name']}: 연결 풀의 경고보다 다른 0A000 기록이 많음({max(plain,mentions)} > {mine})")
    db=[]; other=[]
    for line in open(os.path.join(folder,'db.log'),encoding='utf-8',errors='strict'):
        m=DBLINE.match(line.rstrip('\n'))
        if not m: 
            if DB_TEXT in line: bad.append('읽을 수 없는 DB 기록에 이 문구가 있음')
            continue
        at=d.datetime.strptime(m.group(1),'%Y-%m-%d %H:%M:%S').replace(tzinfo=d.timezone.utc)
        if not lo<=at<=hi: continue
        (db if m.group(5)=='ERROR' and m.group(6)==DB_TEXT else other).append({'at':at,'role':m.group(2),'used':False,'text':m.group(6)})
    for s in sorted(seen,key=lambda s:s['at']):
        fit=[x for x in db if not x['used'] and x['role']==s['role'] and abs((x['at']-s['at']).total_seconds())<=2]
        if fit: min(fit,key=lambda x:abs((x['at']-s['at']).total_seconds()))['used']=True
        else: s['why'].append('짝이 되는 DB 기록이 없음')
        print('예외 안' if not s['why'] else '예외 밖',s['at'].astimezone(d.timezone(d.timedelta(hours=9))).strftime('%H:%M:%S'),s['name'],s['table'] or '-','; '.join(s['why']))
    left=[x for x in db if not x['used']]
    for x in left: print('예외 밖',x['at'].isoformat(),x['role'],'서버 로그에 없는 DB 오류')
    for b in bad: print('막힘',b)
    counts={}
    for x in other: k=(x['role'],re.sub(r'"[^"]*"','"…"',x['text'])[:70]); counts[k]=counts.get(k,0)+1
    for (r,t),n in sorted(counts.items()): print('다른 DB 오류',n,r,t)
    outside=sum(1 for s in seen if s['why'])+len(left)
    print(f'서버 로그 {len(seen)}건, DB {len(db)}건, 예외 밖 {outside}건, 막힘 {len(bad)}건, 다른 DB 오류 {len(other)}건')
    return 1 if outside or bad else 3 if other else 0
if __name__=='__main__':
    try: sys.exit(main(sys.argv[1]))
    except (OSError,ValueError,KeyError,IndexError) as e: print('읽지 못함:',type(e).__name__,e); sys.exit(1)
