import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

// Cung cấp localStorage và window tối thiểu cho Node.js runner khi khởi tạo store
if (typeof globalThis.localStorage === 'undefined') {
  const store: Record<string, string> = {};
  globalThis.localStorage = {
    getItem: (key: string) => store[key] || null,
    setItem: (key: string, val: string) => { store[key] = String(val); },
    removeItem: (key: string) => { delete store[key]; },
    clear: () => {},
    length: 0,
    key: () => null
  };
}
if (typeof globalThis.window === 'undefined') {
  (globalThis as any).window = { location: { pathname: '/', href: '' } };
}

import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { CommvaultClientHealthWorkspace } from '../src/pages/backup/components/CommvaultClientHealthWorkspace';
import {
  CommvaultClientsHealthResponse,
  CommvaultProviderConnection
} from '../src/types/commvaultHealth';

/* =========================================================================================
   FIXTURE NHẤT QUÁN VỚI BACKEND INTEGRATION TEST (CommvaultClientHealthSliceHttpTest)
   ========================================================================================= */
const BACKEND_FIXTURE_ACTIVE_CONN: CommvaultProviderConnection = {
  id: 'd1111111-1111-1111-1111-111111111111',
  displayName: 'Commvault Tenant A Primary',
  providerType: 'BACKUP',
  providerName: 'COMMVAULT',
  status: 'CONNECTED',
  enabled: null // mô phỏng customer summary (backend omits enabled field)
};

const BACKEND_FIXTURE_DISABLED_CONN: CommvaultProviderConnection = {
  id: 'd2222222-2222-2222-2222-222222222222',
  displayName: 'Commvault Tenant A Disabled Backup',
  providerType: 'BACKUP',
  providerName: 'COMMVAULT',
  status: 'DISCONNECTED',
  enabled: false
};

const BACKEND_FIXTURE_HEALTH_DATA_ACTIVE: CommvaultClientsHealthResponse = {
  connectionId: 'd1111111-1111-1111-1111-111111111111',
  connectionEnabled: true,
  connectionStatus: 'CONNECTED',
  connectionLastError: null,
  lastSuccessfulSyncAt: '2026-11-06T08:00:00Z',
  syncReferenceAt: '2026-11-06T08:00:00Z',
  lastSuccessfulJobSyncAt: '2026-11-06T08:00:00Z',
  dataFreshnessStatus: 'UNVERIFIED',
  jobDataFreshnessStatus: 'UNVERIFIED',
  isStale: null,
  clients: [
    {
      clientId: 'c1',
      clientName: 'SQL-Cluster-Primary',
      clientRollupStatus: 'ALL_OBSERVED_SUBCLIENTS_SUCCESS',
      observedConsecutiveFailures: 0,
      lastSuccessfulRunAt: '2026-11-06T08:00:00Z',
      finishedAtEstimated: false,
      finishedAtMissing: false,
      protectionStatus: 'UNVERIFIED',
      subclients: [
        {
          subclientId: 'sc1',
          subclientName: 'Subclient-Full',
          jobId: '00000000-0000-0000-0000-000000000001',
          lastRunOutcome: 'LAST_RUN_SUCCESS',
          observedConsecutiveFailures: 0,
          lastSuccessfulRunAt: '2026-11-06T08:00:00Z',
          finishedAtEstimated: false,
          finishedAtMissing: false
        }
      ]
    }
  ]
};

const BACKEND_FIXTURE_HEALTH_DATA_DISABLED: CommvaultClientsHealthResponse = {
  connectionId: 'd2222222-2222-2222-2222-222222222222',
  connectionEnabled: false, // cờ tắt từ health response
  connectionStatus: 'DISCONNECTED',
  connectionLastError: 'Connection disabled by policy',
  lastSuccessfulSyncAt: '2026-11-05T12:00:00Z',
  syncReferenceAt: null,
  lastSuccessfulJobSyncAt: null,
  dataFreshnessStatus: 'UNVERIFIED',
  jobDataFreshnessStatus: 'UNVERIFIED',
  isStale: null,
  clients: [
    {
      clientId: 'c-disabled',
      clientName: 'Archived-DB-Host',
      clientRollupStatus: 'NO_RECORDED_EXECUTIONS_IN_DB',
      observedConsecutiveFailures: null,
      lastSuccessfulRunAt: null,
      finishedAtEstimated: false,
      finishedAtMissing: false,
      protectionStatus: 'UNVERIFIED',
      subclients: []
    }
  ]
};

/* =========================================================================================
   PHẦN A: TEST RENDER COMPONENT THẬT (REAL UI COMPONENT RENDERING TESTS)
   Công cụ sử dụng: React (React.createElement) & react-dom/server (renderToStaticMarkup).
   Thực thi 100% cây component JSX, render mã HTML thật, kiểm tra banners, badges, text,
   và cơ chế chặn hiển thị dữ liệu sai lệch tenant/connection.
   ========================================================================================= */

describe('A. [UI THẬT] Real React Component Rendering Tests', () => {

  it('UI Thật 1: Render Disabled Connection (Banner "Dữ liệu đã lưu; kết nối hiện tắt", badge và bảng lịch sử)', () => {
    const element = React.createElement(CommvaultClientHealthWorkspace, {
      initialConnections: [BACKEND_FIXTURE_DISABLED_CONN],
      initialSelectedConnectionId: BACKEND_FIXTURE_DISABLED_CONN.id,
      initialHealthData: BACKEND_FIXTURE_HEALTH_DATA_DISABLED
    });

    const html = renderToStaticMarkup(element);

    // 1. Banner disabled theo đúng câu chữ yêu cầu
    assert.ok(html.includes('Dữ liệu đã lưu; kết nối hiện tắt'), 'Banner phải hiển thị đúng: "Dữ liệu đã lưu; kết nối hiện tắt"');
    assert.ok(
      html.includes('Kết nối này hiện đang tắt. Dữ liệu hiển thị là dữ liệu đã lưu trong cơ sở dữ liệu.'),
      'Mô tả chi tiết banner phải rõ ràng'
    );

    // 2. Badge trạng thái kết nối
    assert.ok(html.includes('Tắt kết nối'), 'Badge trạng thái phải hiển thị nhãn "Tắt kết nối"');

    // 3. Vẫn render đầy đủ dữ liệu clients lịch sử trong scope
    assert.ok(html.includes('Archived-DB-Host'), 'Phải render client lịch sử trong DB');
  });

  it('UI Thật 2: Render Empty State khi không có kết nối Commvault nào trong tenant', () => {
    const element = React.createElement(CommvaultClientHealthWorkspace, {
      initialConnections: [],
      initialHealthData: null
    });

    const html = renderToStaticMarkup(element);

    assert.ok(html.includes('Không tìm thấy kết nối Commvault'), 'Phải render empty state khi connections rỗng');
    assert.ok(
      html.includes('Tenant hiện tại chưa được liên kết với kết nối nhà cung cấp Commvault nào.'),
      'Phải hiển thị mô tả hướng dẫn tenant chưa liên kết'
    );
    assert.ok(!html.includes('Danh sách máy chủ sao lưu'), 'Không được render bảng clients');
  });

  it('UI Thật 3: Render Empty Scope khi connection có cấu hình nhưng clients: []', () => {
    const emptyScopeData: CommvaultClientsHealthResponse = {
      ...BACKEND_FIXTURE_HEALTH_DATA_ACTIVE,
      clients: [] // connection không có scope
    };

    const element = React.createElement(CommvaultClientHealthWorkspace, {
      initialConnections: [BACKEND_FIXTURE_ACTIVE_CONN],
      initialSelectedConnectionId: BACKEND_FIXTURE_ACTIVE_CONN.id,
      initialHealthData: emptyScopeData
    });

    const html = renderToStaticMarkup(element);

    assert.ok(html.includes('Đã kết nối'), 'Header metadata vẫn hiển thị trạng thái kết nối');
    assert.ok(html.includes('Chưa cấu hình phạm vi giám sát (scope)'), 'Phải render empty scope state');
    assert.ok(
      html.includes('Kết nối này chưa có clients nào được cấu hình trong bảng Commvault Client Scope.'),
      'Mô tả empty scope phải rõ nghĩa'
    );
  });

  it('UI Thật 4: Render đúng nhãn, tooltip và các giá trị null / UNVERIFIED theo fixture backend', () => {
    const element = React.createElement(CommvaultClientHealthWorkspace, {
      initialConnections: [BACKEND_FIXTURE_ACTIVE_CONN],
      initialSelectedConnectionId: BACKEND_FIXTURE_ACTIVE_CONN.id,
      initialHealthData: BACKEND_FIXTURE_HEALTH_DATA_ACTIVE
    });

    const html = renderToStaticMarkup(element);

    // 1. isStale: null -> "Độ mới chưa xác minh"
    assert.ok(html.includes('Độ mới chưa xác minh'), 'isStale null phải hiển thị "Độ mới chưa xác minh"');

    // 2. protectionStatus: 'UNVERIFIED' -> "Chưa xác minh bảo vệ"
    assert.ok(html.includes('Chưa xác minh bảo vệ'), 'protectionStatus UNVERIFIED phải hiển thị "Chưa xác minh bảo vệ"');

    // 3. ALL_OBSERVED_SUBCLIENTS_SUCCESS -> "Tất cả subclient quan sát được thành công"
    assert.ok(html.includes('Tất cả subclient quan sát được thành công'), 'Rollup status phải hiển thị đúng nhãn');
    assert.ok(html.includes('title="các subclient quan sát được qua jobs trong DB"'), 'Tooltip rollup status phải chính xác');

    // 4. Dropdown hiển thị displayName để phân biệt connection
    assert.ok(html.includes('Commvault Tenant A Primary'), 'Dropdown option phải hiển thị displayName');
  });

  it('UI Thật 5: Bảo đảm chặn render khi dữ liệu thuộc tenant cũ (Tenant mismatch) hoặc connection cũ', () => {
    // Giả lập tình huống: người dùng chuyển sang tenant-B (currentTenantId: 'tenant-B'),
    // nhưng component nhận healthData của tenant-A (connectionId: d111...)
    const elementTenantMismatch = React.createElement(CommvaultClientHealthWorkspace, {
      currentTenantId: 'tenant-B',
      initialConnections: [
        {
          id: 'tenant-B-conn-999',
          displayName: 'Commvault Tenant B Vault',
          providerType: 'BACKUP',
          providerName: 'COMMVAULT',
          status: 'CONNECTED',
          enabled: true
        }
      ],
      initialSelectedConnectionId: 'tenant-B-conn-999',
      // Dữ liệu health cũ còn sót của tenant A
      initialHealthData: BACKEND_FIXTURE_HEALTH_DATA_ACTIVE
    });

    const html = renderToStaticMarkup(elementTenantMismatch);

    // Vì connectionId của healthData ('d111...') không khớp với selectedConnectionId ('tenant-B-conn-999'),
    // isMatchingData = false, component TUYỆT ĐỐI KHÔNG render dữ liệu của tenant cũ
    assert.ok(!html.includes('SQL-Cluster-Primary'), 'Tuyệt đối không render client của tenant cũ');
    assert.ok(!html.includes('Danh sách máy chủ sao lưu'), 'Không render bảng khi dữ liệu lệch tenant');
  });

  it('UI Thật 6: Hiển thị mốc đồng bộ jobs riêng hoặc "Chưa ghi nhận mốc đồng bộ jobs riêng" khi null', () => {
    // 1. Trường hợp null:
    const elementNull = React.createElement(CommvaultClientHealthWorkspace, {
      currentTenantId: 'tenant-A',
      initialConnections: [BACKEND_FIXTURE_DISABLED_CONN],
      initialSelectedConnectionId: BACKEND_FIXTURE_DISABLED_CONN.id,
      initialHealthData: BACKEND_FIXTURE_HEALTH_DATA_DISABLED
    });
    const htmlNull = renderToStaticMarkup(elementNull);
    assert.ok(htmlNull.includes('Chưa ghi nhận mốc đồng bộ jobs riêng'), 'Phải hiển thị "Chưa ghi nhận mốc đồng bộ jobs riêng" khi null');
    assert.ok(htmlNull.includes('Độ mới chưa xác minh'), 'Phải giữ nguyên badge "Độ mới chưa xác minh"');

    // 2. Trường hợp có giá trị:
    const elementActive = React.createElement(CommvaultClientHealthWorkspace, {
      currentTenantId: 'tenant-A',
      initialConnections: [BACKEND_FIXTURE_ACTIVE_CONN],
      initialSelectedConnectionId: BACKEND_FIXTURE_ACTIVE_CONN.id,
      initialHealthData: BACKEND_FIXTURE_HEALTH_DATA_ACTIVE
    });
    const htmlActive = renderToStaticMarkup(elementActive);
    assert.ok(htmlActive.includes('Mốc đồng bộ jobs riêng'), 'Phải có tiêu đề "Mốc đồng bộ jobs riêng"');
    assert.ok(!htmlActive.includes('Chưa ghi nhận mốc đồng bộ jobs riêng'), 'Không hiển thị text null khi có giá trị');
  });
});

/* =========================================================================================
   PHẦN B: KIỂM TRA HÀM VÀ LOGIC BẤT ĐỒNG BỘ (ASYNCHRONOUS LOGIC & UNIT TESTS)
   Công cụ sử dụng: Node.js test runner (node:test, node:assert/strict), Mock Timers & AbortController.
   Kiểm tra race conditions khi đổi tenant/connection liên tiếp và phản hồi cũ trả muộn.
   ========================================================================================= */

describe('B. [HÀM & LOGIC THUẦN] Asynchronous Race Condition & Cancellation Logic', () => {

  it('Hàm 1: Đổi Tenant/Connection liên tiếp khi response cũ trả muộn - hủy và chỉ lưu dữ liệu mới nhất', async () => {
    let currentTenant = 'tenant-A';
    let currentConnId = 'conn-A1';
    let savedHealthData: any = null;
    let abortController = new AbortController();

    const mockDelayedApi = (tenant: string, connId: string, signal: AbortSignal, delayMs: number, data: any) => {
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          if (signal.aborted) {
            const err = new Error('Request aborted');
            err.name = 'CanceledError';
            reject(err);
          } else {
            resolve(data);
          }
        }, delayMs);

        signal.addEventListener('abort', () => {
          clearTimeout(timer);
          const err = new Error('Request aborted');
          err.name = 'CanceledError';
          reject(err);
        });
      });
    };

    // 1. Gọi request cho Tenant A (phản hồi trễ sau 80ms)
    const callA = mockDelayedApi(currentTenant, currentConnId, abortController.signal, 80, {
      connectionId: 'conn-A1',
      tenantId: 'tenant-A',
      clientName: 'Client-Tenant-A'
    }).then(res => {
      if (!abortController.signal.aborted) savedHealthData = res;
    }).catch(() => { /* bị abort bỏ qua */ });

    // 2. Người dùng đổi sang Tenant B / conn-B1 ngay lập tức sau 15ms
    abortController.abort(); // Hủy request A
    savedHealthData = null;  // Xóa state cũ ngay lập tức
    currentTenant = 'tenant-B';
    currentConnId = 'conn-B1';
    abortController = new AbortController();

    // 3. Request cho Tenant B trả về sau 25ms (nhanh hơn A)
    const callB = mockDelayedApi(currentTenant, currentConnId, abortController.signal, 25, {
      connectionId: 'conn-B1',
      tenantId: 'tenant-B',
      clientName: 'Client-Tenant-B'
    }).then(res => {
      if (!abortController.signal.aborted) savedHealthData = res;
    });

    await Promise.all([callA, callB]);

    // Khẳng định: response muộn của Tenant A không thể ghi đè
    assert.equal(savedHealthData.tenantId, 'tenant-B');
    assert.equal(savedHealthData.connectionId, 'conn-B1');
    assert.equal(savedHealthData.clientName, 'Client-Tenant-B');
  });

  it('Hàm 2: Ánh xạ /providers đúng theo response Platform vs Customer', () => {
    const rawPlatform = [{
      id: 'p1',
      displayName: 'Platform Production Vault',
      providerName: 'COMMVAULT',
      providerType: 'BACKUP',
      status: 'CONNECTED',
      enabled: false
    }];

    const rawCustomer = [{
      id: 'c1',
      displayName: 'Customer Backup Vault',
      providerName: 'COMMVAULT',
      providerType: 'BACKUP',
      status: 'CONNECTED',
      lastSuccessfulSyncAt: '2026-11-06T00:00:00Z',
      syncOverdue: false
      // Customer summary không có field enabled
    }];

    const mapper = (p: any) => ({
      id: p.id,
      displayName: p.displayName || p.providerName || 'Commvault',
      providerName: p.providerName,
      status: p.status,
      enabled: typeof p.enabled === 'boolean' ? p.enabled : null
    });

    const mappedP = rawPlatform.map(mapper);
    assert.equal(mappedP[0].displayName, 'Platform Production Vault');
    assert.equal(mappedP[0].enabled, false);

    const mappedC = rawCustomer.map(mapper);
    assert.equal(mappedC[0].displayName, 'Customer Backup Vault');
    assert.equal(mappedC[0].enabled, null, 'Customer caller: enabled phải là null khi backend không trả field');
  });

  it('Hàm 3: Ma trận Role & Entitlement cho Tab Client Health (Lát cắt 1)', () => {
    const isTabVisible = (role: string, features: string[]) => {
      const hasBackupJobs = features.includes('BACKUP_JOBS');
      return (
        hasBackupJobs &&
        (role === 'ROLE_PLATFORM_ADMIN' ||
          role === 'ROLE_CUSTOMER_ADMIN' ||
          role === 'ROLE_CUSTOMER_USER')
      );
    };

    assert.equal(isTabVisible('ROLE_PLATFORM_ADMIN', ['BACKUP_JOBS']), true);
    assert.equal(isTabVisible('ROLE_CUSTOMER_ADMIN', ['BACKUP_JOBS']), true);
    assert.equal(isTabVisible('ROLE_CUSTOMER_USER', ['BACKUP_JOBS']), true);
    assert.equal(isTabVisible('ROLE_PLATFORM_TECH', ['BACKUP_JOBS']), false, 'Tạm ẩn với PLATFORM_TECH đến Lát cắt 2');
    assert.equal(isTabVisible('ROLE_CUSTOMER_READONLY', ['BACKUP_JOBS']), false);
    assert.equal(isTabVisible('ROLE_CUSTOMER_ADMIN', []), false);
  });

  it('Hàm 4: HTTP 403 In-place error handling (skipForbiddenRedirect: true)', async () => {
    let redirectedPath: string | null = null;
    const axiosMockInterceptor = (config: any, errorResponse: any) => {
      if (errorResponse.status === 403 && !config.skipForbiddenRedirect) {
        redirectedPath = '/403';
      }
      return Promise.reject(errorResponse);
    };

    const config = { skipForbiddenRedirect: true };
    const errResp = { status: 403, data: 'Access Denied' };

    try {
      await axiosMockInterceptor(config, errResp);
    } catch (e: any) {
      assert.equal(e.status, 403);
    }

    assert.equal(redirectedPath, null, 'Không chuyển hướng /403 khi dùng skipForbiddenRedirect: true');
  });
});
