#!/usr/bin/env python3
"""03H: paired warm-cache host SQLite replays, not end-to-end Android measurements."""
import argparse,json,platform,sqlite3,statistics,tempfile,time
from datetime import date,timedelta
from pathlib import Path
from contextlib import closing
import benchmark_analytics_batch as analytics
import benchmark_daily_approval_batch as daily
import benchmark_home_batch as home
import benchmark_monthly_page as monthly
import benchmark_report_identity as reports
from benchmark_sqlite_baseline import DAYS,MONTH_START,MONTH_END,TARGET,fixture,measure


def compare(run,repeats):
    old,expected=run(False);new,actual=run(True)
    if actual!=expected: raise AssertionError('Old/new payload mismatch')
    counts={False:old,True:new}; samples={False:[],True:[]}
    for i in range(repeats):
        for mode in ((False,True) if i%2==0 else (True,False)):
            start=time.perf_counter_ns();count,payload=run(mode)
            elapsed=(time.perf_counter_ns()-start)/1e6
            if count!=counts[mode] or payload!=expected: raise AssertionError('Unstable count or payload')
            samples[mode].append(elapsed)
    return dict(old_sql_calls=old,new_sql_calls=new,matched=True,
                old_median_ms=round(statistics.median(samples[False]),3),new_median_ms=round(statistics.median(samples[True]),3),
                old_samples_ms=[round(x,3) for x in samples[False]],new_samples_ms=[round(x,3) for x in samples[True]])


def verify_pages(db,n):
    seen=[];old_calls=new_calls=old_rows=new_rows=0
    for p in range((n+49)//50):
        oc,full,old=monthly.replay(db,False,p);nc,rows,new=monthly.replay(db,True,p)
        if old!=new or len(new['ids'])!=min(50,n-p*50) or rows!=len(new['ids'])*31: raise AssertionError(f'Page {p} mismatch or invalid size')
        seen.extend(new['ids']);old_calls+=oc;new_calls+=nc;old_rows+=full;new_rows+=rows
    if set(seen)!={f'emp{i}' for i in range(1,n+1)} or len(seen)!=n: raise AssertionError('Lost or duplicated employee across pages')
    return dict(pages=(n+49)//50,unique_employees=len(set(seen)),matched=True,repeated_full_replay_calls=old_calls,page_calls=new_calls,repeated_full_replay_rows=old_rows,page_rows=new_rows)


def dataset(db,n,repeats):
    ids=[f'emp{i}' for i in range(1,n+1)]
    def monthly_page(mode):
        calls,_,payload=monthly.replay(db,mode,0);return calls,payload
    def daily_period(mode,days):
        end=(date.fromisoformat(TARGET)+timedelta(days=days-1)).isoformat()
        return daily.replay(db,ids,TARGET,end,TARGET,mode)
    runs={
        'analytics':compare(lambda mode:analytics.replay(db,mode),repeats),
        'home':compare(lambda mode:home.replay(db,mode),repeats),
        'monthly_first_page':compare(monthly_page,repeats),
        'daily_1_day':compare(lambda mode:daily_period(mode,1),repeats),
        'daily_7_days':compare(lambda mode:daily_period(mode,7),repeats),
        'daily_30_days':compare(lambda mode:daily_period(mode,30),repeats),
        'report_identity':compare(lambda mode:reports.replay(db,ids,MONTH_START,MONTH_END,mode),repeats)}
    remaining={k:measure(db,k,repeats) for k in ('gaps','audit','audit_search')}
    return dict(employees=n,attendance_rows=n*DAYS,runs=runs,monthly_all_pages=verify_pages(db,n),remaining_reads=remaining)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--employees',type=int,nargs='+',default=[100,500,1000]);parser.add_argument('--repeats',type=int,default=7);parser.add_argument('--output',type=Path)
    args=parser.parse_args()
    if args.repeats<1 or any(n<2 for n in args.employees):parser.error('positive repeats and at least two employees required')
    output=dict(scope=__doc__,sqlite=sqlite3.sqlite_version,python=platform.python_version(),history_days=DAYS,month=[MONTH_START,MONTH_END],repeats=args.repeats,storage='temporary file-backed SQLite WAL; warm cache; alternating order',exclusions='auth, rollover, Android UI, writes/audit in approval, full report/export, device memory; see individual replay scopes',datasets=[])
    for n in args.employees:
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/'benchmark.sqlite'
            with closing(sqlite3.connect(path)) as db:
                fixture(db,n);db.execute('PRAGMA wal_checkpoint(TRUNCATE)')
                result=dataset(db,n,args.repeats);result['database_bytes']=path.stat().st_size
                assert db.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
                assert not db.execute('PRAGMA foreign_key_check').fetchall()
                output['datasets'].append(result)
    value=json.dumps(output,ensure_ascii=False,indent=2)+'\n'
    if args.output:args.output.write_text(value,encoding='utf-8')
    print(value)

if __name__=='__main__':main()
