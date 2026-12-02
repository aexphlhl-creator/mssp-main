# MSP_V2 — pointer memory (onboarding)

Do not duplicate project knowledge here; it lives in the repo:
- `CLAUDE.md` (repo root): working rules, token rules, git/build commands, project code rules.
- `docs/HUONG_DAN_CODEBASE.md` (Vietnamese): architecture, request flow (JWT → TenantContext → @PreAuthorize/@entitlement → Hibernate @TenantId), Zabbix flow, module map, migrations, uncommitted change groups, known issues.

Quick facts:
- Backend: Spring Boot modular monolith in `backend/` (modules: common, auth, subscription, integration-core, monitoring, ticketing, security, backup, reporting (empty), application). Entry: `application` module, migrations in `backend/application/src/main/resources/db/migration` (latest V35).
- Frontend: React/Vite/TS in `frontend/src`; single axios instance `src/api/axios.ts`; auth/features in `src/store/authStore.ts`.
- Only Zabbix is a real provider (`backend/monitoring/.../provider/ZabbixClient.java`, `ZabbixMonitoringProvider.java`, sync in `service/MonitoringSyncService.java`).
