-- Staging-only direct SQL review, not a test of the Auth service or JWT issuance.
-- Independently verify the project reference mdsgceocupnlqawyfael before running.
-- No writes, credentials, tokens, actual emails or user identifiers in output.
begin transaction isolation level repeatable read read only;
do $guard$ begin
 if (select count(*) from public.at_memberships)<>3
 or (select count(distinct role) from public.at_memberships)<>3
 or (select count(*) from public.at_memberships where active and organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594')<>3
 or not exists(select 1 from public.at_organizations where id='b6b6027f-2dcf-4d22-a148-3580042c2594' and name='ALTAMAM-PILOT-PRIMARY' and active)
 or exists(select 1 from public.at_leave_permission_grants)
 or not has_function_privilege('supabase_auth_admin','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
 or not has_schema_privilege('supabase_auth_admin','at_access','USAGE')
 or has_function_privilege('authenticated','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
 or has_function_privilege('anon','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
 or has_function_privilege('service_role','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
 then raise exception 'pilot baseline or hook ACL mismatch'; end if;
end $guard$;
with events as (
 select m.role, method, jsonb_build_object('role','authenticated','sub',m.user_id,'probe','synthetic') as claims, m.user_id
 from public.at_memberships m cross join (values ('password'),('token_refresh')) as a(method)
 where m.active and m.organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594'
), observations as (
 select role,method,at_access.block_supervisor_leave_token(jsonb_build_object('user_id',user_id,'claims',claims,'authentication_method',method))=jsonb_build_object('claims',claims) as passed from events
)
select role,count(*) as checks,count(*) filter(where passed) as passed from observations group by role order by role;
rollback;
