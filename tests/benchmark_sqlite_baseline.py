#!/usr/bin/env python3
"""Phase 03A: reproducible host SQL baseline; not an Android/UI benchmark.
Uses actual V7 schema/constraints and baseline SQL (frozen where production changes).
Replays selected read paths, excluding auth, rollover, mapping, UI and file export.
"""
import argparse
import hashlib
import json
import re
import sqlite3
import statistics
import tempfile
import time
from datetime import date, timedelta
from pathlib import Path
from verify_j07_membership import baseline, install_v7
from verify_section_b import ROOT

P = ROOT / 'app/src/main/java/com/altamam/app/data'
START = date(2026, 1, 5)
DAYS = 90
END = START + timedelta(days=DAYS-1)
MONTH_START, MONTH_END = '2026-03-01', '2026-03-31'
TARGET = END.isoformat()
STATUSES = ('status-present', 'custom', 'status-pending')

def sql(file, anchor, index=0):
    """Extract rawQuery literal from the selected function/anchor; fail on drift."""
    body = (P / file).read_text().split(anchor, 1)[1]
    matches = re.findall(r'\.rawQuery\(\s*(?:"""(.*?)"""|"([^"\n]*)")', body, re.S)
    a, b = matches[index]
    return (a or b).strip()

def month_sql(query, interpolation):
    if interpolation not in query:
        raise ValueError('Expected Kotlin interpolation missing')
    result = query.replace(interpolation, '')
    if '$' in result: raise ValueError('Unresolved Kotlin interpolation')
    return result

Q = {
    'active': sql('local/RepositoryReadQueries.kt', 'internal fun getActiveEmployeesInternal('),
    'member': sql('local/RepositoryReadQueries.kt', 'internal fun isMemberOn('),
    'periods': sql('local/RepositoryReadQueries.kt', 'internal fun membershipPeriods('),
    'daily': sql('local/RepositoryReadQueries.kt', 'internal fun getDailyRecordInternal('),
    'streak': sql('local/AttendanceReadQueries.kt', 'internal fun calculateStreakInternal('),
    'snapshot': sql('local/RepositoryReadQueries.kt', 'internal fun getEmployeeSnapshotAsOf('),
    'shift': sql('local/RepositoryReadQueries.kt', 'internal fun getHistoricalShiftIdAsOf('),
    'status': sql('local/RepositoryReadQueries.kt', 'internal fun historicalStatusFor('),
    'monthly_employees': month_sql(sql('AlTamamRepository.kt', 'override fun getMonthlyRoster('), '${employeeIdFilter?.let { "AND e.id = ?" }.orEmpty()}'),
    # Frozen Phase 03A SQL: replaced by batch history in 03D.
    'monthly_history': 'SELECT effective_date, shift_id, shift_name_snapshot FROM employee_history\n                   WHERE employee_id = ? AND effective_date <= ?\n                   ORDER BY effective_date ASC, created_at ASC, rowid ASC',
    'monthly_records': month_sql(sql('local/AttendanceReadQueries.kt', 'internal fun loadMonthlyAttendance('), '${if (employeeIdFilter != null) "AND d.employee_id = ?" else ""}'),
    'analytics_records': sql('local/ReportingReadQueries.kt', 'internal fun buildAttendanceAnalytics(').replace('$recordEmployeeClause', ''),
    'analytics_periods': sql('local/ReportingReadQueries.kt', 'internal fun buildAttendanceAnalytics(', 1).replace('$membershipEmployeeClause', ''),
    # Frozen Phase 03A SQL: complete periods were filtered in 03I.
    'gaps': 'SELECT e.id, e.employee_code, e.full_name, e.rank, p.start_date, p.end_date,\n                   d.attendance_date\n            FROM employees e JOIN employee_membership_periods p ON p.employee_id=e.id\n            LEFT JOIN daily_attendance d ON d.employee_id = e.id\n                AND d.attendance_date >= p.start_date AND d.attendance_date <= ?\n                AND (p.end_date IS NULL OR d.attendance_date <= p.end_date)\n            WHERE p.start_date <= ?\n            ORDER BY e.id, p.start_date, d.attendance_date',
    'audit': sql('local/AuditLogQueries.kt', 'internal fun readAuditLogs('),
    'audit_search': sql('local/AuditLogQueries.kt', 'internal fun readAuditLogs(', 1),
}


def fixture(db, n):
    if n < 2: raise ValueError('n must be at least 2')
    db.execute('PRAGMA journal_mode=WAL')
    baseline(db)
    for i in range(3, n+1):
        emp = f'emp{i}'
        db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES(?,?,'جندي',?,?,?,'t','t')", (emp, str(1000+i), f'اسم رباعي تجريبي {i}', 'sh1' if i%2 else 'sh2', START.isoformat()))
    install_v7(db)
    for i in range(2, n+1):
        db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,joined_date,employee_code,full_name,rank,shift_id,CASE shift_id WHEN 'sh1' THEN 'الأول' ELSE 'الثاني' END,'اختبار','t' FROM employees WHERE id=?", (f'h{i}', f'emp{i}'))
    for status in STATUSES:
        db.execute("INSERT INTO status_definition_history(id,status_id,effective_date,name,symbol,color_hex,text_color_hex,created_at) SELECT ?,id,?,name,symbol,color_hex,text_color_hex,'t' FROM statuses WHERE id=?", (f'def-{status}', START.isoformat(), status))
    db.executemany("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES(?,?,?,?,'manual','t')", (
        (f'a{i}-{d}', f'emp{i}', (START+timedelta(days=d)).isoformat(), STATUSES[(i+d//7)%len(STATUSES)])
        for i in range(1,n+1) for d in range(DAYS)))
    db.executemany("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,after_details) VALUES('تعديل','اختبار',?,?,?)", ((f'emp{i%n+1}', TARGET, 'بحث' if i%20==0 else 'تجريبي') for i in range(n*20)))
    for stmt in re.findall(r'"((?:CREATE|DROP) INDEX [^"]+)"', (P/'local/PerformanceIndexesV7.kt').read_text()): db.execute(stmt)
    db.commit()
    assert db.execute('PRAGMA integrity_check').fetchone() == ('ok',)
    assert not db.execute('PRAGMA foreign_key_check').fetchall()
    db.row_factory = sqlite3.Row

class Replay:
    def __init__(self, db): self.db, self.count = db, 0
    def query(self, key, *args):
        self.count += 1
        return self.db.execute(Q[key], args)
    def home(self):
        count = 0
        for e in self.query('active').fetchall():
            if self.query('member', e['id'], TARGET, TARGET).fetchone() is None: continue
            row = self.query('daily', e['id'], TARGET).fetchone()
            if row:
                p = next(p for p in self.query('periods', e['id']).fetchall() if p['start_date'] <= TARGET and (p['end_date'] is None or p['end_date'] >= TARGET))
                expected = END
                for r in self.query('streak', e['id'], TARGET, p['start_date']):
                    if r[0] != expected.isoformat() or r[1] != row['status_id']: break
                    expected -= timedelta(days=1)
            count += 1
        return count
    def monthly(self):
        employees = self.query('monthly_employees', MONTH_END, MONTH_START).fetchall()
        rows = self.query('monthly_records', MONTH_START, MONTH_END).fetchall()
        for e in employees:
            self.query('monthly_history', e['id'], MONTH_END).fetchall()
            self.query('periods', e['id']).fetchall()
            self.query('snapshot', e['id'], MONTH_END).fetchone()
        seen = set()
        for r in rows:
            key = (r['status_id'], r['attendance_date'])
            if key not in seen:
                self.query('status', *key).fetchone(); seen.add(key)
        return len(rows)
    def analytics(self):
        rows = self.query('analytics_records', MONTH_START, MONTH_END).fetchall()
        for r in rows:
            self.query('shift', r['employee_id'], r['attendance_date']).fetchone()
            self.query('status', r['status_id'], r['attendance_date']).fetchone()
        for p in self.query('analytics_periods', MONTH_END, MONTH_START).fetchall():
            d = max(date.fromisoformat(p['start_date']), date.fromisoformat(MONTH_START))
            last = min(date.fromisoformat(p['end_date'] or MONTH_END), date.fromisoformat(MONTH_END))
            while d <= last:
                self.query('shift', p['employee_id'], d.isoformat()).fetchone()
                d += timedelta(days=1)
        return len(rows)
    def gaps(self): return sum(1 for _ in self.query('gaps', TARGET, TARGET))
    def audit(self): return len(self.query('audit', 300).fetchall())
    def audit_search(self): return len(self.query('audit_search', *(['%بحث%']*7), 'بحث', 300).fetchall())


def measure(db, method, repeats):
    warmup = Replay(db); expected = getattr(warmup, method)()
    samples = []
    for _ in range(repeats):
        r = Replay(db); start = time.perf_counter_ns()
        result = getattr(r, method)()
        samples.append((time.perf_counter_ns()-start)/1e6)
        if (r.count,result) != (warmup.count,expected): raise AssertionError('Non-deterministic replay')
    return {'sql_calls': warmup.count, 'result_rows_or_employees': expected, 'median_ms': round(statistics.median(samples),3), 'samples_ms': [round(s,3) for s in samples]}


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--employees', nargs='+', type=int, default=[100,500]); ap.add_argument('--repeats', type=int, default=5); ap.add_argument('--output', type=Path)
    a = ap.parse_args()
    if a.repeats < 1: ap.error('repeats must be positive')
    out = {'scope':'host SQL replay, warm cache, synthetic full membership; no Android timings', 'sqlite':sqlite3.sqlite_version, 'history_days':DAYS, 'month':[MONTH_START,MONTH_END], 'query_sha256': {k:hashlib.sha256(v.encode()).hexdigest() for k,v in Q.items()}, 'datasets':[]}
    for n in a.employees:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'baseline.sqlite'
            with sqlite3.connect(path) as db:
                fixture(db,n)
                db.execute('PRAGMA wal_checkpoint(TRUNCATE)')
                runs = {m:measure(db,m,a.repeats) for m in ('home','monthly','analytics','gaps','audit','audit_search')}
                plans = {k:[r[3] for r in db.execute('EXPLAIN QUERY PLAN '+Q[k],args)] for k,args in [('status',('custom',TARGET)),('snapshot',('emp1',TARGET)),('active',()),('analytics_records',(MONTH_START,MONTH_END)),('audit_search',(*(['%بحث%']*7),'بحث',300))]}
                out['datasets'].append({'employees':n, 'attendance_rows':n*DAYS, 'database_bytes':path.stat().st_size,'runs':runs,'plans':plans})
            db.close()
    result=json.dumps(out,ensure_ascii=False,indent=2)+'\n'
    if a.output: a.output.write_text(result,encoding='utf-8')
    print(result)

if __name__ == '__main__': main()
