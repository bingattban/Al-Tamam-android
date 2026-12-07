"""Exercise production transaction authorization SQL on real host SQLite."""
import sqlite3
import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
R = (P/'data/AlTamamRepository.kt').read_text()
SQL = (P/'data/local/AccountReadQueries.kt').read_text().split('"""SELECT 1 FROM users',1)[1].split('"""',1)[0]
SQL = 'SELECT 1 FROM users' + SQL
class RBAC(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.db.executescript('CREATE TABLE users(id TEXT, is_active INTEGER, auth_version INTEGER, role TEXT, linked_employee_id TEXT, is_protected_root INTEGER); CREATE TABLE employees(id TEXT,is_active INTEGER); INSERT INTO employees VALUES ("e",1),("removed",0);')
        self.addCleanup(self.db.close)
    def allowed(self, role, root, link, active=1, version=1, requested_role=None, requested_version=1):
        self.db.execute('DELETE FROM users')
        self.db.execute('INSERT INTO users VALUES(?,?,?,?,?,?)',('u',active,version,role,link,root))
        return self.db.execute(SQL,('u',str(requested_version),requested_role or role)).fetchone() is not None
    def test_valid_roles(self):
        for role,root,link in [('super_admin',1,None),('admin',0,'e'),('supervisor',0,'e')]:
            self.assertTrue(self.allowed(role,root,link))
    def test_invalid_privileged_shapes_and_unknown_role(self):
        for role,root,link in [('super_admin',0,None),('super_admin',1,'e'),('admin',1,'e'),('admin',0,None),('admin',0,'removed'),('supervisor',1,'e'),('unknown',0,'e'),('supervisor',0,None),('supervisor',0,'removed')]:
            self.assertFalse(self.allowed(role,root,link))
    def test_stale_version_disabled_and_role_mismatch(self):
        self.assertFalse(self.allowed('admin',0,'e',active=0))
        self.assertFalse(self.allowed('admin',0,'e',version=2))
        self.assertFalse(self.allowed('admin',0,'e',requested_role='super_admin'))
    def test_reauthentication_rechecks_current_session_after_password(self):
        body=R.split('override fun verifyRestoreOperatorPassword(',1)[1].split('override fun restoreEncryptedBackup(',1)[0]
        self.assertLess(body.index('credentialAttempts.verify'),body.index('val current = requireRole'))
        self.assertIn('current.sessionOwnerId != actor.sessionOwnerId',body)
        self.assertIn('current.authVersion != actor.authVersion',body)
