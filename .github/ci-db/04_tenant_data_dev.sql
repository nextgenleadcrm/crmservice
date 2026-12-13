-- =====================================================================================================
-- CRM (wacrm) - DEVELOPMENT SEED ONLY. deploy-crm-db.ps1 runs this only with -DevSeed, and only against
-- localhost. It creates a manager and four reps with different capacities, shifts and skills, all with fake
-- contact details (example.test, +91 99000 0000x). The dev password is "dev-only-password"; never seed a production tenant with it.
-- Re-running it is harmless (ON CONFLICT DO NOTHING).
-- =====================================================================================================
SET search_path TO common, public;

-- Users (common schema). Passwords use bcrypt ($2a$), which Spring's BCryptPasswordEncoder accepts.
INSERT INTO common.users (id, tenant_id, name, email, phone_e164, password_hash, role, active) VALUES
    ('a1000000-0000-4000-8000-000000000001', '__TENANT_ID__', 'Asha Manager', 'manager@acme.example.test', '+919900000001',
        crypt('dev-only-password', gen_salt('bf', 10)), 'MANAGER', true),
    ('a1000000-0000-4000-8000-000000000011', '__TENANT_ID__', 'Ravi Rep', 'ravi@acme.example.test', '+919900000011',
        crypt('dev-only-password', gen_salt('bf', 10)), 'REP', true),
    ('a1000000-0000-4000-8000-000000000012', '__TENANT_ID__', 'Meena Rep', 'meena@acme.example.test', '+919900000012',
        crypt('dev-only-password', gen_salt('bf', 10)), 'REP', true),
    ('a1000000-0000-4000-8000-000000000013', '__TENANT_ID__', 'Kiran Rep', 'kiran@acme.example.test', '+919900000013',
        crypt('dev-only-password', gen_salt('bf', 10)), 'REP', true),
    ('a1000000-0000-4000-8000-000000000014', '__TENANT_ID__', 'Divya Rep', 'divya@acme.example.test', '+919900000014',
        crypt('dev-only-password', gen_salt('bf', 10)), 'REP', true)
ON CONFLICT (id) DO NOTHING;

-- Skills (tenant schema)
INSERT INTO __TENANT_SCHEMA__.skill (id, tenant_id, type, code, label) VALUES
    ('b1000000-0000-4000-8000-000000000001', '__TENANT_ID__', 'LANGUAGE', 'en', 'English'),
    ('b1000000-0000-4000-8000-000000000002', '__TENANT_ID__', 'LANGUAGE', 'hi', 'Hindi'),
    ('b1000000-0000-4000-8000-000000000011', '__TENANT_ID__', 'PRODUCT', 'product-a', 'Product A'),
    ('b1000000-0000-4000-8000-000000000012', '__TENANT_ID__', 'PRODUCT', 'product-b', 'Product B'),
    -- The specialities of the seeded doctors, as products: a doctor is offered for a product whose code is the speciality's code
    ('b1000000-0000-4000-8000-000000000013', '__TENANT_ID__', 'PRODUCT', 'general-physician', 'General physician'),
    ('b1000000-0000-4000-8000-000000000014', '__TENANT_ID__', 'PRODUCT', 'dermatologist', 'Dermatologist')
ON CONFLICT (type, code) DO NOTHING;

-- Rep profiles: capacity and weight (defaults from docs/plans/03-data-model.md, varied on purpose)
INSERT INTO __TENANT_SCHEMA__.rep_profile (user_id, tenant_id, max_active_leads, max_new_per_hour, weight, status) VALUES
    ('a1000000-0000-4000-8000-000000000011', '__TENANT_ID__', 30,  8,  1.00, 'ONLINE'),
    ('a1000000-0000-4000-8000-000000000012', '__TENANT_ID__', 20,  5,  1.00, 'ONLINE'),
    ('a1000000-0000-4000-8000-000000000013', '__TENANT_ID__', 40, 10,  1.50, 'ONLINE'),
    ('a1000000-0000-4000-8000-000000000014', '__TENANT_ID__', 15,  6,  0.80, 'ONLINE')
ON CONFLICT (user_id) DO NOTHING;

-- Skills per rep
INSERT INTO __TENANT_SCHEMA__.rep_skill (user_id, skill_id, tenant_id) VALUES
    ('a1000000-0000-4000-8000-000000000011', 'b1000000-0000-4000-8000-000000000001', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000011', 'b1000000-0000-4000-8000-000000000011', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000012', 'b1000000-0000-4000-8000-000000000002', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000012', 'b1000000-0000-4000-8000-000000000012', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000013', 'b1000000-0000-4000-8000-000000000001', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000013', 'b1000000-0000-4000-8000-000000000002', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000013', 'b1000000-0000-4000-8000-000000000011', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000014', 'b1000000-0000-4000-8000-000000000001', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000014', 'b1000000-0000-4000-8000-000000000012', '__TENANT_ID__')
ON CONFLICT (user_id, skill_id) DO NOTHING;

-- Shifts: Monday to Saturday, 10:00 to 19:00 IST (business hours from the plan's assumptions)
INSERT INTO __TENANT_SCHEMA__.rep_shift (tenant_id, user_id, day_of_week, start_time, end_time)
SELECT '__TENANT_ID__', u.user_id, d.dow, time '10:00', time '19:00'
FROM (VALUES ('a1000000-0000-4000-8000-000000000011'::uuid), ('a1000000-0000-4000-8000-000000000012'::uuid),
             ('a1000000-0000-4000-8000-000000000013'::uuid), ('a1000000-0000-4000-8000-000000000014'::uuid)) AS u(user_id)
CROSS JOIN generate_series(1, 6) AS d(dow)
WHERE NOT EXISTS (SELECT 1 FROM __TENANT_SCHEMA__.rep_shift s WHERE s.user_id = u.user_id);

-- ===== QA team accounts (docs/qa-test-accounts.md) =====
-- One account per role, kept apart from the dev accounts above so QA runs don't collide with development.
-- Local and test databases only (-DevSeed refuses any host but localhost). QA test password: Password@123
INSERT INTO common.users (id, tenant_id, name, email, phone_e164, password_hash, role, active) VALUES
    ('a1000000-0000-4000-8000-000000000091', '__TENANT_ID__', 'QA Rep One', 'rep1@test', '+919900000091',
        crypt('Password@123', gen_salt('bf', 10)), 'REP', true),
    ('a1000000-0000-4000-8000-000000000092', '__TENANT_ID__', 'QA Rep Two', 'rep2@test', '+919900000092',
        crypt('Password@123', gen_salt('bf', 10)), 'REP', true),
    ('a1000000-0000-4000-8000-000000000093', '__TENANT_ID__', 'QA Manager', 'manager@test', '+919900000093',
        crypt('Password@123', gen_salt('bf', 10)), 'MANAGER', true),
    ('a1000000-0000-4000-8000-000000000094', '__TENANT_ID__', 'QA Admin', 'admin@test', '+919900000094',
        crypt('Password@123', gen_salt('bf', 10)), 'ADMIN', true)
ON CONFLICT (id) DO UPDATE SET
    email = EXCLUDED.email,
    password_hash = EXCLUDED.password_hash,
    name = EXCLUDED.name,
    role = EXCLUDED.role,
    active = EXCLUDED.active;

-- QA reps start OFFLINE, so they receive leads only when a tester sets them Online.
INSERT INTO __TENANT_SCHEMA__.rep_profile (user_id, tenant_id, max_active_leads, max_new_per_hour, weight, status) VALUES
    ('a1000000-0000-4000-8000-000000000091', '__TENANT_ID__', 10, 5, 1.00, 'OFFLINE'),
    ('a1000000-0000-4000-8000-000000000092', '__TENANT_ID__', 10, 5, 1.00, 'OFFLINE')
ON CONFLICT (user_id) DO NOTHING;

-- QA Rep One: English + Product A. QA Rep Two: Hindi + Product B (to test skill matching).
INSERT INTO __TENANT_SCHEMA__.rep_skill (user_id, skill_id, tenant_id) VALUES
    ('a1000000-0000-4000-8000-000000000091', 'b1000000-0000-4000-8000-000000000001', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000091', 'b1000000-0000-4000-8000-000000000011', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000092', 'b1000000-0000-4000-8000-000000000002', '__TENANT_ID__'),
    ('a1000000-0000-4000-8000-000000000092', 'b1000000-0000-4000-8000-000000000012', '__TENANT_ID__')
ON CONFLICT (user_id, skill_id) DO NOTHING;

INSERT INTO __TENANT_SCHEMA__.rep_shift (tenant_id, user_id, day_of_week, start_time, end_time)
SELECT '__TENANT_ID__', u.user_id, d.dow, time '10:00', time '19:00'
FROM (VALUES ('a1000000-0000-4000-8000-000000000091'::uuid), ('a1000000-0000-4000-8000-000000000092'::uuid)) AS u(user_id)
CROSS JOIN generate_series(1, 6) AS d(dow)
WHERE NOT EXISTS (SELECT 1 FROM __TENANT_SCHEMA__.rep_shift s WHERE s.user_id = u.user_id);

-- Doctors for appointment booking (docs/plans/08-appointment-booking.md). Fake names; hours Mon-Sat, 15-minute slots.
INSERT INTO __TENANT_SCHEMA__.doctor (id, tenant_id, name, speciality, languages, slot_minutes, fee, active, branch_id) VALUES
    ('c1000000-0000-4000-8000-000000000001', '__TENANT_ID__', 'Dr Anjali Mehta', 'General physician', '{en,hi}', 15, 500.00, true,
     (SELECT id FROM __TENANT_SCHEMA__.branch WHERE code = 'MAIN')),
    ('c1000000-0000-4000-8000-000000000002', '__TENANT_ID__', 'Dr Rakesh Iyer', 'Dermatologist', '{en}', 15, 800.00, true,
     (SELECT id FROM __TENANT_SCHEMA__.branch WHERE code = 'MAIN'))
ON CONFLICT (id) DO NOTHING;

INSERT INTO __TENANT_SCHEMA__.doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time)
SELECT '__TENANT_ID__', d.id, dow.n, b.st, b.en
FROM __TENANT_SCHEMA__.doctor d
CROSS JOIN generate_series(1, 6) AS dow(n)
CROSS JOIN (VALUES (time '10:00', time '13:00'), (time '16:00', time '19:00')) AS b(st, en)
WHERE d.id = 'c1000000-0000-4000-8000-000000000001'
  AND NOT EXISTS (SELECT 1 FROM __TENANT_SCHEMA__.doctor_schedule s WHERE s.doctor_id = d.id);

INSERT INTO __TENANT_SCHEMA__.doctor_schedule (tenant_id, doctor_id, day_of_week, start_time, end_time)
SELECT '__TENANT_ID__', d.id, dow.n, time '11:00', time '17:00'
FROM __TENANT_SCHEMA__.doctor d
CROSS JOIN (VALUES (1), (3), (5)) AS dow(n)
WHERE d.id = 'c1000000-0000-4000-8000-000000000002'
  AND NOT EXISTS (SELECT 1 FROM __TENANT_SCHEMA__.doctor_schedule s WHERE s.doctor_id = d.id);

-- ===== Branches (docs/plans/10-multiple-numbers.md): every dev and QA user works at the first branch =====
INSERT INTO __TENANT_SCHEMA__.user_branch (user_id, branch_id, tenant_id)
SELECT u.id, '22222222-0000-4000-8000-000000000001', '__TENANT_ID__'
FROM common.users u WHERE u.tenant_id = '__TENANT_ID__'
ON CONFLICT DO NOTHING;

-- ===== Tenant addresses (docs/plans/25-multi-domain.md): the dev tenant is reached at acme.localhost =====
INSERT INTO common.tenant_domain (domain, tenant_id, is_primary, note) VALUES ('acme.localhost', '__TENANT_ID__', true, 'dev seed')
ON CONFLICT (domain) DO NOTHING;
