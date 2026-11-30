#!/usr/bin/env python3
"""Host replay of exact home roster SQL, excluding status catalogs, auth, rollover and UI."""
import argparse, json, sqlite3, statistics, time
from datetime import date, timedelta
from pathlib import Path
from benchmark_sqlite_baseline import Q, sql, fixture, TARGET

MEMBERS = sql('local/HomeReadQueries.kt','internal fun readHomeRows(')
RECORDS = sql('local/HomeReadQueries.kt','internal fun readHomeRows(',1)

def replay(db, batched, day=TARGET):
    calls=0
    def query(q,*args):
        nonlocal calls
        calls+=1
        return db.execute(q,args)
    if batched:
        employees=list(query(MEMBERS,day,day))
        rows={r['employee_id']:r for r in query(RECORDS,day)}
        result=[]
        for e in employees:
            r=rows.get(e['id'])
            result.append((tuple(e),tuple(r)[:-1] if r else None,r['streak_start'] if r else None))
    else:
        result=[]
        for e in query(Q['active']):
            if not query(Q['member'],e['id'],day,day).fetchone(): continue
            r=query(Q['daily'],e['id'],day).fetchone(); start=None
            if r:
                p=next(p for p in query(Q['periods'],e['id']) if p[0]<=day and (p[1] is None or p[1]>=day))
                expected=date.fromisoformat(day)
                for d,s in query(Q['streak'],e['id'],day,p[0]):
                    if d!=expected.isoformat() or s!=r['status_id']: break
                    start=d; expected-=timedelta(days=1)
            result.append((tuple(e),tuple(r) if r else None,start))
    return calls,result

def measure(db,repeats=7):
    old,expected=replay(db,False);new,actual=replay(db,True);assert expected==actual
    times={False:[],True:[]}
    for _ in range(repeats):
        for mode in (False,True):
            t=time.perf_counter_ns();count,result=replay(db,mode);times[mode].append((time.perf_counter_ns()-t)/1e6)
            assert result==expected and count==(new if mode else old)
    return dict(old_sql_calls=old,new_sql_calls=new,employees_returned=len(expected),old_median_ms=round(statistics.median(times[False]),3),new_median_ms=round(statistics.median(times[True]),3),plans=[r[3] for r in db.execute('EXPLAIN QUERY PLAN '+RECORDS,(TARGET,))])

if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__);ap.add_argument('--output',type=Path);args=ap.parse_args()
    results=[]
    for n in (100,500):
        with sqlite3.connect(':memory:') as db:
            fixture(db,n);results.append(dict(employees=n,**measure(db)))
    value=json.dumps({'scope':__doc__,'datasets':results},indent=2,ensure_ascii=False)+'\n'
    if args.output:args.output.write_text(value)
    print(value)
