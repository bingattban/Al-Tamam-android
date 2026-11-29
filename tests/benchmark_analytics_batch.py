#!/usr/bin/env python3
"""Compare old point reads with new production SQL and request-local historical projection.
Host replay only: no Android, authentication, or UI timing. Counts exclude 2 unchanged catalog reads.
"""
import argparse, bisect, json, sqlite3, statistics, time
from collections import defaultdict
from pathlib import Path
from datetime import date, timedelta
from benchmark_sqlite_baseline import Q, sql, fixture, MONTH_START, MONTH_END

SHIFT_TEMPLATE = sql('local/AnalyticsHistorySnapshot.kt', 'fun load(')
SHIFT_BATCH = SHIFT_TEMPLATE.replace('$employeeClause', '')
RECORD_TEMPLATE = sql('local/ReportingReadQueries.kt', 'internal fun buildAttendanceAnalytics(')
PERIOD_TEMPLATE = sql('local/ReportingReadQueries.kt', 'internal fun buildAttendanceAnalytics(', 1)
STATUS_BATCH = sql('local/AnalyticsHistorySnapshot.kt', 'fun load(', 1)

class Projection:
    def __init__(self, rows):
        self.keys, self.values = defaultdict(list), defaultdict(list)
        for row in rows:
            k, d, *v = row
            self.keys[k].append(d)
            self.values[k].append(tuple(v))
    def at(self, key, day):
        i = bisect.bisect_right(self.keys.get(key, []), day)-1
        return self.values[key][i] if i >= 0 else None

def replay(db, batched, employee=None, shift=None, start=MONTH_START, end=MONTH_END, pushdown=True):
    calls = 0
    def query(q, *args):
        nonlocal calls
        calls += 1
        return db.execute(q,args)
    filtered = batched and pushdown and employee is not None
    args = (employee,) if filtered else ()
    if batched:
        shifts = Projection(query(SHIFT_TEMPLATE.replace('$employeeClause', 'AND h.employee_id = ?' if filtered else ''),end,end,start,*args))
        statuses = Projection(query(STATUS_BATCH,end))
    def shift_at(e,d):
        r = shifts.at(e,d) if batched else query(Q['shift'],e,d).fetchone()
        return r[0] if r else None
    def status_at(s,d):
        r = statuses.at(s,d) if batched else query(Q['status'],s,d).fetchone()
        return tuple(r) if r else None
    records = []
    known = set()
    for e,d,s in query(RECORD_TEMPLATE.replace('$recordEmployeeClause', 'AND d.employee_id = ?' if filtered else ''),start,end,*args):
        known.add((e,d))
        if employee is not None and e != employee: continue
        sh = shift_at(e,d)
        if shift and shift.strip() and shift != sh: continue
        records.append((e,d,s,sh,status_at(s,d)))
    missing = []
    for e,a,b in query(PERIOD_TEMPLATE.replace('$membershipEmployeeClause', 'AND employee_id = ?' if filtered else ''),end,start,*args):
        if employee is not None and e != employee: continue
        d = max(date.fromisoformat(start),date.fromisoformat(a))
        last = min(date.fromisoformat(end),date.fromisoformat(b or end))
        while d <= last:
            ds = d.isoformat(); sh = shift_at(e,ds)
            if (not shift or not shift.strip() or shift == sh) and (e,ds) not in known:
                missing.append((e,ds,sh))
            d += timedelta(days=1)
    return calls, (records,missing)

def measure(db, repeats=5):
    old, expected = replay(db,False)
    new, actual = replay(db,True)
    assert actual == expected
    times = {False:[], True:[]}
    for _ in range(repeats):
        for mode in (False,True):
            t=time.perf_counter_ns(); count,result=replay(db,mode)
            times[mode].append((time.perf_counter_ns()-t)/1e6)
            assert result == expected and count == (new if mode else old)
    return dict(old_sql_calls=old,new_sql_calls=new,records=len(expected[0]),missing=len(expected[1]),
                old_median_ms=round(statistics.median(times[False]),3),new_median_ms=round(statistics.median(times[True]),3))

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--output',type=Path);args=parser.parse_args()
    result=[]
    for n in (100,500):
        with sqlite3.connect(':memory:') as db:
            fixture(db,n);result.append(dict(employees=n,**measure(db)))
    value=json.dumps({'scope':__doc__, 'datasets':result},ensure_ascii=False,indent=2)+'\n'
    if args.output: args.output.write_text(value)
    print(value)
