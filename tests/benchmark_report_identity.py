#!/usr/bin/env python3
"""Host SQLite V7 comparison of report identity/membership reads only. Excludes attendance, statuses, PDF, UI and authorization."""
import json, sqlite3, statistics, time
from benchmark_sqlite_baseline import fixture, sql, Q, MONTH_START, MONTH_END
from benchmark_monthly_page import HISTORY, PERIODS, bound
from datetime import date, timedelta
SINGLE=sql('local/RepositoryReadQueries.kt','internal fun getEmployeeByIdInternal(')
BATCH=sql('local/DailyApprovalReadQueries.kt','internal fun readApprovalEmployees(')
# Frozen removed point query from Phase 03E ReportingReadQueries.kt.
BOUNDARIES='SELECT DISTINCT effective_date FROM employee_history WHERE employee_id = ? AND effective_date > ? AND effective_date <= ? ORDER BY effective_date ASC'

def replay(db, ids, start, end, batched):
    calls=0;result=[]
    def query(q,*args):
        nonlocal calls
        calls+=1;return db.execute(q,args).fetchall()
    for offset in range(0,len(ids),400):
        chunk=ids[offset:offset+400]
        people={};hist={};periods={}
        if batched:
            people={r['id']:r for r in query(BATCH.replace('$marks',','.join('?' for _ in chunk)),*chunk)}
            existing=[i for i in chunk if i in people]
            if not existing:continue
            for r in query(bound(HISTORY,existing),*existing,end,start,start):hist.setdefault(r[0],[]).append(tuple(r)[1:])
            for r in query(bound(PERIODS,existing),*existing,end,start):periods.setdefault(r[0],[]).append(tuple(r)[1:])
        for i in chunk:
            e=people.get(i) if batched else next(iter(query(SINGLE,i)),None)
            if e is None:continue
            def snap(d):
                if batched:
                    row=next((r[1:] for r in reversed(hist.get(i,[])) if r[0]<=d),None)
                else:
                    row=next(iter(query(Q['snapshot'],i,d)),None)
                return tuple(row) if row is not None else (e['employee_code'],e['full_name'],e['rank'],e['shift_id'],e['shift_name'])
            final=snap(end);spans=[]
            for a,b in periods.get(i,[]) if batched else query(Q['periods'],i):
                a=max(start,a);b=min(end,b or end)
                if b<a:continue
                changes=sorted({r[0] for r in hist.get(i,[]) if a<r[0]<=b}) if batched else [r[0] for r in query(BOUNDARIES,i,a,b)]
                dates=[a]+changes
                for j,d in enumerate(dates):
                    finish=(date.fromisoformat(dates[j+1])-timedelta(days=1)).isoformat() if j+1<len(dates) else b
                    spans.append((d,finish,snap(d)))
            result.append((i,final,spans))
    return calls,result

def measure(db,n):
    ids=[f'emp{i}' for i in range(1,n+1)]
    old,expected=replay(db,ids,MONTH_START,MONTH_END,False);new,actual=replay(db,ids,MONTH_START,MONTH_END,True);assert expected==actual
    times={False:[],True:[]}
    for _ in range(7):
        for mode in (False,True):
            t=time.perf_counter_ns();count,result=replay(db,ids,MONTH_START,MONTH_END,mode);times[mode].append((time.perf_counter_ns()-t)/1e6)
            assert result==expected and count==(new if mode else old)
    return dict(employees=n,old_sql_calls=old,new_sql_calls=new,old_median_ms=round(statistics.median(times[False]),3),new_median_ms=round(statistics.median(times[True]),3))

if __name__=='__main__':
    results=[]
    for n in (100,500):
        with sqlite3.connect(':memory:') as db:
            fixture(db,n);results.append(measure(db,n))
    print(json.dumps(dict(scope=__doc__,sqlite=sqlite3.sqlite_version,datasets=results),indent=2))
