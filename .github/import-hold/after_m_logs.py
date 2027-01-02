"""save500_collect.py가 모은 폴더에서 실패 기록을 모두 뽑는다. 나중에 다시 처리돼 성공한 것도 나온다. 읽기만 한다.
사용: python -I -X utf8 after_m_logs.py <폴더>
L1 가져오기, L2 내보내기, L3 결제와 배치 작업, L4 DB 처리 실패, D DB 서버의 오류는 한 줄에 하나씩. L5 그 밖의 경고와 오류는 같은 것끼리 묶어 건수로.
종료 코드: 0 L1~L4와 D가 0건 / 1 c5d3b4d8이 아닌 서버의 0A000, 이미지를 모르는 서버, 빠진 로그, 읽지 못한 줄이 있음(N을 시작하지 않음) / 3 하나씩 대조할 줄이 있음
출력에 사무소 번호가 섞일 수 있으므로 저장소나 PR에 올리지 않는다."""
import datetime as d,json,os,re,sys
sys.path.insert(0,os.path.dirname(os.path.abspath(__file__)))
from save500_evidence import A,DBLINE,DB_TEXT,HEAD,events,when
K=d.timezone(d.timedelta(hours=9))
KINDS=(('L1 가져오기',re.compile(r'데이터 이전 (줄|실행|작업)|IMPORT_STUCK')),('L2 내보내기',re.compile(r'내보내기 파일')),
 ('L4 DB',re.compile(r'DB 처리 실패|DB 연결 또는 응답 장애|DB 규칙이|트랜잭션 처리 실패|예상하지 못한 오류|SQLState|sqlState=\w')),
 ('L3 결제·배치',re.compile(r'배치 작업|재실행|청구|결제|환불|구독|대사 |주문|빌링키|정상 요금|재시도|승인|카드|혜택|무료 개월|invoiceId=|severity=|BILLING_|PROMOTION_|RECON_|RECOVERY_MAIL')))
PAY=re.compile(r'billing|SystemJob|\.toss',re.I)
FAILED=re.compile(r'청구 작업을 마쳤습니다\..* failed=(?!0\b)')
def stamp(x): return d.datetime.fromisoformat(re.sub(r'(\.\d{6})\d*',r'\1',x).replace('Z','+00:00'))
def kind(head):
    for name,pattern in KINDS:
        if pattern.search(head[5]): return name
    return 'L3 결제·배치' if PAY.search(head[4]) else 'L5 그 밖'
def main(folder):
    meta=json.load(open(os.path.join(folder,'meta.json'),encoding='utf-8')); lo,hi=stamp(meta['from']),stamp(meta['to'])
    rows=[]; rest={}; stop=[]; plans={}
    for c in meta['containers']:
        name,image=c['name'],c['image']
        if not c.get('file'):
            if c['state']=='running' or c.get('finished') and stamp(c['finished'])>lo and stamp(c['started'])<hi: stop.append(f'{name} {image[:8]}: 이 시간대의 로그가 없음')
            continue
        if not re.fullmatch('[0-9a-f]{40}',image): stop.append(f"{name} {c['id']}: 이미지를 모름")
        print('읽은 로그',name,image[:8],c['state'],c.get('lines'),'줄')
        path=os.path.join(folder,c['file'])
        with open(path,encoding='utf-8') as f:
            first=next((l for l in f if l.strip()),'')
        if first and not HEAD.match(first.rstrip('\n')) and not first.startswith((' ','\t')): print('참고',name,'첫 줄이 기록의 중간이거나 시작 화면임')
        for head,body in events(path):
            plan='0A000' in head[5] or any(DB_TEXT in b for b in body) or DB_TEXT in head[5]
            if plan: plans[image]=plans.get(image,0)+1
            if head[2] not in('WARN','ERROR','FATAL') and not FAILED.search(head[5]) and not plan: continue
            cause=next((b for b in body if b.strip()),'').split(':')[0].strip()
            k='L4 DB' if plan and kind(head)=='L5 그 밖' else kind(head)
            if k=='L5 그 밖':
                key=(image[:8],head[2],head[4].rsplit('.',1)[-1],re.sub(r'\d+','#',head[5])[:110]); rest[key]=rest.get(key,0)+1
            else: rows.append((k,when(head[0],head[1]),name,image[:8],head[2],head[3][:8] or '-',head[4].rsplit('.',1)[-1],head[5][:260]+(' | '+cause[:100] if cause else '')))
    database=0
    for line in open(os.path.join(folder,'db.log'),encoding='utf-8'):
        m=DBLINE.match(line.rstrip('\n'))
        if not m:
            if DB_TEXT in line or re.search(r'\]:(ERROR|FATAL|PANIC):',line): stop.append('읽을 수 없는 DB 오류 줄')
            continue
        at=d.datetime.strptime(m.group(1),'%Y-%m-%d %H:%M:%S').replace(tzinfo=d.timezone.utc)
        if lo<=at<=hi: database+=1; rows.append(('D DB 서버',at,m.group(2),'-',m.group(5),'-','-',re.sub(r'"[^"]*"|\'[^\']*\'','…',m.group(6))[:160]))
    for r in sorted(rows,key=lambda r:(r[0],r[1])): print(r[0],r[1].astimezone(K).strftime('%m-%d %H:%M:%S'),*r[2:])
    for key,n in sorted(rest.items()): print('L5 그 밖',n,*key)
    for name in [k for k,_ in KINDS]+['D DB 서버']: print('합계',name,sum(r[0]==name for r in rows))
    print('합계 L5 그 밖',sum(rest.values()))
    for image,n in sorted(plans.items()): print('0A000이 적힌 기록',image[:8],n,'(한 건이 여러 줄일 수 있음)')
    later=sum(n for image,n in plans.items() if image!=A); print('c5d3b4d8이 아닌 서버의 0A000',later)
    if later: stop.append('c5d3b4d8이 아닌 서버에서 0A000이 남')
    for s in stop: print('막힘',s)
    print('끝까지 읽음'); return 1 if stop else 3 if rows else 0
if __name__=='__main__':
    try: sys.exit(main(sys.argv[1]))
    except (OSError,ValueError,KeyError,IndexError) as e: print('읽지 못함:',type(e).__name__,e); sys.exit(1)
