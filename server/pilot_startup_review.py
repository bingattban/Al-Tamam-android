"""Mandatory startup review of independently approved database evidence.

Both catalog observations share one read-only snapshot. No DDL, grants,
application rows, or automatic approval. Requires a trusted fresh connection
from the existing TLS/role-screened factory. This is a point-in-time gate,
not continuous monitoring or semantic proof; freeze DDL during the pilot.
"""
from dataclasses import dataclass
import json
import re

from cloud_pilot_plan import PilotConfigRejected, require, screen_pilot_role
from pilot_privilege_inventory import INVENTORY_SQL
from pilot_privilege_review import normalize, prohibited, compare_privileges
from pilot_catalog_review import EVIDENCE_SQL, fingerprint
from pilot_execution_candidate import NORMAL, OVERRIDE
from jwt_verifier import unique

SCHEMAS = ('at_pilot_exec','at_private','auth','public')
MAX_APPROVAL_BYTES = 2 * 1024 * 1024


@dataclass(frozen=True)
class StartupApproval:
    project_ref: str
    privileges: tuple
    catalog_sha256: str


def validate(approval, project_ref):
    require(type(approval) is StartupApproval)
    require(type(project_ref) is str and re.fullmatch(r'[a-z0-9]{20}',project_ref))
    require(approval.project_ref == project_ref)
    require(type(approval.catalog_sha256) is str and re.fullmatch(r'[0-9a-f]{64}',approval.catalog_sha256))
    rows=normalize(approval.privileges)
    require(rows and not any(prohibited(row) or row[0] in ('relation','column','sequence') for row in rows))
    require(('schema','at_pilot_exec','at_pilot_exec','','USAGE',False) in rows)
    wrappers=[row for row in rows if row[0]=='routine' and row[1]=='at_pilot_exec']
    require(len(wrappers)==2 and {row[2] for row in wrappers}=={'fence_normal','fence_override'})
    return tuple(sorted(rows))


def parse_approval(data, *, project_ref):
    try:
        require(type(data) is bytes and 0<len(data)<=MAX_APPROVAL_BYTES)
        value=json.loads(data,object_pairs_hook=unique)
        require(type(value) is dict and value.keys()=={'version','project_ref','privileges','catalog_sha256'})
        require(type(value['version']) is int and value['version']==1)
        require(type(value['privileges']) is list and all(type(row) is list for row in value['privileges']))
        approval=StartupApproval(value['project_ref'],tuple(tuple(row) for row in value['privileges']),
                                 value['catalog_sha256'])
        return StartupApproval(project_ref,validate(approval,project_ref),approval.catalog_sha256)
    except Exception:
        raise PilotConfigRejected('pilot startup approval rejected') from None


def verify_startup_review(connection, *, approval, project_ref):
    try:
        expected=validate(approval,project_ref)
        require(connection.autocommit is False and connection.closed is False)
        try:
            with connection.cursor() as cursor:
                cursor.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY')
                cursor.execute('SET LOCAL search_path = pg_catalog')
                screen_pilot_role(cursor)
                cursor.execute(INVENTORY_SQL)
                require(compare_privileges(cursor.fetchall(),approved=expected).matches)
                cursor.execute(EVIDENCE_SQL,(list(SCHEMAS),))
                evidence=fingerprint(cursor.fetchall(),schemas=SCHEMAS)
                require(evidence.sha256==approval.catalog_sha256)
                cursor.execute(
                    "select pg_catalog.has_function_privilege(current_user,%s,'EXECUTE'), "
                    "pg_catalog.has_function_privilege(current_user,%s,'EXECUTE')",
                    (NORMAL,OVERRIDE))
                require(cursor.fetchone()==(True,True) and cursor.fetchone() is None)
        finally:
            connection.rollback()
    except Exception:
        raise PilotConfigRejected('pilot startup review rejected') from None


def review_connection(factory, *, approval, project_ref):
    """Own the fresh review connection; close even on rejection. No retry."""
    validate(approval,project_ref)
    connection=factory()
    try:
        verify_startup_review(connection,approval=approval,project_ref=project_ref)
    finally:
        connection.close()
