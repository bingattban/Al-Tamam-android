-- Read-only decision aid for the exact approved synthetic Al-Tamamtest project.
-- Not selection approval, binding, leave activation or gateway installation.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout='10s';
DO $guard$
BEGIN
  IF current_setting('transaction_read_only') <> 'on' THEN RAISE EXCEPTION 'not read only'; END IF;
  IF (SELECT count(*) FROM public.at_memberships m JOIN auth.users u ON u.id=m.user_id
      WHERE m.organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594' AND m.role='admin'
        AND m.active AND m.linked_employee_id IS NULL AND u.deleted_at IS NULL AND NOT u.is_anonymous
        AND (u.banned_until IS NULL OR u.banned_until<=statement_timestamp()))<>1
     OR (SELECT count(*) FROM public.at_memberships WHERE role='admin')<>1 THEN
    RAISE EXCEPTION 'admin selection baseline changed';
  END IF;
  IF (SELECT count(*) FROM public.at_employees e
      WHERE e.organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594'
        AND ((e.employee_code='PILOT-ALLOW' AND e.id='1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19')
          OR (e.employee_code='PILOT-DENY' AND e.id='3f8203fc-d892-4898-88a9-d4cb829323fc'))
        AND e.active AND e.removed_date IS NULL
        AND NOT EXISTS(SELECT 1 FROM public.at_memberships m
          WHERE m.organization_id=e.organization_id AND m.linked_employee_id=e.id)
        AND (EXISTS(SELECT 1 FROM public.at_supervisor_scope s
          WHERE s.organization_id=e.organization_id AND s.employee_id=e.id))=(e.employee_code='PILOT-ALLOW'))<>2 THEN
    RAISE EXCEPTION 'candidate identity, eligibility or scope changed';
  END IF;
  IF EXISTS(SELECT 1 FROM public.at_leave_permission_grants WHERE is_frozen AND grant_type='leave'
       AND (statement_timestamp() AT TIME ZONE 'Asia/Aden')::date BETWEEN start_date AND end_date)
     OR EXISTS(SELECT 1 FROM pg_roles WHERE rolname IN ('altamam_fence_gateway','altamam_fence_executor'))
     OR EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='at_pilot_exec') THEN
    RAISE EXCEPTION 'leave or gateway baseline changed';
  END IF;
END $guard$;
SELECT 'ADMIN_SELECTION_REVIEW_ONLY' AS status,e.employee_code AS synthetic_candidate,
       EXISTS(SELECT 1 FROM public.at_supervisor_scope s WHERE s.organization_id=e.organization_id AND s.employee_id=e.id) AS in_supervisor_scope
FROM public.at_employees e
WHERE e.organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594'
  AND ((e.employee_code='PILOT-ALLOW' AND e.id='1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19')
    OR (e.employee_code='PILOT-DENY' AND e.id='3f8203fc-d892-4898-88a9-d4cb829323fc'))
ORDER BY e.employee_code;
ROLLBACK;
