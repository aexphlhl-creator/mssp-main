import React, { useState, useEffect, useRef } from 'react';
import {
  Server,
  Database,
  RefreshCw,
  AlertTriangle,
  CheckCircle2,
  Clock,
  ChevronDown,
  ChevronRight,
  Shield,
  HelpCircle,
  XCircle,
  AlertCircle
} from 'lucide-react';
import { commvaultHealthApi } from '../../../api/commvaultHealth';
import {
  CommvaultClientsHealthResponse,
  CommvaultProviderConnection,
  ClientRollupStatus,
  SubclientRunOutcome
} from '../../../types/commvaultHealth';

interface Props {
  currentTenantId?: string;
  // Optional test / controlled overrides for real UI component rendering tests
  initialConnections?: CommvaultProviderConnection[];
  initialHealthData?: CommvaultClientsHealthResponse | null;
  initialSelectedConnectionId?: string;
  initialLoadingHealth?: boolean;
  initialError?: string | null;
}

export const CommvaultClientHealthWorkspace: React.FC<Props> = ({
  currentTenantId,
  initialConnections,
  initialHealthData,
  initialSelectedConnectionId,
  initialLoadingHealth = false,
  initialError = null
}) => {
  const [connections, setConnections] = useState<CommvaultProviderConnection[]>(initialConnections || []);
  const [selectedConnectionId, setSelectedConnectionId] = useState<string>(
    initialSelectedConnectionId || (initialConnections && initialConnections.length > 0 ? initialConnections[0].id : '')
  );
  const [healthData, setHealthData] = useState<CommvaultClientsHealthResponse | null>(initialHealthData || null);
  const [loadedTenantId, setLoadedTenantId] = useState<string | undefined>(currentTenantId);

  const [loadingConnections, setLoadingConnections] = useState(false);
  const [loadingHealth, setLoadingHealth] = useState(initialLoadingHealth);
  const [error, setError] = useState<string | null>(initialError);

  const [expandedClients, setExpandedClients] = useState<Record<string, boolean>>({});

  // Reference to abort controller for canceling in-flight health requests
  const abortControllerRef = useRef<AbortController | null>(null);

  // 1. Fetch Commvault connections when currentTenant changes
  useEffect(() => {
    if (initialConnections !== undefined && currentTenantId === undefined) {
      return;
    }

    let isCancelled = false;
    const ctrl = new AbortController();

    // Reset everything immediately upon tenant change so old tenant data never renders
    setConnections([]);
    setSelectedConnectionId('');
    setHealthData(null);
    setError(null);
    setLoadingConnections(true);
    setLoadedTenantId(undefined);

    const loadConnections = async () => {
      try {
        const list = await commvaultHealthApi.getCommvaultConnections(ctrl.signal);
        if (!isCancelled) {
          setConnections(list);
          setLoadedTenantId(currentTenantId);
          if (list.length > 0) {
            setSelectedConnectionId(list[0].id);
          }
        }
      } catch (err: any) {
        if (!isCancelled && err?.name !== 'CanceledError' && err?.code !== 'ERR_CANCELED') {
          setError(err?.message || 'Không thể tải danh sách kết nối Commvault');
        }
      } finally {
        if (!isCancelled) {
          setLoadingConnections(false);
        }
      }
    };

    loadConnections();

    return () => {
      isCancelled = true;
      ctrl.abort();
    };
  }, [currentTenantId]);

  // 2. Fetch health data whenever selectedConnectionId changes
  useEffect(() => {
    if (initialHealthData !== undefined && !currentTenantId && !abortControllerRef.current) {
      return;
    }

    if (!selectedConnectionId) {
      setHealthData(null);
      return;
    }

    // Cancel previous inflight health request immediately
    if (abortControllerRef.current) {
      abortControllerRef.current.abort();
    }

    // Clear old state immediately upon connection switch
    setHealthData(null);
    setError(null);
    setLoadingHealth(true);

    const ctrl = new AbortController();
    abortControllerRef.current = ctrl;

    const fetchHealth = async () => {
      try {
        const data = await commvaultHealthApi.getClientsHealth(selectedConnectionId, ctrl.signal);
        if (!ctrl.signal.aborted) {
          setHealthData(data);
        }
      } catch (err: any) {
        if (!ctrl.signal.aborted && err?.name !== 'CanceledError' && err?.code !== 'ERR_CANCELED') {
          setError(err?.message || 'Không thể tải thông tin sức khỏe clients');
        }
      } finally {
        if (!ctrl.signal.aborted) {
          setLoadingHealth(false);
        }
      }
    };

    fetchHealth();

    return () => {
      ctrl.abort();
    };
  }, [selectedConnectionId]);

  const toggleClientExpand = (clientId: string) => {
    setExpandedClients(prev => ({ ...prev, [clientId]: !prev[clientId] }));
  };

  const formatDateTime = (iso: string | null | undefined): string => {
    if (!iso) return 'Chưa ghi nhận trong DB';
    try {
      const d = new Date(iso);
      if (isNaN(d.getTime())) return 'Chưa ghi nhận trong DB';
      return d.toLocaleString('vi-VN', {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        second: '2-digit'
      });
    } catch {
      return 'Chưa ghi nhận trong DB';
    }
  };

  // Render Provider Status badge with neutral labels, taking enabled directly from health response
  const renderProviderStatusBadge = (status: string, enabled: boolean) => {
    if (!enabled) {
      return (
        <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-slate-100 text-slate-700 border border-slate-300">
          Tắt kết nối
        </span>
      );
    }

    switch ((status || '').toUpperCase()) {
      case 'CONNECTED':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-emerald-100 text-emerald-800 border border-emerald-200">
            Đã kết nối
          </span>
        );
      case 'DISCONNECTED':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-amber-100 text-amber-800 border border-amber-200">
            Mất kết nối
          </span>
        );
      case 'ERROR':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-red-100 text-red-800 border border-red-200">
            Lỗi kết nối
          </span>
        );
      case 'SYNCING':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-blue-100 text-blue-800 border border-blue-200">
            Đang đồng bộ
          </span>
        );
      case 'CONNECTION_FAILED':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-red-100 text-red-800 border border-red-200">
            Kết nối thất bại
          </span>
        );
      case 'NOT_CONFIGURED':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-slate-100 text-slate-800 border border-slate-200">
            Chưa cấu hình
          </span>
        );
      case 'READY_FOR_CREDENTIALS':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-slate-100 text-slate-800 border border-slate-200">
            Chờ thông tin xác thực
          </span>
        );
      default:
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-slate-100 text-slate-700 border border-slate-200">
            {status || 'Không xác định'}
          </span>
        );
    }
  };

  // Render Client Rollup Status badge
  const renderClientRollupBadge = (status: ClientRollupStatus) => {
    switch (status) {
      case 'ALL_OBSERVED_SUBCLIENTS_SUCCESS':
        return (
          <span
            className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-emerald-100 text-emerald-800 border border-emerald-200"
            title="các subclient quan sát được qua jobs trong DB"
          >
            <CheckCircle2 className="w-3.5 h-3.5 mr-1" />
            Tất cả subclient quan sát được thành công
          </span>
        );
      case 'HAS_FAILED_SUBCLIENT':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-red-100 text-red-800 border border-red-200">
            <XCircle className="w-3.5 h-3.5 mr-1" />
            Có subclient lỗi
          </span>
        );
      case 'HAS_WARNING_SUBCLIENT':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-amber-100 text-amber-800 border border-amber-200">
            <AlertTriangle className="w-3.5 h-3.5 mr-1" />
            Có subclient cảnh báo
          </span>
        );
      case 'HAS_CANCELLED_SUBCLIENT':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-orange-100 text-orange-800 border border-orange-200">
            <AlertCircle className="w-3.5 h-3.5 mr-1" />
            Có subclient bị hủy
          </span>
        );
      case 'ACTIVE_RUNNING':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-blue-100 text-blue-800 border border-blue-200">
            <RefreshCw className="w-3.5 h-3.5 mr-1 animate-spin" />
            Đang chạy backup
          </span>
        );
      case 'ACTIVE_PENDING':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-blue-100 text-blue-800 border border-blue-200">
            <Clock className="w-3.5 h-3.5 mr-1" />
            Đang chờ thực thi
          </span>
        );
      case 'PARTIAL_DATA':
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-amber-100 text-amber-800 border border-amber-200">
            <AlertTriangle className="w-3.5 h-3.5 mr-1" />
            Dữ liệu không đầy đủ
          </span>
        );
      case 'NO_RECORDED_EXECUTIONS_IN_DB':
      case 'HAS_UNKNOWN_SUBCLIENT':
      default:
        return (
          <span className="inline-flex items-center px-2.5 py-0.5 rounded-md text-xs font-medium bg-slate-100 text-slate-700 border border-slate-300">
            Chưa ghi nhận trong DB
          </span>
        );
    }
  };

  // Render Subclient Outcome badge
  const renderSubclientOutcomeBadge = (outcome: SubclientRunOutcome) => {
    switch (outcome) {
      case 'LAST_RUN_SUCCESS':
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-emerald-50 text-emerald-700 border border-emerald-200">
            Thành công
          </span>
        );
      case 'LAST_RUN_FAILED':
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-red-50 text-red-700 border border-red-200">
            Thất bại
          </span>
        );
      case 'LAST_RUN_WARNING':
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-amber-50 text-amber-700 border border-amber-200">
            Cảnh báo
          </span>
        );
      case 'CANCELLED':
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-orange-50 text-orange-700 border border-orange-200">
            Đã hủy
          </span>
        );
      case 'RUNNING':
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-blue-50 text-blue-700 border border-blue-200">
            Đang chạy
          </span>
        );
      case 'PENDING':
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-blue-50 text-blue-700 border border-blue-200">
            Đang chờ
          </span>
        );
      case 'NO_RECORDED_EXECUTIONS_IN_DB':
      case 'UNKNOWN':
      default:
        return (
          <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-slate-100 text-slate-600 border border-slate-200">
            Chưa ghi nhận trong DB
          </span>
        );
    }
  };

  // Render Freshness Status badge: isStale === null -> "Độ mới chưa xác minh"
  const renderFreshnessBadge = (isStale: boolean | null, status: string) => {
    if (isStale === null || status === 'UNVERIFIED') {
      return (
        <span
          className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-slate-100 text-slate-700 border border-slate-300"
          title="Phase 1 chưa có mốc sync jobs độc lập theo client"
        >
          Độ mới chưa xác minh
        </span>
      );
    }
    if (isStale) {
      return (
        <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-amber-100 text-amber-800 border border-amber-200">
          Dữ liệu cũ (Stale)
        </span>
      );
    }
    return (
      <span className="inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium bg-emerald-100 text-emerald-800 border border-emerald-200">
        Dữ liệu mới
      </span>
    );
  };

  // Render protection status: UNVERIFIED -> "Chưa xác minh bảo vệ", null -> "Chưa ghi nhận trong DB"
  const renderProtectionStatusText = (status: string | null | undefined): string => {
    if (status === 'UNVERIFIED') {
      return 'Chưa xác minh bảo vệ';
    }
    if (!status) {
      return 'Chưa ghi nhận trong DB';
    }
    return status;
  };

  // Strict check: Health data is rendered ONLY when it matches the selected connection
  // AND the selected connection belongs to the currently active tenant's connection list
  // AND the data was loaded for the current active tenant
  const isMatchingData = Boolean(
    healthData &&
    (currentTenantId === undefined || loadedTenantId === currentTenantId) &&
    healthData.connectionId === selectedConnectionId &&
    connections.some(c => c.id === selectedConnectionId)
  );

  return (
    <div className="p-6 max-w-7xl mx-auto space-y-6">
      {/* Top Header & Connection Selector */}
      <div className="flex flex-col sm:flex-row sm:items-center sm:justify-between gap-4 bg-white p-5 rounded-lg border border-slate-200 shadow-sm">
        <div>
          <h2 className="text-xl font-bold text-slate-900 flex items-center gap-2">
            <Server className="w-6 h-6 text-blue-600" />
            Client Backup Health (Commvault)
          </h2>
          <p className="text-sm text-slate-500 mt-1">
            Theo dõi trạng thái sức khỏe và mức độ bảo vệ của các máy chủ sao lưu trong phạm vi giám sát (scope).
          </p>
        </div>

        {/* Connection Switcher using displayName */}
        <div className="flex items-center gap-3">
          <label htmlFor="commvault-connection-select" className="text-sm font-medium text-slate-700 whitespace-nowrap">
            Kết nối:
          </label>
          {loadingConnections ? (
            <div className="flex items-center text-sm text-slate-500 gap-2">
              <RefreshCw className="w-4 h-4 animate-spin text-blue-600" />
              Đang tải kết nối...
            </div>
          ) : connections.length === 0 ? (
            <span className="text-sm text-slate-400 italic">Không có kết nối Commvault</span>
          ) : (
            <select
              id="commvault-connection-select"
              value={selectedConnectionId}
              onChange={e => setSelectedConnectionId(e.target.value)}
              className="block w-64 rounded-md border-slate-300 shadow-sm focus:border-blue-500 focus:ring-blue-500 text-sm py-2 px-3 bg-white border"
            >
              {connections.map(c => (
                <option key={c.id} value={c.id}>
                  {c.displayName} ({c.status})
                </option>
              ))}
            </select>
          )}
        </div>
      </div>

      {/* Error Alert Banner (Handles 400, 403, 404 in-place without redirect) */}
      {error && (
        <div className="bg-red-50 border-l-4 border-red-500 p-4 rounded-md shadow-sm">
          <div className="flex items-start">
            <AlertTriangle className="h-5 w-5 text-red-500 mt-0.5 mr-3 shrink-0" />
            <div>
              <h3 className="text-sm font-medium text-red-800">Thông báo lỗi từ máy chủ</h3>
              <p className="mt-1 text-sm text-red-700">{error}</p>
            </div>
          </div>
        </div>
      )}

      {/* Disabled Connection Warning Banner: takes enabled flag from healthData */}
      {isMatchingData && healthData && !healthData.connectionEnabled && (
        <div className="bg-slate-50 border-l-4 border-slate-400 p-4 rounded-md">
          <div className="flex items-start">
            <HelpCircle className="h-5 w-5 text-slate-500 mt-0.5 mr-3 shrink-0" />
            <div>
              <h3 className="text-sm font-medium text-slate-800">Dữ liệu đã lưu; kết nối hiện tắt</h3>
              <p className="mt-1 text-sm text-slate-600">
                Kết nối này hiện đang tắt. Dữ liệu hiển thị là dữ liệu đã lưu trong cơ sở dữ liệu.
              </p>
            </div>
          </div>
        </div>
      )}

      {/* Empty State: No Commvault Connections in current tenant */}
      {!loadingConnections && connections.length === 0 && !error && (
        <div className="text-center py-12 bg-white rounded-lg border border-slate-200 p-8 shadow-sm">
          <Database className="w-16 h-16 text-slate-300 mx-auto mb-4" />
          <h3 className="text-lg font-bold text-slate-800 mb-1">Không tìm thấy kết nối Commvault</h3>
          <p className="text-sm text-slate-500 max-w-md mx-auto">
            Tenant hiện tại chưa được liên kết với kết nối nhà cung cấp Commvault nào.
          </p>
        </div>
      )}

      {/* Health Metadata Card & Clients Table */}
      {loadingHealth ? (
        <div className="flex flex-col items-center justify-center py-16 bg-white rounded-lg border border-slate-200">
          <RefreshCw className="w-8 h-8 text-blue-600 animate-spin mb-3" />
          <p className="text-sm font-medium text-slate-600">Đang nạp dữ liệu sức khỏe clients...</p>
        </div>
      ) : isMatchingData && healthData ? (
        <div className="space-y-6">
          {/* Metadata KPI Row */}
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
            <div className="bg-white p-4 rounded-lg border border-slate-200 shadow-sm">
              <span className="text-xs font-semibold text-slate-500 uppercase tracking-wider block mb-1">
                Trạng thái kết nối
              </span>
              <div className="flex items-center gap-2 mt-1">
                {renderProviderStatusBadge(healthData.connectionStatus, healthData.connectionEnabled)}
              </div>
              {healthData.connectionLastError && (
                <p className="text-xs text-red-600 mt-1 truncate" title={healthData.connectionLastError}>
                  Lỗi: {healthData.connectionLastError}
                </p>
              )}
            </div>

            <div className="bg-white p-4 rounded-lg border border-slate-200 shadow-sm">
              <span className="text-xs font-semibold text-slate-500 uppercase tracking-wider block mb-1">
                Lần sync kết nối gần nhất
              </span>
              <p className="text-sm font-medium text-slate-900 mt-1">
                {healthData.lastSuccessfulSyncAt
                  ? formatDateTime(healthData.lastSuccessfulSyncAt)
                  : 'Chưa từng sync thành công'}
              </p>
            </div>

            <div className="bg-white p-4 rounded-lg border border-slate-200 shadow-sm">
              <span className="text-xs font-semibold text-slate-500 uppercase tracking-wider block mb-1">
                Mốc đồng bộ jobs riêng
              </span>
              <p className="text-sm font-medium text-slate-900 mt-1">
                {healthData.lastSuccessfulJobSyncAt
                  ? formatDateTime(healthData.lastSuccessfulJobSyncAt)
                  : 'Chưa ghi nhận mốc đồng bộ jobs riêng'}
              </p>
              <div className="mt-2">
                {renderFreshnessBadge(healthData.isStale, healthData.jobDataFreshnessStatus)}
              </div>
            </div>

            <div className="bg-white p-4 rounded-lg border border-slate-200 shadow-sm">
              <span className="text-xs font-semibold text-slate-500 uppercase tracking-wider block mb-1">
                Số clients trong scope
              </span>
              <p className="text-2xl font-bold text-slate-900 mt-1">
                {healthData.clients ? healthData.clients.length : 0}
              </p>
            </div>
          </div>

          {/* Clients List or Empty Scope State */}
          {healthData.clients.length === 0 ? (
            <div className="text-center py-12 bg-white rounded-lg border border-slate-200 p-8 shadow-sm">
              <Shield className="w-12 h-12 text-slate-300 mx-auto mb-3" />
              <h3 className="text-base font-semibold text-slate-800 mb-1">
                Chưa cấu hình phạm vi giám sát (scope)
              </h3>
              <p className="text-sm text-slate-500 max-w-md mx-auto">
                Kết nối này chưa có clients nào được cấu hình trong bảng Commvault Client Scope.
              </p>
            </div>
          ) : (
            <div className="bg-white rounded-lg border border-slate-200 shadow-sm overflow-hidden">
              <div className="px-6 py-4 border-b border-slate-200 bg-slate-50 flex items-center justify-between">
                <h3 className="text-sm font-bold text-slate-800 uppercase tracking-wider">
                  Danh sách máy chủ sao lưu ({healthData.clients.length})
                </h3>
              </div>

              <div className="overflow-x-auto">
                <table className="min-w-full divide-y divide-slate-200 text-sm">
                  <thead className="bg-slate-50 text-slate-600 font-semibold text-xs uppercase tracking-wider">
                    <tr>
                      <th scope="col" className="w-10 px-4 py-3 text-center"></th>
                      <th scope="col" className="px-6 py-3 text-left">Tên Client</th>
                      <th scope="col" className="px-6 py-3 text-left">Trạng thái tổng hợp</th>
                      <th scope="col" className="px-6 py-3 text-left">Lần chạy thành công gần nhất</th>
                      <th scope="col" className="px-6 py-3 text-center">Số lần lỗi liên tiếp</th>
                      <th scope="col" className="px-6 py-3 text-left">Mức độ bảo vệ</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-200 bg-white">
                    {healthData.clients.map(client => {
                      const isExpanded = !!expandedClients[client.clientId];
                      return (
                        <React.Fragment key={client.clientId}>
                          <tr
                            onClick={() => toggleClientExpand(client.clientId)}
                            className="hover:bg-slate-50 cursor-pointer transition-colors"
                          >
                            <td className="px-4 py-3.5 text-center text-slate-400">
                              {client.subclients && client.subclients.length > 0 ? (
                                isExpanded ? (
                                  <ChevronDown className="w-4 h-4 text-slate-600 inline" />
                                ) : (
                                  <ChevronRight className="w-4 h-4 text-slate-600 inline" />
                                )
                              ) : null}
                            </td>
                            <td className="px-6 py-3.5 font-medium text-slate-900">
                              <div className="flex flex-col">
                                <span>{client.clientName}</span>
                                <span className="text-xs text-slate-400">ID: {client.clientId}</span>
                              </div>
                            </td>
                            <td className="px-6 py-3.5">
                              {renderClientRollupBadge(client.clientRollupStatus)}
                            </td>
                            <td className="px-6 py-3.5 text-slate-600">
                              <div className="flex items-center gap-1.5">
                                <span>{formatDateTime(client.lastSuccessfulRunAt)}</span>
                                {client.finishedAtEstimated && (
                                  <span title="Thời điểm kết thúc được ước tính từ thời gian bắt đầu cộng thời lượng chạy">
                                    <Clock className="w-3.5 h-3.5 text-amber-500 inline cursor-help" />
                                  </span>
                                )}
                                {client.finishedAtMissing && (
                                  <span title="Không có thông tin thời điểm kết thúc trong dữ liệu ghi nhận">
                                    <AlertCircle className="w-3.5 h-3.5 text-slate-400 inline cursor-help" />
                                  </span>
                                )}
                              </div>
                            </td>
                            <td className="px-6 py-3.5 text-center font-semibold">
                              {client.observedConsecutiveFailures === null ? (
                                <span className="text-slate-400 font-normal">Chưa ghi nhận trong DB</span>
                              ) : client.observedConsecutiveFailures > 0 ? (
                                <span className="text-red-600">{client.observedConsecutiveFailures}</span>
                              ) : (
                                <span className="text-slate-700">0</span>
                              )}
                            </td>
                            <td className="px-6 py-3.5 text-slate-600">
                              {renderProtectionStatusText(client.protectionStatus)}
                            </td>
                          </tr>

                          {/* Expanded Subclients Table */}
                          {isExpanded && client.subclients && client.subclients.length > 0 && (
                            <tr className="bg-slate-50/70">
                              <td colSpan={6} className="px-10 py-3">
                                <div className="border border-slate-200 rounded-md bg-white p-3 shadow-inner">
                                  <h4 className="text-xs font-bold text-slate-700 uppercase tracking-wider mb-2">
                                    Subclients của {client.clientName} ({client.subclients.length})
                                  </h4>
                                  <table className="min-w-full divide-y divide-slate-100 text-xs">
                                    <thead>
                                      <tr className="text-slate-500 text-left">
                                        <th className="py-2 px-3">Tên Subclient</th>
                                        <th className="py-2 px-3">ID</th>
                                        <th className="py-2 px-3">Kết quả gần nhất</th>
                                        <th className="py-2 px-3">Lần chạy thành công gần nhất</th>
                                        <th className="py-2 px-3 text-center">Số lỗi liên tiếp</th>
                                      </tr>
                                    </thead>
                                    <tbody className="divide-y divide-slate-100">
                                      {client.subclients.map(sub => (
                                        <tr key={sub.subclientId} className="hover:bg-slate-50">
                                          <td className="py-2 px-3 font-medium text-slate-800">
                                            {sub.subclientName}
                                          </td>
                                          <td className="py-2 px-3 text-slate-400 font-mono">
                                            {sub.subclientId}
                                          </td>
                                          <td className="py-2 px-3">
                                            {renderSubclientOutcomeBadge(sub.lastRunOutcome)}
                                          </td>
                                          <td className="py-2 px-3 text-slate-600">
                                            <div className="flex items-center gap-1.5">
                                              <span>{formatDateTime(sub.lastSuccessfulRunAt)}</span>
                                              {sub.finishedAtEstimated && (
                                                <span title="Thời điểm kết thúc được ước tính từ thời gian bắt đầu cộng thời lượng chạy">
                                                  <Clock className="w-3.5 h-3.5 text-amber-500 inline cursor-help" />
                                                </span>
                                              )}
                                              {sub.finishedAtMissing && (
                                                <span title="Không có thông tin thời điểm kết thúc trong dữ liệu ghi nhận">
                                                  <AlertCircle className="w-3.5 h-3.5 text-slate-400 inline cursor-help" />
                                                </span>
                                              )}
                                            </div>
                                          </td>
                                          <td className="py-2 px-3 text-center font-medium">
                                            {sub.observedConsecutiveFailures === null ? (
                                              <span className="text-slate-400 font-normal">Chưa ghi nhận trong DB</span>
                                            ) : sub.observedConsecutiveFailures > 0 ? (
                                              <span className="text-red-600">{sub.observedConsecutiveFailures}</span>
                                            ) : (
                                              <span className="text-slate-700">0</span>
                                            )}
                                          </td>
                                        </tr>
                                      ))}
                                    </tbody>
                                  </table>
                                </div>
                              </td>
                            </tr>
                          )}
                        </React.Fragment>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </div>
      ) : null}
    </div>
  );
};
