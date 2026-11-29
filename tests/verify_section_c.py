#!/usr/bin/env python3
"""Local SQL security contract tests for C01-C04.

Run from project root: python3 tests/verify_section_c.py
These use Python's SQLite engine to execute SQL extracted from actual Kotlin source.
They do not substitute for the Android runtime/Gradle build.
"""
import re
import sqlite3
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DB_SOURCE = (ROOT/'app/src/main/java/com/altamam/app/data/local/AlTamamDbHelper.kt').read_text()
REPO = (ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
SECURITY = (ROOT/'app/src/main/java/com/altamam/app/security/SecurityUtils.kt').read_text()
FIXTURE_V1 = ROOT/'tests/fixtures/schema_v1.sql'


def schema(db):
    body = DB_SOURCE.split('    fun createSchema(', 1)[1].split('    private fun seedInitialData',1)[0]
    sql_statements = re.findall(r'db\.execSQL\((?:"""(.*?)"""\.trimIndent\(\)|"(.*?)")\)',body,re.S)
    assert len(sql_statements)>=16, len(sql_statements)
    for a,b in sql_statements: db.execute((a or b).strip())


def triggers(db):
    statements = re.findall(r'"""(CREATE TRIGGER IF NOT EXISTS.*?)"""',DB_SOURCE,re.S)
    assert len(statements)>=22, len(statements)
    for statement in statements: db.execute(statement.strip())
    db.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_one_super_admin ON users(role) WHERE role='super_admin'")
    return len(statements)


def user(db,id,username,role,emp=None,active=1,protected=0):
    db.execute('''INSERT INTO users(id,username,internal_email,password_hash,full_name,role,linked_employee_id,is_active,is_protected_root,created_at,updated_at)
      VALUES (?,?,?,?,?,?,?,?,?,'t','t')''',
      (id,username,username+'@bingattban.com','hash','الاسم الكامل',role,emp,active,protected))


class SectionCAuthSqlTests(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:')
        self.db.execute('PRAGMA foreign_keys=ON')
        schema(self.db)
        self.db.execute("INSERT INTO shifts(id,name,created_at,updated_at) VALUES ('sh1','الأول','t','t')")
        self.db.execute('''INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at)
          VALUES ('emp1','100','جندي','اسم تجريبي رباعي','sh1','2025-01-01','t','t')''')
        self.db.execute('''INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at)
          VALUES ('emp2','101','جندي','اسم تجريبي رباعي','sh1','2025-01-01','t','t')''')
        self.count=triggers(self.db)
        user(self.db,'root','superadmin','super_admin',protected=1)
        user(self.db,'admin1','ahmed','admin')
        user(self.db,'super1','khaled','supervisor',emp='emp1')

    def tearDown(self): self.db.close()
    def reject(self,sql,args=()):
        with self.assertRaises(sqlite3.IntegrityError):self.db.execute(sql,args)

    def test_triggers_installed(self):
        self.assertGreaterEqual(self.count,22)
        self.assertEqual(self.db.execute('PRAGMA user_version').fetchone()[0],0)
        self.assertIn('auth_version',[r[1] for r in self.db.execute('PRAGMA table_info(users)')])

    def test_disabled_user_revokes_existing_sessions_and_no_reactivation_revival(self):
        version=self.db.execute("SELECT auth_version FROM users WHERE id='super1'").fetchone()[0]
        self.db.execute("UPDATE users SET is_active=0 WHERE id='super1'")
        updated=self.db.execute("SELECT auth_version FROM users WHERE id='super1'").fetchone()[0]
        self.assertEqual(updated,version+1)
        self.db.execute("UPDATE users SET is_active=1 WHERE id='super1'")
        self.assertEqual(self.db.execute("SELECT auth_version FROM users WHERE id='super1'").fetchone()[0],version+2)

    def test_password_change_revokes_sessions(self):
        self.db.execute("UPDATE users SET password_hash='newhash' WHERE id='admin1'")
        self.assertEqual(self.db.execute("SELECT auth_version FROM users WHERE id='admin1'").fetchone()[0],1)
        self.db.execute("UPDATE users SET full_name='Different' WHERE id='admin1'")
        self.assertEqual(self.db.execute("SELECT auth_version FROM users WHERE id='admin1'").fetchone()[0],1)

    def test_employee_removal_disables_supervisor_in_same_transaction(self):
        self.db.commit()
        self.db.execute('BEGIN')
        self.db.execute("UPDATE employees SET is_active=0,removed_date='2026-11-23' WHERE id='emp1'")
        self.assertEqual(self.db.execute("SELECT is_active,auth_version FROM users WHERE id='super1'").fetchone(),(0,1))
        self.db.execute('ROLLBACK')
        self.assertEqual(self.db.execute("SELECT is_active,auth_version FROM users WHERE id='super1'").fetchone(),(1,0))

    def test_supervisor_cannot_activate_without_active_employee(self):
        self.reject("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,is_active,created_at,updated_at) VALUES ('bad','badname','badname@bingattban.com','hash','x','supervisor',1,'t','t')")
        self.db.execute("UPDATE employees SET is_active=0 WHERE id='emp1'")
        self.reject("UPDATE users SET is_active=1 WHERE id='super1'")
        self.db.execute("UPDATE users SET linked_employee_id='emp2' WHERE id='super1'")
        self.db.execute("UPDATE users SET is_active=1 WHERE id='super1'")
        self.assertEqual(self.db.execute("SELECT is_active FROM users WHERE id='super1'").fetchone()[0],1)

    def test_relink_supervisor_invalidates_session(self):
        self.db.execute("UPDATE users SET linked_employee_id='emp2' WHERE id='super1'")
        self.assertEqual(self.db.execute("SELECT auth_version FROM users WHERE id='super1'").fetchone()[0],1)

    def test_root_non_deletable_and_non_disableable(self):
        self.reject("DELETE FROM users WHERE id='root'")
        self.reject("UPDATE users SET is_active=0 WHERE id='root'")
        self.reject("UPDATE users SET role='admin' WHERE id='root'")
        self.reject("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,is_protected_root,created_at,updated_at) VALUES ('root2','other','other@bingattban.com','h','a','super_admin',1,'t','t')")
        self.db.execute("UPDATE users SET password_hash='changed' WHERE id='root'")
        self.assertEqual(self.db.execute("SELECT auth_version FROM users WHERE id='root'").fetchone()[0],1)

    def test_unknown_roles_not_accepted(self):
        self.reject("UPDATE users SET role='owner' WHERE id='admin1'")
        self.reject("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,created_at,updated_at) VALUES('u1','you','you@bingattban.com','h','x','god','t','t')")

    def test_colliding_username_case_insensitive(self):
        self.reject("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,created_at,updated_at) VALUES('u1','AHMED','ahmed2@bingattban.com','h','x','admin','t','t')")

    def test_transaction_rolls_back_account_and_audit_together(self):
        before=self.db.execute("SELECT COUNT(*) FROM users").fetchone()[0]
        try:
            self.db.execute('SAVEPOINT account_changes')
            user(self.db,'temp','tempuser','admin')
            self.db.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at) VALUES(NULL,'a','b','t')")
            self.db.execute('RELEASE account_changes')
        except sqlite3.IntegrityError:
            self.db.execute('ROLLBACK TO account_changes')
            self.db.execute('RELEASE account_changes')
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM users").fetchone()[0],before)

    def test_security_source_contains_no_known_test_passwords(self):
        all_source='\n'.join(p.read_text() for p in (ROOT/'app/src/main/java').rglob('*.kt'))
        login_ui=(ROOT/'app/src/main/java/com/altamam/app/ui/LoginActivity.kt').read_text()
        for forbidden in ('Admin123','Super123'):
            self.assertNotIn(forbidden,all_source)
            self.assertNotIn(forbidden,login_ui)
        self.assertIn('PBKDF2WithHmacSHA256',SECURITY)
        self.assertIn('MessageDigest.isEqual',SECURITY)
        self.assertIn('sessionManager.authorizedBinding()',REPO)

    def test_v2_to_v3_migration_preserves_account_hashes(self):
        # Mirror v2 table shape and run the actual v3 ALTER statement.
        old=sqlite3.connect(':memory:')
        old.execute('''CREATE TABLE users(id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE COLLATE NOCASE,
          password_hash TEXT NOT NULL, role TEXT NOT NULL)''')
        old.execute("INSERT INTO users VALUES('root','superadmin','legacy_pbkdf2_digest','super_admin')")
        up=DB_SOURCE.split('if (oldVersion < 3)',1)[1].split('    fun createSchema',1)[0]
        m=re.search(r'db.execSQL\("(ALTER TABLE users.*?)"\)',up)
        self.assertIsNotNone(m)
        old.execute(m.group(1))
        self.assertEqual(old.execute("SELECT password_hash,auth_version FROM users WHERE id='root'").fetchone(),('legacy_pbkdf2_digest',0))
        old.close()


if __name__=='__main__': unittest.main(verbosity=2)
