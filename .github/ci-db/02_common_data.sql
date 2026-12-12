-- =====================================================================================================
-- CRM (wacrm) - shared rows: one tenant's row in the registry. Re-running it is harmless (ON CONFLICT DO NOTHING).
--
-- Run once per tenant, by deploy-crm-db.ps1 or database/ops/onboard-tenant/onboard-tenant.ps1, which replace:
--   __TENANT_ID__      the tenant uuid
--   __TENANT_SCHEMA__  its schema name, e.g. acmedata (it must be the schema 03_tenant_schema.sql creates)
--   __TENANT_NAME__    its display name, shown on the sign-in page (single quotes already doubled by the script)
-- No tenant's name, uuid or schema is written in this file: a database holds exactly the tenants it was built with.
-- Channel numbers (common.channel_number) are added in Settings once the Meta phone_number_id and the ExoPhone are known.
-- =====================================================================================================
INSERT INTO common.tenant_schemas (tenant_id, schema_name, status, activated_at, display_name)
VALUES ('__TENANT_ID__', '__TENANT_SCHEMA__', 'ACTIVE', now(), '__TENANT_NAME__')
ON CONFLICT (tenant_id) DO NOTHING;

-- Not paused (common.tenants, see 01_common_schema.sql)
INSERT INTO common.tenants (tenant_id) VALUES ('__TENANT_ID__')
ON CONFLICT (tenant_id) DO NOTHING;
