# Commvault Provider Integration Documentation

## Overview
**Provider Name**: Commvault Complete Data Protection  
**Category**: Backup & Recovery  
**Integration Status**: Phase 1 connection check and Phase 2 client discovery verified against the Customer Managed lab; read-only subclient discovery ready for lab verification.  

Commvault provides enterprise-grade data protection, backup, recovery, and cloud data management. This documentation defines the API integration contract for the MSP SaaS Platform.

---

## 1. Authentication
* **Authentication Method**: Customer Managed token authentication. Login returns a token used in the `Authtoken` header.
* **Token Request Endpoint**: `POST /commandcenter/api/Login` for a host-only base URL. An explicitly configured `/webconsole/api` root is also supported.
* **Token Lifetime**: Login defaults to 30 minutes. The client refreshes its cached token after 28 minutes or retries once after a 401 response.
* **Header Structure**:
  ```http
  Authtoken: QSDK_TOKEN_STRING
  Accept: application/json
  Content-Type: application/json
  ```

### Authentication Sample Request & Response
**Request**:
```http
POST /webconsole/api/Login HTTP/1.1
Host: commvault.example.com
Accept: application/json
Content-Type: application/json

{
  "username": "msp_admin",
  "password": "BASE64_ENCODED_PASSWORD"
}
```

**Response**:
```json
{
  "userName": "msp_admin",
  "token": "QSDK 1234567890abcdef...",
  "userGUID": "99965E43-C535-49F6-900C-2FFE77002549"
}
```

---

## 2. API Version & Base URL
* **API Version**: Customer Managed CommCell REST API.
* **Base URL**: `https://{commvault_host}:{port}/commandcenter` or `https://{commvault_host}:{port}/commandcenter/api`; `/webconsole` variants are also accepted. The client appends `/api` to a Command Center UI URL. A host-only URL defaults to `/commandcenter/api`.
* **Private routing**: An optional Connect IP is saved on the individual provider connection. Only that connection resolves the Base URL hostname to the supplied IP; the URL, Host header, SNI, and TLS hostname verification continue to use the hostname.
* **Private trust**: An optional PEM certificate or CA bundle is saved on the connection and used only for its Commvault HTTP client. The API returns only whether one is configured. With no certificate uploaded, Java's system trust configuration remains the fallback.
* **Credential secret**: JSON `{"username":"...","password":"..."}` with optional `domain`, or the legacy `username:password` format. Store it through the portal's encrypted provider credential manager.
* **Connection test**: A fresh login followed by `GET /Client`. An empty `clientProperties` array is valid; a 403 or malformed response fails the test.

### Customer Managed lab checklist

1. The URL shown in the browser can end in `/commandcenter`; the client adds `/api`. The resulting API path is `/commandcenter/api/Login` and `/commandcenter/api/Client`.
2. If the HTTPS hostname does not resolve from the backend machine, supply the reachable Connect IP in the provider form. Keep the Base URL hostname matching the certificate. The backend machine still needs a network route (for a remote customer, through VPN or a site connector).
3. Synchronize the CommCell VM clock before issuing its HTTPS certificate. The certificate must be valid at the backend machine's current time.
4. Upload the lab server or issuing CA certificate in PEM format to the provider connection. TLS chain and hostname verification remain enabled. A legacy Java truststore still works for connections without an uploaded certificate.
5. Restart the backend after rebuilding the `backup` module. A running Java process retains the old adapter classes.

### Phase 2, step 1: review clients before mapping

An MSP admin can use **Discover Clients** on the Commvault connection. The backend calls `GET /Client` and returns only `clientId`, `clientName`, `displayName`, `hostName`, and `clientGuid` from each `clientProperties[].client.clientEntity`. The request verifies the connection belongs to the active tenant before making an outbound call. This is read-only: it does not create MSP devices, backup jobs, or resource mappings. A Commvault client ID is scoped to its provider connection, so later imports must identify resources by both connection ID and external ID.

Endpoint: `GET /api/v1/backup/commvault/connections/{connectionId}/clients` (platform admin or technician).

### Phase 2, step 2: inspect subclients

For each discovered client, **View subclients** calls `GET /Subclient?clientId={clientId}` and shows the subclient ID and name, application, and backup set. The backend confirms that the requested client ID appears in the connection's own `GET /Client` response and validates that each returned subclient belongs to that client. The portal does not import or map anything at this step.

Endpoint: `GET /api/v1/backup/commvault/connections/{connectionId}/clients/{clientId}/subclients` (platform admin or technician). The Commvault response is read from `subClientProperties[].subClientEntity` per the [GET Subclient API](https://documentation.commvault.com/11.40/software/rest_api_get_subclient.html).

---

## 3. Capabilities
The MSP Platform integrates the following Commvault capability modules:
1. **Repositories**: Query storage targets, disk libraries, and cloud storage units.
2. **Backup Jobs**: Retrieve configured subclients, backup sets, and schedules.
3. **Backup Executions**: Fetch job execution status, duration, processed data size, and completion codes.
4. **Alerts & Health Summary**: Monitor active backup alerts, errors, and storage capacity metrics.

---

## 4. Limits & Rate Constraints
* **Rate Limits**: Confirm against the deployed CommCell or its API gateway; no global limit is assumed here.
* **Job Pagination**: `GET /Job` uses `limit` and `offset`; its documented default limit is 100.
* **Timeout**: 10 seconds to connect and 15 seconds to read a response.

---

## 5. Endpoints Registry

| Endpoint Name | HTTP Method | Endpoint Path | Description | Status |
|---|---|---|---|---|
| Authenticate | `POST` | `/Login` | Exchange credentials for session Authtoken | Implemented, lab verified |
| Check read permission | `GET` | `/Client` | Confirm the token can read CommCell clients | Implemented, lab verified |
| Client discovery | `GET` | `/Client` | Review client identities for the tenant's connection | Phase 2 step 1 implemented |
| Subclient discovery | `GET` | `/Subclient?clientId=...` | Review backup subclients of one discovered client | Phase 2 step 2 implemented, lab verification pending |
| Client/subclient mapping | `GET` | `/Client`, hierarchy APIs | Tenant mapping and protected resources | Phase 2 later steps |
| Backup job preview | `GET` | `/Job?clientId=...&completedJobLookupTime=604800&jobCategory=All&jobFilter=backup` | Read-only first page for a discovered client; excludes non-backup operations | Phase 2 step 3 implemented, lab verification pending |
| Backup execution sync | `GET` | `/Job` | Tenant-owned backup jobs and executions in Backup Overview | Manual sync implemented, lab verified |
| Library inventory | `GET` | `/Library`, `/Library/{id}?propertyLevel=20` | One repository per physical library, with status and available space | Manual sync implemented, lab verified |
| Storage policies | `GET` | `/V2/StoragePolicy`, `/V2/StoragePolicy/{id}?propertyLevel=10` | Policy copies, library, MediaAgent and retention | Manual sync implemented, lab verified |
| Console alerts preview | `GET` | `/Alert` | Read-only first page of Console Alerts (live feeds) for a provider connection | Discovery implemented, lab verified |
| SLA and events | `GET` | Relevant report and event APIs | Future phase | Not implemented |

---

## 6. Placeholder API Structures

The examples below are design sketches only. They are not Commvault response contracts and must not be used to implement parsers.

### GET `/Library` (Repositories)
**Response Placeholder**:
```json
{
  "response": [
    {
      "libraryId": 101,
      "libraryName": "Primary-Disk-Library",
      "capacityBytes": 109951162777600,
      "freeSpaceBytes": 43980465111040,
      "status": "ONLINE"
    }
  ]
}
```

### GET `/Subclient` (Backup Jobs)
**Response Placeholder**:
```json
{
  "subclientProperties": [
    {
      "subclientId": 201,
      "subclientName": "SQL-Database-Backup",
      "appName": "SQL Server",
      "clientName": "db-prod-01",
      "isEnabled": true
    }
  ]
}
```

### GET `/Job` (Executions)
**Response Placeholder**:
```json
{
  "jobs": [
    {
      "jobId": 5001,
      "subclientId": 201,
      "jobType": "Full Backup",
      "status": "Completed",
      "startTime": 1723360000,
      "endTime": 1723363600,
      "totalSizeMB": 154200,
      "percentComplete": 100
    }
  ]
}
```

### GET `/Alert` (Console Alerts / Live Feeds)
**Verified Lab Response**:
```json
{
  "totalNoOfAlerts": 9,
  "numberOfNewAlert": 9,
  "feedsList": [
    {
      "severity": 3,
      "alertType": "Job Management - Data Protection",
      "notes": "",
      "escalationLevel": 1,
      "ntNotificationId": 90,
      "jobId": 1026,
      "messageFormatType": 1,
      "alertName": "Data Protection - Wednesday, November 4, 2026 5:14:49 PM",
      "alertcriteria": "Job Activity",
      "liveFeedId": 9,
      "status": 8,
      "detectedTime": {
        "timeValue": "Wed Nov  4 17:23:30 2026",
        "time": 1793787829
      },
      "organization": {
        "companyName": ""
      },
      "client": {
        "clientName": "zabbix-vm",
        "displayName": "zabbix-vm"
      }
    }
  ]
}
```

Key fields verified against the Customer Managed Commvault lab:
* **`liveFeedId`**: Unique identifier for the individual console alert / live feed record.
* **`severity`**: Integer severity level according to official Commvault documentation:
  * `0` = Auto Pick
  * `1` = Critical
  * `2` = Warning
  * `3` = Information  
  *Design for future import phase*: Keep `severity = 0` as Auto Pick / Unspecified; do not automatically downgrade to `INFO`. Proposed mapping: `1` -> `CRITICAL`, `2` -> `WARNING`, `3` -> `INFO`, `0` -> `AUTO_PICK` / `UNSPECIFIED` (or retain raw level / evaluate criteria).
* **`status`**: Commvault Console alert read/unread status flag (`8` = unread, `4` = read).  
  > [!IMPORTANT]
  > Commvault's `status` (read/unread) indicates whether an operator has viewed/dismissed the feed item in the CommCell Console. It **does NOT** represent the MSP Portal's alert lifecycle states (`OPEN`, `ACKNOWLEDGED`, `RESOLVED`). Do not treat unread/read as "active/inactive". Retention periods (e.g. pruning windows) depend on CommCell server-side configuration and cannot be assumed without evidence.
* **`alertcriteria`**: Trigger criteria (e.g. `"Job Activity"`, `"No Data Protection"`, `"Job Succeeded"`, `"Job Succeeded with Errors"`).
* **`jobId`**: Associated backup or system job ID if applicable; `0` or absent for non-job alerts (e.g. Software Updates).
* **`client`**: Contains `clientName` and `displayName`. For some system-level alerts without a target client, `clientId` is `0` or absent.
* **`detectedTime`**: Nested object with `time` (epoch seconds timestamp) and `timeValue` (formatted string).
* **Pagination & Limiting**: Commvault documentation specifies pagination parameters `GET /Alert?pageNo={pageNo}&pageCount={pageCount}`.
  * *Lab verification (lab currently has 9 alerts)*:
    * `pageNo=1&pageCount=3` (and `pageCount=5`) returned `totalNoOfAlerts: 9`, `numberOfNewAlert: 9`, and all 9 items in `feedsList` (`liveFeedId`: `[9, 8, 7, 6, 5, 4, 3, 2, 1]`).
    * `pageNo=2&pageCount=3` (and `pageCount=5`) returned an empty JSON object `{}` (`feedsList` absent).
    * `pageNo=0&pageCount=3` returned the same 9 items.
  * *Verification Status*: **Chưa xác minh (Unverified)** for multi-page pagination. Because the lab only has 9 alerts, it cannot yet be proven whether the Commvault API properly chunks records into subsequent pages when the dataset exceeds `pageCount`, or whether `pageCount` was ignored for small datasets. We do not assert that the API always returns all alerts. The backend enforces safe in-memory capping (`limit`, default 50, max 100) on the preview endpoint.

## Backend Implementation Status

* **Implemented in Phase 1**: Login, short-lived token cache, one retry after HTTP 401, and a fresh-login `GET /Client` connection check. The lab connection reached `CONNECTED` after a real login and client read.
* **Implemented in Phase 2 step 1**: Tenant-checked, read-only client discovery through `GET /Client` with an operator-facing list; verified in the lab.
* **Implemented in Phase 2 step 2**: Read-only subclient discovery for one visible client; verified in the lab.
* **Implemented in Phase 2 step 3**: Read-only backup job preview for a visible client, limited to the first provider page in the last seven days. Non-backup operations and rows for another client are excluded; verified in the lab.
* **Implemented in Phase 2 step 4 & job pagination**: Each customer-managed Commvault connection belongs to one tenant. A platform admin uses **Sync all Commvault clients' jobs**; every client visible to that connection is included without separate selection. The sync paginates through all job execution pages within the 7-day window (`completedJobLookupTime=604800&jobCategory=All&jobFilter=backup&limit=100&offset=...`) using Commvault's `limit` and `offset` API parameters. Progress is calculated based on raw API entries count before filtering `jobType`, and both `"Backup"` and `"1-Touch Backup"` (bare-metal recovery) jobs belonging to the client are included in backup executions. A safety limit of 50 pages per client is enforced. All pages of all clients are fetched into memory before any database write; if an error, safety limit, or incomplete pagination condition is encountered (e.g. empty page, missing `jobs`, or short page when `offset < totalRecordsWithoutPaging`), sync is aborted without partial database imports and failure is recorded on the lease. To handle offset-based shift instability, if `totalRecordsWithoutPaging` changes between pages or duplicate raw job IDs are observed across pages (caused by concurrent job insertions at the top shifting pages and causing job omissions/overlaps), the crawl is classified as unstable and aborted before import, allowing subsequent scheduled sync cycles to retry on a stabilized dataset. The sync creates one portal backup job per client/subclient and imports each Commvault job ID as a backup execution. Repeated syncs update the same records (idempotent). Database migration V52 is required. Verified against the lab.
* **Implemented in the storage step**: A platform admin uses **Sync Storage Policy / Library** on the same connection. The backend reads the [library list](https://documentation.commvault.com/2024e/commcell-console/rest_api_get_library.html), [library details](https://documentation.commvault.com/11.40/software/rest_api_get_library_details.html), [storage policy list](https://documentation.commvault.com/2024e/software/rest_api_get_storage_policy.html), and [storage policy details](https://documentation.commvault.com/2024e/software/rest_api_get_storage_policy_details.html). It stores one repository per library and policy-copy relationships separately, so two policies using one library do not double count storage. `totalCapacity` and `totalFreeSpace` are human-readable values from `magLibSummary`; the portal derives used space as capacity minus free space. That represents library volume occupancy, not backup data size. Cloud/tape capacity or an unreported value stays unknown and displays as “—”. When libraries or storage policies are removed from Commvault, they are marked `active = false` (inactive/offline soft-state) scoped strictly to that connection and tenant without hard-deleting records or breaking backup history/FK references. Inactive pruning is only performed when the provider catalog is fetched completely without warnings; if warnings or partial data are encountered, old records are preserved and the sync is marked incomplete. If a removed object reappears on Commvault, it is reactivated on the same record to maintain idempotency. Backup Overview and capacity calculations strictly aggregate active records only. Database migrations V53 and V54 are required. Lab verification: one library, two policies, two copies; a repeated sync kept one repository and two copies, and another tenant's request returned 403.
* **Implemented in the scheduled sync step**: `CommvaultBackupScheduler` runs periodically (cron default `0 0 * * * *`, configurable via `msp.backup.commvault.sync-cron`). It queries enabled Commvault backup connections across tenants, uses `CommvaultSyncLock` (atomic DB lease on `sync_lease_owner` and `sync_lease_until` + in-memory guard) to prevent overlapping syncs across multiple ticks, manual sync API calls (which return 409 Conflict if locked), and concurrent backend instances. It isolates tenant context cleanly per connection, runs job and storage catalog syncs independently, aggregates results into a single status write so an error in one phase is never masked by a success in another, and updates `last_sync_at`, `last_successful_sync_at`, and `last_error`. Manual sync remains intact and protected by the same lease.
* **Implemented in the distributed lease renewal & clock drift resilience step**: Long-running sync operations (> 10 minutes) automatically extend their database lease via a periodic heartbeat task (default every 3 minutes, configurable) executing `UPDATE provider_connections SET sync_lease_until = clock_timestamp() + (:durationSeconds * INTERVAL '1 second') WHERE id = :id AND sync_lease_owner = :token AND sync_lease_until >= clock_timestamp()`. The update strictly checks the owning lease token and validates that the lease has not expired using PostgreSQL's authoritative clock (`clock_timestamp()`). To guarantee immunity against clock skew / drift across multiple distributed backends, PostgreSQL `clock_timestamp()` serves as the single source of truth for lease acquisition (`tryAcquireSyncLease`), heartbeat extension (`renewSyncLease`), and status recording (`recordSyncResultWithLease`). Backend instances with skewed clocks (either running ahead or lagging) cannot steal an active lease early, cannot extend an already expired lease, and cannot overwrite sync status with an expired lease. A local JVM deadline (`Instant.now().isAfter(leaseUntil)`) is retained as a fast secondary guard. Verified with unit tests, multithreaded contention, and comprehensive clock skew simulation tests against PostgreSQL.
* **Implemented in the Console Alerts discovery step**: Read-only discovery API endpoint `GET /api/v1/backup/commvault/connections/{connectionId}/alerts` (and `/console-alerts`) for operators (`PLATFORM_ADMIN`, `PLATFORM_TECH`) with `BACKUP_ALERTS` entitlement (`@entitlement.has('BACKUP_ALERTS')`) to inspect Commvault Console Alerts (live feeds from `GET /Alert`). Strictly read-only: does not persist to database, does not schedule background sync, and does not alter the portal's Backup Alerts page. Connect IP, custom CA/PEM certificates, and tenant boundary verification are reused. Commvault pagination parameters `pageNo` and `pageCount` were tested on the lab (pageNo=1 returns 9 items, pageNo=2 returns `{}`); multi-page partitioning remains unverified due to the 9-alert lab limit. Safe record limiting is enforced in memory by the backend (default 50, max 100). Malformed or empty responses (`{totalNoOfAlerts: 0}`) are handled gracefully without leaking credentials or tokens in logs. Verified against real Commvault lab.
* **Not implemented yet**: Scheduled sync for alerts, mapping/persisting Commvault console alerts into the portal's alerts table, acknowledge/resolve lifecycle synchronization, historical job range beyond 7 days, storage-policy actions, events, SLA, and backup actions.
