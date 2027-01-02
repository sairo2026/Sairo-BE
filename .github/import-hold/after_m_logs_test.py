"""after_m_logs.py를 만든 로그로 시험한다. 사용: python -I -X utf8 after_m_logs_test.py"""
import contextlib,importlib.util,io,json,os,sys,tempfile
here=os.path.dirname(os.path.abspath(__file__)); s=importlib.util.spec_from_file_location('lg',os.path.join(here,'after_m_logs.py')); lg=importlib.util.module_from_spec(s); s.loader.exec_module(lg)
A,M=lg.A,'4b053317ba104830b46d8e101f9ad20a5d9555dc'
def line(at,level,logger,text,*body): return '\n'.join([f'2027-01-03T{at}.000+09:00 {level:>5} [trace-1] c.s.b.domain.{logger} : {text}',*body])+'\n'
IMPORT=line('01:20:00','WARN','migration.service.ImportRunService','데이터 이전 줄 처리에 실패했습니다. batchId=9 row=3 failureType=X sqlState=40001')
DONE=line('01:21:00','INFO','migration.service.ImportRunService','데이터 이전 줄을 다시 처리했습니다. batchId=9 row=3')
EXPORT=line('01:22:00','WARN','m.service.ExportGenerationService','내보내기 파일 생성에 실패했습니다. exportId=4 failureType=X sqlState=none')
JOB=line('01:23:00','WARN','billing.service.SystemJobRunService','배치 작업이 실패했습니다. job=billing-renewal key=k','java.lang.IllegalStateException: 김가나','\tat x.Y.z(Y.java:1)')
RERUN=line('01:24:00','WARN','billing.service.SystemJobRunService','재실행이 실패했습니다. key=k')
COUNT=line('01:25:00','INFO','billing.service.BillingJobService','청구 작업을 마쳤습니다. job=billing-renewal chargeSent=1 paymentMethodRequired=0 notCharged=0 failed=2')
ZERO=COUNT.replace('failed=2','failed=0')
DB=line('01:26:00','ERROR','x.GlobalExceptionHandler','DB 처리 실패. traceId=t failureType=X sqlState=23505')
PLAN=line('01:27:00','WARN','x.ProxyConnection','HikariPool-1 - Connection marked as broken because of SQLSTATE(0A000), ErrorCode(0)','org.postgresql.util.PSQLException: ERROR: cached plan must not change result type')
OTHER=line('01:28:00','WARN','mail.Sender','메일 5건')+line('01:29:00','WARN','mail.Sender','메일 6건')
DEAD='2027-01-02 16:20:00 UTC:10.0.0.1(5):sairo_member_runtime@sairo:[9]:ERROR:  duplicate key "ab" and \'cd\'\n'
OK=line('01:10:00','INFO','x.Y','시작')
def run(a=OK,m=OK,db='',mi=M,drop=None,**extra):
    with tempfile.TemporaryDirectory() as t:
        for n,c in (('a.log',a),('m.log',m),('db.log',db)): open(os.path.join(t,n),'w',encoding='utf-8',newline='\n').write(c)
        cs=[{'id':'a','name':'sairo-api-alt-1','image':A,'state':'exited','started':'2026-12-29T17:15:16.6510451Z','finished':'2027-01-02T16:30:00.1Z','file':'a.log','lines':1},
            {'id':'m','name':'sairo-api-1','image':mi,'state':'running','started':'2027-01-02T16:05:00Z','finished':'0001-01-01T00:00:00Z','file':'m.log','lines':1},
            {'id':'o','name':'sairo-api-9','image':'f'*40,'state':'exited','started':'2026-12-20T00:00:00Z','finished':'2026-12-21T00:00:00Z'}]
        for c in cs:
            if c['id']==drop: del c['file']
        json.dump({'from':'2027-01-03T01:00:00+09:00','to':'2027-01-03T02:00:00+09:00','containers':cs},open(os.path.join(t,'meta.json'),'w'))
        out=io.StringIO()
        with contextlib.redirect_stdout(out): code=lg.main(t)
        return code,out.getvalue()
cases=[('실패 없음',{},0,['합계 L1 가져오기 0','c5d3b4d8이 아닌 서버의 0A000 0']),
 ('나중에 성공한 가져오기 줄',dict(m=IMPORT+DONE),3,['L1 가져오기 01-03 01:20:00 sairo-api-1 4b053317','batchId=9 row=3','합계 L1 가져오기 1']),
 ('내보내기',dict(a=EXPORT),3,['합계 L2 내보내기 1','exportId=4']),
 ('배치 작업과 재실행',dict(a=JOB,m=RERUN),3,['합계 L3 결제·배치 2','java.lang.IllegalStateException']),
 ('정상 기록으로 남은 실패 건수',dict(m=COUNT),3,['합계 L3 결제·배치 1','failed=2']),('실패 0건인 작업',dict(m=ZERO),0,['합계 L3 결제·배치 0']),
 ('DB 처리 실패',dict(m=DB),3,['합계 L4 DB 1']),
 ('c5d3b4d8의 0A000',dict(a=PLAN),3,['합계 L4 DB 1','c5d3b4d8이 아닌 서버의 0A000 0']),('M의 0A000',dict(m=PLAN),1,['c5d3b4d8이 아닌 서버의 0A000 1']),
 ('그 밖은 묶음',dict(m=OTHER),0,['L5 그 밖 2 4b053317 WARN Sender 메일 #건']),
 ('DB 서버의 오류',dict(db=DEAD),3,['합계 D DB 서버 1','duplicate key … and …']),('시간대 밖의 DB 오류',dict(db=DEAD.replace('16:20','18:20')),0,['합계 D DB 서버 0']),
 ('읽을 수 없는 DB 오류 줄',dict(db='x]:ERROR:  y\n'),1,['읽을 수 없는 DB 오류 줄']),
 ('이미지를 모름',dict(mi='unknown'),1,['이미지를 모름']),('로그가 빠짐',dict(drop='m'),1,['이 시간대의 로그가 없음']),('꺼진 서버의 로그가 빠짐',dict(drop='a'),1,['이 시간대의 로그가 없음'])]
bad=0
for name,kw,code,say in cases:
    got,out=run(**kw); ok=got==code and all(x in out for x in say) and '김가나' not in out and '끝까지 읽음' in out; bad+=not ok; print('통과' if ok else '실패',name,got)
    if not ok: print(out)
print(len(cases),'가지 중 실패',bad); sys.exit(1 if bad else 0)
