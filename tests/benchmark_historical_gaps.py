#!/usr/bin/env python3
"""03I: paired host replay of actual historical gap SQL; not Android timings."""
import argparse, itertools, json, sqlite3, statistics, tempfile, time
from datetime import date, timedelta
from pathlib import Path
from benchmark_sqlite_baseline import fixture, Q, sql, TARGET, START, DAYS

OLD = Q['gaps']
NEW = sql('local/NotificationProjection.kt', '// D07/B11: Cover EVERY eligible historical date')


def read(db, optimized, today=TARGET):
    rows = db.execute(NEW if optimized else OLD, (today,) if optimized else (today,today))
    total = 0
    result = []
    for key, group in itertools.groupby(rows, lambda r: tuple(r[:6])):
        start = date.fromisoformat(key[4]); end = min(date.fromisoformat(today), date.fromisoformat(key[5] or today))
        previous = start - timedelta(days=1); count = 0; first = last = None
        def add_gap(until):
            nonlocal count, first, last
            gap_start = previous + timedelta(days=1)
            if until >= gap_start:
                count += (until-gap_start).days + 1
                if first is None: first = gap_start.isoformat()
                last = until.isoformat()
        for row in group:
            total += 1
            if row[6] is None: continue
            current = date.fromisoformat(row[6])
            assert start <= current <= end and current > previous
            add_gap(current-timedelta(days=1)); previous = current
        add_gap(end)
        if count: result.append((*key, count, first, last))
    return total, result


def compare(db, repeats):
    old_rows, expected = read(db, False); new_rows, actual = read(db, True)
    assert actual == expected
    samples = {False:[],True:[]}
    for i in range(repeats):
        for mode in ((False,True) if i%2==0 else (True,False)):
            t=time.perf_counter_ns(); rows, payload=read(db,mode)
            samples[mode].append((time.perf_counter_ns()-t)/1e6)
            assert (rows,payload)==(new_rows if mode else old_rows,expected)
    return dict(old_rows=old_rows,new_rows=new_rows,matched=True,alerts=len(expected),sql_calls_each=1,
                old_median_ms=round(statistics.median(samples[False]),3),new_median_ms=round(statistics.median(samples[True]),3),
                old_samples_ms=[round(v,3) for v in samples[False]],new_samples_ms=[round(v,3) for v in samples[True]])


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--employees',type=int,nargs='+',default=[100,500,1000]);p.add_argument('--repeats',type=int,default=7);p.add_argument('--output',type=Path);a=p.parse_args()
    if a.repeats<1 or any(n<2 for n in a.employees):p.error('positive repeats and at least two employees required')
    result=dict(scope=__doc__,sqlite=sqlite3.sqlite_version,history_days=DAYS,repeats=a.repeats,datasets=[])
    for n in a.employees:
        with tempfile.TemporaryDirectory() as tmp, sqlite3.connect(Path(tmp)/'gaps.sqlite') as db:
            fixture(db,n);db.execute('PRAGMA wal_checkpoint(TRUNCATE)')
            complete=compare(db,a.repeats)
            db.executemany('DELETE FROM daily_attendance WHERE id=?',[(f'a{i}-40',) for i in range(1,n+1,10)]);db.commit()
            sparse=compare(db,a.repeats)
            db.execute('DELETE FROM daily_attendance WHERE attendance_date=?',((START+timedelta(days=41)).isoformat(),));db.commit()
            dense=compare(db,a.repeats)
            assert db.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
            assert not db.execute('PRAGMA foreign_key_check').fetchall()
            result['datasets'].append(dict(employees=n,complete=complete,sparse=sparse,all_periods_incomplete=dense))
    s=json.dumps(result,ensure_ascii=False,indent=2)+'\n'
    if a.output:a.output.write_text(s,encoding='utf-8')
    print(s)
if __name__=='__main__':main()
