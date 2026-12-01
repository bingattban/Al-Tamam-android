"""Exact comparison of reviewed pilot privilege evidence; no grant execution.

The expected list must be supplied from an independent least-privilege review.
Never derive approval from the observed privileges. Matching this inventory
is necessary, not sufficient: RLS, routine bodies, other catalog classes,
trust and deployment remain independent gates.
"""
from dataclasses import dataclass

from cloud_pilot_plan import PilotConfigRejected, require
from pilot_privilege_inventory import KINDS, MAX_ROWS, inventory_pilot_privileges

# A fence-only login must not acquire these rights, even if an operator
# accidentally includes them in a candidate allowlist. No blanket PUBLIC
# revocations are executed by this module.
FORBIDDEN = {
    'database': frozenset(('CREATE',)),
    'schema': frozenset(('CREATE',)),
    'relation': frozenset(('TRUNCATE','REFERENCES','TRIGGER','MAINTAIN')),
    'column': frozenset(('REFERENCES',)),
}


@dataclass(frozen=True)
class PrivilegeComparison:
    missing: tuple
    unexpected: tuple
    prohibited: tuple

    @property
    def matches(self):
        return not (self.missing or self.unexpected or self.prohibited)


def normalize(rows):
    require(type(rows) in (list, tuple) and len(rows) <= MAX_ROWS)
    result = set()
    keys = set()
    for row in rows:
        require(type(row) is tuple and len(row) == 6)
        kind,schema,name,member,priv,grantable = row
        require(all(type(v) is str and len(v) <= 8192 and '\x00' not in v for v in row[:5]))
        require(kind in KINDS and priv in KINDS[kind] and name and type(grantable) is bool)
        require(bool(schema) == (kind != 'database'))
        if kind == 'schema':
            require(schema == name)
        if kind == 'column':
            require(bool(member))
        elif kind != 'routine':
            require(member == '')
        require(row[:5] not in keys)
        keys.add(row[:5])
        result.add(row)
    return result


def prohibited(row):
    return row[-1] or row[4] in FORBIDDEN.get(row[0], ())


def compare_privileges(observed, *, approved):
    """Exact set comparison. No wildcards or implicit approval of PUBLIC."""
    try:
        expected = normalize(approved)
        require(bool(expected) and not any(prohibited(row) for row in expected))
        actual = normalize(observed)
        return PrivilegeComparison(tuple(sorted(expected-actual)),
                                   tuple(sorted(actual-expected)),
                                   tuple(sorted(row for row in actual if prohibited(row))))
    except Exception:
        raise PilotConfigRejected('pilot privilege comparison rejected') from None


def verify_reviewed_privileges(connection, *, approved):
    """Fail closed on missing, excess, or prohibited rights in a fresh audit.

    This is a separate review gate, not runtime wiring or a live grant plan.
    """
    try:
        # Reject malformed approval even before querying the database.
        expected = normalize(approved)
        require(bool(expected) and not any(prohibited(row) for row in expected))
        report = compare_privileges(inventory_pilot_privileges(connection),
                                    approved=tuple(sorted(expected)))
        require(report.matches)
        return report
    except Exception:
        raise PilotConfigRejected('pilot privilege review rejected') from None
