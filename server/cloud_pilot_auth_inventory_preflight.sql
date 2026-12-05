-- Owner-only, read-only diagnostic for replacement staging mdsgceocupnlqawyfael.
-- Verify the dashboard project reference independently. Not a binding authorization.
-- Returns counts only: no user identifiers, emails, credentials or tokens.
begin transaction isolation level repeatable read read only;
with expected(email) as (
    values ('pilotroot@bingattban.com'), ('pilotadmin@bingattban.com'),
           ('pilotsupervisor@bingattban.com')
), inventory as (
    select count(*) as auth_count,
           count(*) filter (where e.email is not null) as expected_count,
           count(*) filter (where e.email is null) as unexpected_count,
           count(*) filter (where e.email is not null and
               (u.email_confirmed_at is null or u.deleted_at is not null
                or u.is_anonymous is distinct from false
                or u.banned_until > statement_timestamp())) as ineligible_count,
           count(distinct e.email) as distinct_expected_count
    from auth.users u left join expected e on e.email=u.email
), bindings as (
    select (select count(*) from public.at_memberships) as membership_count,
           (select count(*) from public.at_supervisor_scope) as scope_count
)
select case
           when membership_count <> 0 or scope_count <> 0 then 'BLOCK_EXISTING_BINDINGS'
           when unexpected_count <> 0 then 'BLOCK_UNEXPECTED_AUTH'
           when expected_count <> distinct_expected_count then 'BLOCK_DUPLICATE_AUTH'
           when ineligible_count <> 0 then 'BLOCK_INELIGIBLE_AUTH'
           when distinct_expected_count <> 3 then 'BLOCK_MISSING_PILOT_AUTH'
           else 'AUTH_INVENTORY_READY_ONLY'
       end as status,
       auth_count, expected_count, unexpected_count, ineligible_count,
       membership_count, scope_count
from inventory cross join bindings;
rollback;
