#!/usr/bin/env python3
"""Compare the replaced daily-approval validation reads on host SQLite V7.
Excludes signature attendance rows, status/auth reads, preview messages, writes/audit and UI.
"""
import argparse,json,sqlite3,statistics,time
from datetime import date,timedelta
from pathlib import Path
from benchmark_sqlite_baseline import Q,sql,fixture,TARGET

FILE='local/DailyApprovalReadQueries.kt'
BATCH={k:sql(FILE,'internal fun '+f+'(') for k,f in (
    ('employees','readApprovalEmployees'),('eligible','readApprovalEligibleIds'),
    ('historical','readApprovalHistoricalDates'),('grant','readApprovalGrantConflictDates'))}
SINGLE_EMP=sql('local/RepositoryReadQueries.kt','internal fun getEmployeeByIdInternal(')
SINGLE_GRANT=sql('local/RepositoryReadQueries.kt','internal fun findGrantCovering(')

def replay(db,ids,start,end,today,batched):
    calls=0
    def query(q,args):
        nonlocal calls
        calls+=1
        return db.execute(q,args)
    ids=list(dict.fromkeys(ids));days=[];d=date.fromisoformat(start)
    while d.isoformat()<=end:
        days.append(d.isoformat());d+=timedelta(days=1)
    historical=[d for d in days if d<today]
    employees={};eligible=set();records={};grants={}
    if batched:
        for offset in range(0,len(ids),400):
            chunk=ids[offset:offset+400]
            def batch(key,args):return query(BATCH[key].replace('$marks',','.join('?' for _ in chunk)),args)
            employees.update((r['id'],tuple(r)) for r in batch('employees',chunk))
            eligible.update(r[0] for r in batch('eligible',chunk+[start,end]))
            if historical:records.update((r[0],r[1]) for r in batch('historical',chunk+[start,historical[-1]]))
            grants.update((r[0],r[1]) for r in batch('grant',[start,end]+chunk))
    else:
        for emp in ids:
            r=query(SINGLE_EMP,[emp]).fetchone()
            if r:employees[emp]=tuple(r)
            if any(p[1] is None and p[0]<=start and p[0]<=end for p in query(Q['periods'],[emp])):eligible.add(emp)
            for day in historical:
                if query(Q['daily'],[emp,day]).fetchone():records[emp]=day;break
            for day in days:
                if query(SINGLE_GRANT,[emp,day,day,day,day]).fetchone():grants[emp]=day;break
    return calls,(employees,eligible,records,grants)

def measure(db,n,days,repeats=7):
    start=TARGET;end=(date.fromisoformat(start)+timedelta(days=days-1)).isoformat()
    ids=[f'emp{i}' for i in range(1,n+1)]
    old,expected=replay(db,ids,start,end,start,False);new,actual=replay(db,ids,start,end,start,True);assert expected==actual
    times={False:[],True:[]}
    for _ in range(repeats):
        for mode in (False,True):
            t=time.perf_counter_ns();count,result=replay(db,ids,start,end,start,mode);times[mode].append((time.perf_counter_ns()-t)/1e6)
            assert result==expected and count==(new if mode else old)
    return dict(employees=n,days=days,old_sql_calls=old,new_sql_calls=new,old_median_ms=round(statistics.median(times[False]),3),new_median_ms=round(statistics.median(times[True]),3))

if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__);ap.add_argument('--output',type=Path);args=ap.parse_args();results=[]
    for n in (100,500):
        with sqlite3.connect(':memory:') as db:
            fixture(db,n)
            for days in (1,7,30):results.append(measure(db,n,days))
    value=json.dumps({'scope':__doc__,'sqlite':sqlite3.sqlite_version,'datasets':results},indent=2)+'\n'
    if args.output:args.output.write_text(value)
    print(value)
