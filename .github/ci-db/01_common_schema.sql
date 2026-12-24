-- =====================================================================================================
-- CRM (wacrm) - common schema. Run by deploy-crm-db.ps1 before anything else.
-- Copied DDL from School ERP's database/master/01_common_schema.sql (tenant_schemas, scheduled_job_lock),
-- then the CRM's own tables. Run once per database; the deploy script never drops anything.

-- pgcrypto: crypt() and gen_salt() for the development seed (master/04)
CREATE EXTENSION IF NOT EXISTS pgcrypto;
-- btree_gist: the no-overlap constraint on appointments (installed in public, so tenant schemas can use it)
CREATE EXTENSION IF NOT EXISTS btree_gist SCHEMA public;
-- =====================================================================================================
CREATE SCHEMA IF NOT EXISTS common;

-- Copy from School ERP's database/master/01_common_schema.sql:
--   common.tenant_schemas      (tenant_id, schema_name, status, created_at, activated_at)
--   common.scheduled_job_lock  (used by ms-core JobLock)

-- ===== auth =====
CREATE TABLE common.users (
    id             uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id      varchar(100) NOT NULL,
    name           text         NOT NULL,
    email          text         NOT NULL UNIQUE,
    phone_e164     text         UNIQUE,                 -- rep's mobile, used by Exotel to ring
    password_hash  text         NOT NULL,               -- BCrypt
    role           text         NOT NULL CHECK (role IN ('REP','MANAGER','ADMIN')),
    active         boolean      NOT NULL DEFAULT true,
    photo_key      text,                                -- profile photo in the file store (ms-core FileUploads)
    must_change_password      boolean     NOT NULL DEFAULT false,  -- signed in with a temporary password: choose a new one first
    temp_password_expires_at  timestamptz,                         -- when a temporary password stops working
    token_version             int         NOT NULL DEFAULT 0,      -- a reset or deactivation bumps it: older tokens are refused
    last_login_at             timestamptz,
    theme                     varchar(20) NOT NULL DEFAULT 'system'  -- the web app's look (docs/plans/13-themes.md)
                              CHECK (theme IN ('system','teal','cosmic-light','raghavan')),
    created_at     timestamptz  NOT NULL DEFAULT now()
);

-- The user log (user_audit) is in each tenant's schema (03_tenant_schema.sql, docs/plans/18-second-tenant.md, S6):
-- databases from before release 2.3 keep common.user_audit as a backup.

-- ===== forgot password: a 6-digit code sent on WhatsApp (only its BCrypt hash is stored; plan 12, Phase 3) =====
CREATE TABLE common.password_recovery (
    id           uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      uuid         NOT NULL REFERENCES common.users(id) ON DELETE CASCADE,
    tenant_id    varchar(100) NOT NULL,
    code_hash    text         NOT NULL,
    attempts     int          NOT NULL DEFAULT 0,
    expires_at   timestamptz  NOT NULL,
    consumed_at  timestamptz,
    created_at   timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_password_recovery_user ON common.password_recovery(user_id, created_at);

-- ===== the mobile app's sessions (docs/plans/32-mobile-app.md, 5.1) =====
-- In common because a refresh is read before the tenant is known, and a push token must be unique across tenants.
CREATE TABLE common.mobile_session (
    id                  uuid         PRIMARY KEY DEFAULT gen_random_uuid(),   -- the "sid" claim of its access tokens
    user_id             uuid         NOT NULL REFERENCES common.users(id) ON DELETE CASCADE,
    tenant_id           varchar(100) NOT NULL,
    refresh_hash        text         NOT NULL,                 -- SHA-256 of the refresh token in use; the token itself is never stored
    previous_hash       text,                                  -- the token before it, still accepted for a minute after rotated_at
    rotated_at          timestamptz,
    token_version       int          NOT NULL,                 -- common.users.token_version when issued: a reset or deactivation ends the session
    platform            text         NOT NULL CONSTRAINT mobile_session_platform_check CHECK (platform IN ('ANDROID', 'IOS')),
    device_name         text,
    app_version         text,
    push_token          text,                                  -- Expo push token; one phone belongs to one session, across all tenants
    push_token_at       timestamptz,
    created_at          timestamptz  NOT NULL DEFAULT now(),
    last_used_at        timestamptz  NOT NULL DEFAULT now(),
    expires_at          timestamptz  NOT NULL,                 -- moves on with each refresh
    revoked_at          timestamptz
);
CREATE UNIQUE INDEX ux_mobile_session_refresh ON common.mobile_session(refresh_hash);
CREATE INDEX ix_mobile_session_previous ON common.mobile_session(previous_hash) WHERE previous_hash IS NOT NULL;
CREATE UNIQUE INDEX ux_mobile_session_push ON common.mobile_session(push_token) WHERE push_token IS NOT NULL;
CREATE INDEX ix_mobile_session_user ON common.mobile_session(tenant_id, user_id);

-- ===== channel: which tenant a number belongs to (webhooks carry no token) =====
CREATE TABLE common.channel_number (
    provider     text         NOT NULL CHECK (provider IN ('WHATSAPP','EXOTEL')),
    external_id  text         NOT NULL,   -- WhatsApp phone_number_id, or the ExoPhone in E.164
    tenant_id    varchar(100) NOT NULL,
    label        text,
    -- A WhatsApp number's Business Account. A template status webhook names only the account, so the tenant is found here
    -- (it replaced common.waba_tenant, release 2.4). One account belongs to one tenant: WhatsAppNumberService refuses another.
    waba_id      text,
    PRIMARY KEY (provider, external_id)
);
CREATE INDEX ix_channel_number_waba ON common.channel_number(waba_id) WHERE waba_id IS NOT NULL;
-- Whose Meta app signs this number's events (docs/plans/23-whatsapp-embedded-signup.md, §3): TENANT = the tenant's own app
-- (its channel_secret), PLATFORM = the platform app of Embedded Signup (META_APP_SECRET). Existing numbers stay TENANT.
ALTER TABLE common.channel_number ADD COLUMN IF NOT EXISTS meta_app text NOT NULL DEFAULT 'TENANT';
ALTER TABLE common.channel_number DROP CONSTRAINT IF EXISTS channel_number_meta_app_check;
ALTER TABLE common.channel_number ADD CONSTRAINT channel_number_meta_app_check CHECK (meta_app IN ('TENANT','PLATFORM'));

-- Tenant registry read by ms-core (TenancyRoutingFilter / TenantSchemaResolver). Copied from School ERP.
CREATE TABLE IF NOT EXISTS common.tenant_schemas (
    tenant_id    character varying(100) NOT NULL,
    schema_name  character varying(63)  NOT NULL,
    status       character varying(20)  NOT NULL,
    created_at   timestamp with time zone NOT NULL DEFAULT now(),
    activated_at timestamp with time zone,
    display_name varchar(120),
    CONSTRAINT tenant_schemas_pkey PRIMARY KEY (tenant_id),
    CONSTRAINT tenant_schemas_schema_name_key UNIQUE (schema_name),
    -- crmservice loads these rows into its router every 30 seconds (kvs.tenancy.registry=db, docs/plans/18-second-tenant.md,
    -- S3). ms-core refuses the WHOLE load when one row is malformed, so a bad row would stop every later tenant from being
    -- routed. The database refuses such a row instead: a plain schema name (ms-core's own rule) that is not common, public or
    -- a system schema, and a lower-case tenant id (ms-core lower-cases it; common.users.tenant_id is matched as written).
    CONSTRAINT tenant_schemas_tenant_id_lower_check CHECK (tenant_id = lower(tenant_id)),
    CONSTRAINT tenant_schemas_schema_name_check CHECK (
        schema_name ~ '^[a-z][a-z0-9_]{0,62}$' AND schema_name NOT IN ('common', 'public', 'information_schema') AND schema_name !~ '^pg_')
);

-- Whether a tenant is paused. ms-core's registry reads this table every 30 seconds (select tenant_id from common.tenants
-- where status = 'SUSPENDED'); it reads no other column. A SUSPENDED tenant gets 403 TENANT_SUSPENDED on every request, its
-- scheduled jobs don't run, and its webhooks are refused (its app secret is not used). Nothing is deleted. To pause or resume:
--   UPDATE common.tenants SET status = 'SUSPENDED', status_note = 'unpaid invoice', status_changed_at = now() WHERE tenant_id = '<uuid>';
-- Paused is not the same as common.tenant_schemas.status: a paused tenant keeps its ACTIVE registry row, so apply-release.ps1
-- still brings its schema up to date. Every tenant has a row (02_common_data.sql makes it); a tenant with no row is not paused.
CREATE TABLE IF NOT EXISTS common.tenants (
    tenant_id         varchar(100) NOT NULL,
    status            varchar(20)  NOT NULL DEFAULT 'ACTIVE',
    status_note       text,
    status_changed_at timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT tenants_pkey PRIMARY KEY (tenant_id),
    CONSTRAINT tenants_tenant_id_fkey FOREIGN KEY (tenant_id) REFERENCES common.tenant_schemas(tenant_id) ON DELETE CASCADE,
    CONSTRAINT tenants_status_check CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

-- Which tenant a web address belongs to (docs/plans/25-multi-domain.md). Read before the tenant is known: by Caddy's
-- certificate check (/api/v1/auth/tls-allowed), by the sign-in page and by sign-in. One domain belongs to one tenant.
-- Rows are made by database/ops/tenant-domain/tenant-domain.ps1 (phase 2 of plan 25), never by a release script (they are tenant data).
CREATE TABLE IF NOT EXISTS common.tenant_domain (
    domain      varchar(253) NOT NULL,
    tenant_id   varchar(100) NOT NULL,
    is_primary  boolean      NOT NULL DEFAULT false,   -- links are built from the tenant's primary domain
    status      varchar(20)  NOT NULL DEFAULT 'ACTIVE',
    created_at  timestamptz  NOT NULL DEFAULT now(),
    removed_at  timestamptz,
    note        text,
    CONSTRAINT tenant_domain_pkey PRIMARY KEY (domain),
    CONSTRAINT tenant_domain_tenant_fkey FOREIGN KEY (tenant_id) REFERENCES common.tenant_schemas(tenant_id) ON DELETE CASCADE,
    CONSTRAINT tenant_domain_status_check CHECK (status IN ('ACTIVE', 'REMOVED')),
    -- lower case, no trailing dot, no IP address, no wildcard
    CONSTRAINT tenant_domain_name_check CHECK (domain ~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$')
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_tenant_domain_primary
    ON common.tenant_domain (tenant_id) WHERE is_primary AND status = 'ACTIVE';

-- Scheduled jobs run once across instances (ms-core JobLock). Copied from School ERP.
CREATE TABLE IF NOT EXISTS common.scheduled_job_lock (
    job_name   character varying(100) NOT NULL,
    lock_until timestamp(6) with time zone NOT NULL,
    locked_at  timestamp(6) with time zone NOT NULL,
    locked_by  character varying(255) NOT NULL,
    CONSTRAINT scheduled_job_lock_pkey PRIMARY KEY (job_name)
);

-- ===== channel settings: the Meta app and Exotel secrets (encrypted; see docs/plans/09-channel-settings.md) =====
-- These now live in each tenant's schema (table channel_secret in 03_tenant_schema.sql), so one tenant's admin can't change
-- another's values (docs/plans/18-second-tenant.md, B1). Databases from before release 2.3 still have common.channel_secret
-- as a backup of the copied rows; a later release drops it.

-- ===== platform settings: values that are one for the whole service, not a tenant's choice =====
-- Today only public_url, the address the webhook and Exotel URLs are built from. Tenant admins can read it but not change it:
-- it is set from CRM_PUBLIC_URL, or by the operator with psql (docs/plans/18-second-tenant.md, B2). The billing switches that
-- used to share this table (common.channel_setting) are per tenant now: table tenant_setting in 03_tenant_schema.sql.
-- Databases from before release 2.3 still have common.channel_setting as a backup of the copied rows; a later release drops it.
CREATE TABLE common.platform_setting (
    name        text        PRIMARY KEY CHECK (name IN ('public_url')),
    value       text        NOT NULL,
    updated_by  uuid,                          -- the user who last changed it, when known; the operator's psql leaves it empty
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- common.waba_tenant (WhatsApp Business Account -> tenant) is gone: the account is common.channel_number.waba_id (release 2.4).
-- Databases from before release 2.4 still have the table as a backup; a later release drops it.

-- ===== which release scripts ran on which schema (database/migrations/apply-release.ps1; docs/plans/18-second-tenant.md, S1) =====
-- A script that touches a tenant schema is recorded once per schema; one that touches only common is recorded as 'common'.
-- A schema built from this master file already has every change in the release folders, so deploy-crm-db.ps1 and
-- onboard-tenant.ps1 record those scripts here when they build it; apply-release.ps1 then runs only later releases.
CREATE TABLE IF NOT EXISTS common.schema_migration (
    schema_name text        NOT NULL,   -- a tenant schema, or 'common'
    script      text        NOT NULL,   -- 'release-2.3/2026-12-13-channel-secret-tenant-schema.sql'
    applied_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (schema_name, script)
);
