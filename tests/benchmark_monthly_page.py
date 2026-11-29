#!/usr/bin/env python3
"""Replay exact monthly SQL, compare old full read vs page read (host, not Android UI)."""
import json, sqlite3, statistics, time
from benchmark_sqlite_baseline import Q, sql, fixture, MONTH_START, MONTH_END
HISTORY = sql('local/MonthlyIdentityHistory.kt', 'fun load(')
PERIODS = sql('local/MonthlyIdentityHistory.kt', 'fun load(', 1)
PAGE = sql('local/AttendanceReadQueries.kt', 'internal fun loadMonthlyAttendancePage(')

def bound(q, ids):
    return q.replace('$placeholders', ','.join('?' for _ in ids))

def replay(db, paged, requested=0):
    calls = 0
    def query(q, *args):
        nonlocal calls
        calls += 1
        return db.execute(q, args).fetchall()
    people = query(Q['monthly_employees'], MONTH_END, MONTH_START)
    ids = [e['id'] for e in people]
    versions, periods, identity = {}, {}, {}
    if paged:
        for offset in range(0, len(ids), 400):
            chunk = ids[offset:offset+400]
            for r in query(bound(HISTORY, chunk), *chunk, MONTH_END, MONTH_START, MONTH_START):
                versions.setdefault(r[0], []).append(tuple(r)[1:])
            for r in query(bound(PERIODS, chunk), *chunk, MONTH_END, MONTH_START):
                periods.setdefault(r[0], []).append(tuple(r)[1:])
        for e in people:
            v = versions.get(e['id'], [])
            identity[e['id']] = tuple(v[-1][1:]) if v else None
    else:
        for e in people:
            id = e['id']
            versions[id] = [tuple(r) for r in query(Q['monthly_history'], id, MONTH_END)]
            periods[id] = [tuple(r) for r in query(Q['periods'], id) if r[0] <= MONTH_END and (r[1] is None or r[1] >= MONTH_START)]
            snap = query(Q['snapshot'], id, MONTH_END)
            identity[id] = tuple(snap[0]) if snap else None
    # Fixture has full membership; historical sorting matches repository for numeric codes.
    def key(e):
        v=identity[e['id']]; code=v[0] if v else e['employee_code']
        return (int(code) if code.lstrip('-').isdigit() else 0, code, e['id'])
    ordered = [e['id'] for e in sorted(people,key=key)]
    selected = ordered[requested*50:requested*50+50]
    records = query(bound(PAGE, selected), *selected, MONTH_START, MONTH_END) if paged and selected else ([] if paged else query(Q['monthly_records'], MONTH_START, MONTH_END))
    seen = {(r['status_id'], r['attendance_date']) for r in records}
    definitions = {k: [tuple(r) for r in query(Q['status'], *k)] for k in sorted(seen)}
    chosen = set(selected)
    result = dict(ids=selected, identities={i:identity[i] for i in selected}, periods={i:periods.get(i,[]) for i in selected}, records=sorted(tuple(r) for r in records if r['employee_id'] in chosen), definitions={k:definitions[k] for k in {(r['status_id'],r['attendance_date']) for r in records if r['employee_id'] in chosen}})
    return calls,len(records),result

def measure(db, repeats=5):
    old, full, expected=replay(db,False)
    new, page, actual=replay(db,True)
    assert expected==actual
    times={False:[],True:[]}
    for _ in range(repeats):
        for mode in (False,True):
            t=time.perf_counter_ns();calls,rows,result=replay(db,mode);times[mode].append((time.perf_counter_ns()-t)/1e6)
            assert result==expected
    return dict(old_sql_calls=old,new_sql_calls=new,old_attendance_rows=full,new_attendance_rows=page,old_median_ms=round(statistics.median(times[False]),3),new_median_ms=round(statistics.median(times[True]),3))

if __name__=='__main__':
    result=[]
    for n in (100,500):
        with sqlite3.connect(':memory:') as db:
            fixture(db,n);result.append(dict(employees=n,**measure(db)))
    print(json.dumps({'scope':__doc__,'datasets':result},indent=2))
