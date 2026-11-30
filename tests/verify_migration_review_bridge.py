import hashlib
import os
import re
import struct
import subprocess
import sys
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
from migration_reference_registry import Registry, RegistryAnchor, RegistryRejected
from migration_reference_signer import ReferenceSigner, DECISION_DOMAIN
from migration_review_bridge import JvmReviewBridge


def blob(value): return struct.pack('>I',len(value))+value

def text(value): return blob(value.encode('utf-8'))

def seq(items): return struct.pack('>I',len(items))+b''.join(items)

def nullable(s): return b'\0' if s is None else b'\1'+text(s)


def fixture(org,lineage,actor,der,pin,*,bad_document=False):
    # Synthetic fixture only. The authority must independently retrieve real inputs.
    d=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/data/local/MigrationSourceSnapshot.kt'
    columns={t:[c.split(' AS ')[-1] for c in cols.split(',')] for t,cols in re.findall(r'Projection\("([a-z_]+)", "([^"]+)"',d.read_text())}
    def row(t,**values): return {c:values.get(c,'original') for c in columns[t]}
    tables={t:[] for t in columns}
    tables['shifts']=[row('shifts',id='sh',is_default_unassigned=1)]
    tables['statuses']=[row('statuses',id=code,code_key=code,name=code,symbol=code,is_system=1,is_smart_pending=0,is_archived=0,sort_order=-5,color_hex='#123456',text_color_hex='#123456') for code in ('st','leave','permission','pending_confirm')]
    tables['employees']=[row('employees',id='0007',shift_id='sh',employee_code='00007',joined_date='2024-01-01',is_active=1,removed_date=None,imported_unknown_shift_name='قديم',version=9)]
    tables['employee_code_registry']=[row('employee_code_registry',employee_code='00007',employee_id='0007',registered_at='2024-01-01 03:00:00+03:00')]
    # Exercise historical code ownership, definition history and both Excel outcomes.
    tables['employee_code_registry'].append(row('employee_code_registry',employee_code='00006',employee_id='0007',registered_at='2024-01-01 00:00:00+03:00'))
    tables['employee_code_registry'].sort(key=lambda r:r['employee_code'])
    tables['employee_history']=[row('employee_history',id='eh1',employee_id='0007',effective_date='2024-01-01',employee_code='00006',full_name='اسم تاريخي',rank='رتبة سابقة',shift_id='sh',shift_name_snapshot='وردية قديمة',changed_by_user_id='retired-user',changed_by_name='مسؤول سابق',created_at='2024-01-01 03:00:00',source_rowid=1)]
    tables['status_definition_history']=[row('status_definition_history',id='sth1',status_id='st',effective_date='2024-01-01',name='حالة سابقة',symbol='س',color_hex='#123456',text_color_hex='#654321',created_at='2024-01-01 03:00:00',source_rowid=1)]
    tables['import_runs']=[row('import_runs',id='run1',actor_user_id='retired-user',created_at='2024-01-02 03:00:00',total_rows=2,imported_count=1,rejected_count=1)]
    tables['import_row_results']=[row('import_row_results',run_id='run1',excel_row_number=2,outcome='imported',employee_id='0007',details='صف مقبول'),row('import_row_results',run_id='run1',excel_row_number=3,outcome='rejected',employee_id=None,details='صف مرفوض')]
    tables['employee_membership_periods']=[row('employee_membership_periods',employee_id='0007',start_date='2024-01-01',end_date=None)]
    tables['users']=[row('users',id='local-user',username='Example',full_name='اسم رباعي',role='super_admin',linked_employee_id=None,is_active=1,is_protected_root=1)]
    tables['system_meta']=[row('system_meta',meta_key='dataset_kind',meta_value='DEMO_LOCAL_ONLY'),row('system_meta',meta_key='last_rollover_date',meta_value='2026-11-29')]
    tables['reminder_notes']=[row('reminder_notes',id='active',title='عنوان',message='نص',author='قديم',created_at='2024-01-01 03:00:00',reminder_date='2024-01-02',reminder_time='00:00',repeat_count=1,interval_minutes=5,stopped=0,deleted=0,legacy_single=1,source_rowid=1)]
    def cell(v):
        if v is None: return b'\0'
        if type(v) is int: return b'\1'+struct.pack('>q',v)
        return b'\2'+text(v)
    body=b''.join(seq([b''.join(cell(r[c]) for c in cols) for r in tables[t]]) for t,cols in columns.items())
    binding=text('local-user')+actor.bytes+text('super_admin')+b'\1\0\0'
    doc=b'Reviewed original document'; key=text('NOTE')+text('active')+nullable(None)
    decision=key+text('REVIEW_HISTORY_ONLY')+text(hashlib.sha256(doc).hexdigest())
    return (b'ATR1'+org.bytes+lineage.bytes+actor.bytes+uuid.UUID(int=56).bytes+text('2026-11-30')+blob(der)+blob(pin)+body+
            seq([binding])+seq([])+seq([text('active')])+seq([decision])+seq([key+blob(b'changed' if bad_document else doc)]))


class BridgeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls): cls.key=rsa.generate_private_key(public_exponent=65537,key_size=3072)
    def setUp(self):
        self.org,self.lineage,self.actor=[uuid.uuid4() for _ in range(3)]
        self.der=self.key.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)
        self.pin=hashlib.sha256(self.der).digest(); self.raw=fixture(self.org,self.lineage,self.actor,self.der,self.pin)
        self.bridge=JvmReviewBridge(['worker'],lambda *_:self.raw,self.pin)
        self.token=None; tmp=tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        def cas(old,new):
            if old!=self.token: return False
            self.token=new; return True
        self.anchor=RegistryAnchor(self.pin,lambda:self.token,cas)
        self.reg=Registry.initialize(Path(tmp.name)/'ref.db',anchor=self.anchor)
    def call(self): return self.bridge(self.org,self.lineage,self.actor)
    def test_output_and_fixed_command(self):
        with patch('migration_review_bridge.subprocess.run',return_value=subprocess.CompletedProcess([],0,b'c'*32)) as run:
            self.assertEqual(self.call(),b'c'*32)
            self.assertEqual(run.call_args.args[0],('worker',)); self.assertEqual(run.call_args.kwargs['input'],self.raw)
    def test_reject_bad_scope_key_pin_and_truncation(self):
        for invalid in (self.raw[:20],b'BAD!'+self.raw[4:],fixture(self.org,self.lineage,uuid.uuid4(),self.der,self.pin),fixture(self.org,self.lineage,self.actor,self.der,b'x'*32)):
            with self.subTest():
                old=self.raw; self.raw=invalid
                with patch('migration_review_bridge.subprocess.run') as run:
                    with self.assertRaises(RegistryRejected): self.call()
                    run.assert_not_called()
                self.raw=old
    def test_worker_errors_and_wrong_output(self):
        for result in (subprocess.CompletedProcess([],1,b'c'*32),subprocess.CompletedProcess([],0,b'c'*31),subprocess.CompletedProcess([],0,b'c'*33)):
            with patch('migration_review_bridge.subprocess.run',return_value=result):
                with self.assertRaises(RegistryRejected): self.call()
        with patch('migration_review_bridge.subprocess.run',side_effect=subprocess.TimeoutExpired('worker',30)):
            with self.assertRaises(subprocess.TimeoutExpired): self.call()
    def test_signer_preconfigured_bridge_cannot_be_overridden(self):
        commitment=b'c'*32; self.reg.reserve(self.org,self.lineage,commitment,self.actor)
        signer=ReferenceSigner(self.reg,self.key,lambda *_:self.actor,reviewer=self.bridge)
        req=DECISION_DOMAIN+self.org.bytes+self.lineage.bytes+commitment+b'n'*32+self.actor.bytes
        with patch('migration_review_bridge.subprocess.run',return_value=subprocess.CompletedProcess([],0,commitment)):
            self.key.public_key().verify(signer.decision_review(req,'ok'),req+b'\1',padding.PKCS1v15(),hashes.SHA256())
        with self.assertRaises(RegistryRejected): signer.decision_review(req,'ok',verified_review=lambda *_:commitment)
        with patch('migration_review_bridge.subprocess.run',return_value=subprocess.CompletedProcess([],0,b'x'*32)):
            with self.assertRaises(RegistryRejected): signer.decision_review(req,'ok')
        wrong=JvmReviewBridge(['worker'],lambda *_:self.raw,b'x'*32)
        with self.assertRaises(RegistryRejected): ReferenceSigner(self.reg,self.key,lambda *_:self.actor,reviewer=wrong)


def integration(command):
    # Explicit host integration runner; no mocked JVM or signature verification.
    case=BridgeTests(); case.setUpClass(); case.setUp()
    try:
        from migration_review_repository import ReviewBundleRepository
        with tempfile.TemporaryDirectory() as folder:
            scope=(case.org,case.lineage,case.actor)
            repo=ReviewBundleRepository(Path(folder),os.urandom(32),{scope:hashlib.sha256(case.raw).digest()})
            repo.provision(*scope,case.raw)
            persisted_commitment=JvmReviewBridge(command,repo,case.pin)(*scope)
        bridge=JvmReviewBridge(command,lambda *_:case.raw,case.pin)
        commitment=bridge(case.org,case.lineage,case.actor)
        case.assertEqual(commitment,persisted_commitment)
        from migration_destination_write import parse_plan
        exported=subprocess.run(command+['--rehearsal-plan'],input=case.raw,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=60,check=True).stdout
        plan=parse_plan(exported,hashlib.sha256(exported).hexdigest())
        case.assertEqual(plan['commitment'],commitment.hex())
        case.assertEqual(len(plan['tables']),30)
        case.assertEqual(plan['tables']['at_employees'][0]['employee_code'],'00007')
        case.assertEqual(plan['tables']['at_imported_reminder_notes'][0]['title'],'عنوان')
        case.assertEqual(plan['tables']['at_reminder_notes'],[])
        case.assertEqual({r['employee_code'] for r in plan['tables']['at_employee_code_registry']},{'00006','00007'})
        case.assertEqual(plan['tables']['at_employee_history'][0]['employee_code'],'00006')
        case.assertEqual(plan['tables']['at_imported_employee_history'][0]['changed_by_user_id'],'retired-user')
        case.assertEqual(plan['tables']['at_status_history'][0]['name'],'حالة سابقة')
        case.assertEqual(plan['tables']['at_imported_status_history'][0]['text_color_hex'],'#654321')
        case.assertEqual(plan['tables']['at_imported_excel_runs'][0]['source_actor_user_id'],'retired-user')
        case.assertEqual([r['outcome'] for r in plan['tables']['at_imported_excel_rows']],['imported','rejected'])
        case.assertIsNone(plan['tables']['at_imported_excel_rows'][1]['source_employee_id'])

        print('PASS: synthetic JVM export matches typed 30-table PostgreSQL rehearsal contract')

        case.reg.reserve(case.org,case.lineage,commitment,case.actor)
        signer=ReferenceSigner(case.reg,case.key,lambda auth,*_:case.actor if auth=='ok' else None,reviewer=bridge)
        req=DECISION_DOMAIN+case.org.bytes+case.lineage.bytes+commitment+b'n'*32+case.actor.bytes
        sig=signer.decision_review(req,'ok'); case.key.public_key().verify(sig,req+b'\1',padding.PKCS1v15(),hashes.SHA256())
        for bad in (case.raw+b'x',case.raw[:-1],fixture(case.org,case.lineage,case.actor,case.der,case.pin,bad_document=True)):
            case.raw=bad
            with case.assertRaises(RegistryRejected): signer.decision_review(req,'ok')
        print('PASS: actual JVM rebuild, Python signer, RSA verification, malformed and altered document rejection')
    finally: case.doCleanups()

if __name__=='__main__':
    if len(sys.argv)>1: integration(sys.argv[1:])
    else: unittest.main()
