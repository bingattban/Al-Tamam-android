"""Phase 130: independent SQL readback, not an echo of the insert payload."""
from collections import Counter
import re
from datetime import date, datetime, time, timezone
from uuid import UUID
from migration_destination_contract import COLUMNS

class DestinationRejected(RuntimeError):
    pass

def require(ok):
    if not ok:
        raise DestinationRejected('destination rehearsal rejected')

def normalize(value, kind):
    if value is None: return None
    if kind == 'uuid':
        require(type(value) in (str, UUID)); return str(UUID(str(value)))
    if kind == 'text':
        require(type(value) is str and '\0' not in value); value.encode('utf-8'); return value
    if kind == 'boolean':
        require(type(value) is bool); return value
    if kind in ('integer','bigint'):
        require(type(value) is int and -(2**(31 if kind=='integer' else 63)) <= value < 2**(31 if kind=='integer' else 63)); return value
    if kind == 'date':
        require(type(value) in (date,str)); return (date.fromisoformat(value) if type(value) is str else value).isoformat()
    if kind == 'timestamptz':
        require(type(value) in (datetime,str))
        if type(value) is str:
            # Reject sub-microsecond precision before Python can silently truncate it.
            require(re.fullmatch(r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})',value) is not None)
        d = datetime.fromisoformat(value.replace('Z','+00:00')) if type(value) is str else value
        require(d.utcoffset() is not None); return d.astimezone(timezone.utc).isoformat()
    if kind == 'time(0)':
        require(type(value) in (time,str))
        if type(value) is str:
            require(re.fullmatch(r'[0-9]{2}:[0-9]{2}(?::[0-9]{2})?',value) is not None)
        t = time.fromisoformat(value) if type(value) is str else value
        require(t.tzinfo is None and t.microsecond == 0); return t.isoformat()
    raise DestinationRejected('unsupported type')

def row_tuple(table, row):
    cols=COLUMNS[table]; require(type(row) is dict and row.keys()==cols.keys())
    return tuple(normalize(row[col], typ) for col,typ in cols.items())

def read_table(cursor, table, organization, *, limit=250000):
    require(table in COLUMNS and type(limit) is int and 0 <= limit <= 250000)
    cols=COLUMNS[table]
    # No snapshot filter: extra rows in another snapshot of this organization must be detected.
    cursor.execute('SELECT '+', '.join(cols)+' FROM public.'+table+' WHERE organization_id = %s::uuid LIMIT %s', (organization,limit+1))
    rows=[]
    while True:
        batch=cursor.fetchmany(512)
        if not batch: break
        require(len(rows)+len(batch)<=limit)
        for row in batch:
            require(len(row)==len(cols))
            item=tuple(normalize(v,t) for v,t in zip(row,cols.values()))
            require(item[0]==organization); rows.append(item)
    return Counter(rows)

def reconcile(cursor, organization, tables):
    require(tables.keys()==COLUMNS.keys())
    counts={}
    for table in COLUMNS:
        expected=Counter(row_tuple(table,r) for r in tables[table])
        actual=read_table(cursor,table,organization,limit=len(tables[table]))
        require(actual==expected)
        counts[table]=sum(actual.values())
    return counts
