# CI test database scripts

These four scripts build the `wacrm_test` database in `.github/workflows/ci-cd.yml`. They are **copies** of
`database/master/` in the crm repo (the same file names), so they must be copied again whenever the crm repo's master
changes:

```bash
# from a crm checkout next to this repo
for f in 01_common_schema 02_common_data 03_tenant_schema 04_tenant_data_dev; do
  cp ../database/master/$f.sql .github/ci-db/$f.sql
done
```

- The scripts keep their `__TENANT_ID__`, `__TENANT_SCHEMA__` and `__TENANT_NAME__` placeholders. The workflow replaces
  them with the dev tenant (acme, schema `acmedata`, display name `Raghavan Naturopathy`, as `deploy-crm-db.ps1` does).
- The workflow also copies them to `../database/master/`, where `TenantRegistryIT` and `TwoTenantIsolationIT` read
  `03_tenant_schema.sql` to build a second tenant's schema.
- A stale copy shows up as a red "Run Tests" job: a missing table or column, or a tenant list that does not match
  `KVS_TENANCY_SCHEMA_MAP` (`TenancyRegistryGuard` then refuses to start and every context test fails).
