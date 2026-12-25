-- =====================================================================================================
-- CRM (wacrm) - DEVELOPMENT SEED ONLY for the second dev tenant "beta" (Beta Clinic, schema betadata).
-- deploy-crm-db.ps1 runs this only with -DevSeed, only against localhost, and only for the tenant whose uuid
-- is listed for it in the script (see $devSeeds there). It has its own user ids and @beta.example.test emails,
-- because common.users is shared by every tenant and 04_tenant_data_dev.sql (the first tenant) already uses
-- the @acme.example.test ids and emails. Fake contact details only; the dev password is "dev-only-password".
-- Re-running it is harmless (ON CONFLICT DO NOTHING).
-- =====================================================================================================
SET search_path TO common, public;

-- Users (common schema). Ids and emails are unique across tenants: nothing here may match 04_tenant_data_dev.sql.
INSERT INTO common.users (id, tenant_id, name, email, phone_e164, password_hash, role, active) VALUES
    ('a2000000-0000-4000-8000-000000000001', '__TENANT_ID__', 'Beta Manager', 'manager@beta.example.test', '+919911000001',
        crypt('dev-only-password', gen_salt('bf', 10)), 'MANAGER', true),
    ('a2000000-0000-4000-8000-000000000011', '__TENANT_ID__', 'Neel Rep', 'neel@beta.example.test', '+919911000011',
        crypt('dev-only-password', gen_salt('bf', 10)), 'REP', true),
    ('a2000000-0000-4000-8000-000000000012', '__TENANT_ID__', 'Sana Rep', 'sana@beta.example.test', '+919911000012',
        crypt('dev-only-password', gen_salt('bf', 10)), 'REP', true)
ON CONFLICT (id) DO NOTHING;

-- Skills (tenant schema)
INSERT INTO __TENANT_SCHEMA__.skill (id, tenant_id, type, code, label) VALUES
    ('b2000000-0000-4000-8000-000000000001', '__TENANT_ID__', 'LANGUAGE', 'en', 'English'),
    ('b2000000-0000-4000-8000-000000000002', '__TENANT_ID__', 'LANGUAGE', 'hi', 'Hindi'),
    ('b2000000-0000-4000-8000-000000000011', '__TENANT_ID__', 'PRODUCT', 'service-x', 'Service X'),
    ('b2000000-0000-4000-8000-000000000012', '__TENANT_ID__', 'PRODUCT', 'general-physician', 'General physician')
ON CONFLICT (type, code) DO NOTHING;

-- Rep profiles
INSERT INTO __TENANT_SCHEMA__.rep_profile (user_id, tenant_id, max_active_leads, max_new_per_hour, weight, status) VALUES
    ('a2000000-0000-4000-8000-000000000011', '__TENANT_ID__', 20, 6, 1.00, 'ONLINE'),
    ('a2000000-0000-4000-8000-000000000012', '__TENANT_ID__', 25, 6, 1.20, 'ONLINE')
ON CONFLICT (user_id) DO NOTHING;

-- Skills per rep
INSERT INTO __TENANT_SCHEMA__.rep_skill (user_id, skill_id, tenant_id) VALUES
    ('a2000000-0000-4000-8000-000000000011', 'b2000000-0000-4000-8000-000000000001', '__TENANT_ID__'),
    ('a2000000-0000-4000-8000-000000000011', 'b2000000-0000-4000-8000-000000000011', '__TENANT_ID__'),
    ('a2000000-0000-4000-8000-000000000012', 'b2000000-0000-4000-8000-000000000002', '__TENANT_ID__'),
    ('a2000000-0000-4000-8000-000000000012', 'b2000000-0000-4000-8000-000000000001', '__TENANT_ID__')
ON CONFLICT (user_id, skill_id) DO NOTHING;

-- Shifts: Monday to Saturday, 10:00 to 18:00 IST
INSERT INTO __TENANT_SCHEMA__.rep_shift (tenant_id, user_id, day_of_week, start_time, end_time)
SELECT '__TENANT_ID__', u.user_id, d.dow, time '10:00', time '18:00'
FROM (VALUES ('a2000000-0000-4000-8000-000000000011'::uuid), ('a2000000-0000-4000-8000-000000000012'::uuid)) AS u(user_id)
CROSS JOIN generate_series(1, 6) AS d(dow)
WHERE NOT EXISTS (SELECT 1 FROM __TENANT_SCHEMA__.rep_shift s WHERE s.user_id = u.user_id);

-- One doctor for appointment booking: Mon-Sat, 10:00 to 13:00 and 14:00 to 18:00, 15-minute slots
INSERT INTO __TENANT_SCHEMA__.doctor (id, tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) VALUES
    ('c2000000-0000-4000-8000-000000000001', '__TENANT_ID__', 'Dr Neha Rao', 'General physician', '{en,hi}', 15, 400.00, true,
     (SELECT id FROM __TENANT_SCHEMA__.branch WHERE code = 'MAIN'))
ON CONFLICT (id) DO NOTHING;

INSERT INTO __TENANT_SCHEMA__.doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time)
SELECT '__TENANT_ID__', d.id, dow.n, b.st, b.en
FROM __TENANT_SCHEMA__.doctor d
CROSS JOIN generate_series(1, 6) AS dow(n)
CROSS JOIN (VALUES (time '10:00', time '13:00'), (time '14:00', time '18:00')) AS b(st, en)
WHERE d.id = 'c2000000-0000-4000-8000-000000000001'
  AND NOT EXISTS (SELECT 1 FROM __TENANT_SCHEMA__.doctor_schedule s WHERE s.doctor_id = d.id);

-- Branches: every beta user works at the tenant's first branch (the MAIN row that 03_tenant_schema.sql creates)
INSERT INTO __TENANT_SCHEMA__.user_branch (user_id, branch_id, tenant_id)
SELECT u.id, '22222222-0000-4000-8000-000000000001', '__TENANT_ID__'
FROM common.users u WHERE u.tenant_id = '__TENANT_ID__' AND u.email LIKE '%@beta.example.test'
ON CONFLICT DO NOTHING;

-- ===== Tenant addresses (docs/plans/25-multi-domain.md): the beta dev tenant is reached at beta.localhost =====
INSERT INTO common.tenant_domain (domain, tenant_id, is_primary, note) VALUES ('beta.localhost', '__TENANT_ID__', true, 'dev seed')
ON CONFLICT (domain) DO NOTHING;
