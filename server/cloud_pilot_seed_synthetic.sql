-- Dedicated empty synthetic staging only; never run on production.
begin;
lock table public.at_organizations, public.at_shifts, public.at_employees, public.at_memberships in share row exclusive mode;
do $pilot$
declare primary_org uuid; foreign_org uuid; primary_shift uuid; foreign_shift uuid;
begin
    if exists(select 1 from auth.users) or exists(select 1 from public.at_organizations)
       or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) then
        raise exception 'synthetic fixture requires dedicated empty staging';
    end if;
    insert into public.at_organizations(name) values ('ALTAMAM-PILOT-PRIMARY') returning id into primary_org;
    insert into public.at_organizations(name) values ('ALTAMAM-PILOT-FOREIGN') returning id into foreign_org;
    insert into public.at_shifts(organization_id,name) values(primary_org,'PILOT-SHIFT') returning id into primary_shift;
    insert into public.at_shifts(organization_id,name) values(foreign_org,'PILOT-SHIFT') returning id into foreign_shift;
    insert into public.at_employees(organization_id,employee_code,full_name,rank,shift_id,joined_date) values
        (primary_org,'PILOT-SUP','Synthetic supervisor','TEST',primary_shift,date '2026-12-01'),
        (primary_org,'PILOT-ALLOW','Synthetic allowed employee','TEST',primary_shift,date '2026-12-01'),
        (primary_org,'PILOT-DENY','Synthetic denied employee','TEST',primary_shift,date '2026-12-01'),
        (foreign_org,'PILOT-FOREIGN','Synthetic foreign employee','TEST',foreign_shift,date '2026-12-01');
    if (select count(*) from public.at_organizations)<>2 or (select count(*) from public.at_employees)<>4
       or (select count(*) from public.at_employee_code_registry)<>4 then
        raise exception 'synthetic fixture count mismatch';
    end if;
end $pilot$;
commit;
