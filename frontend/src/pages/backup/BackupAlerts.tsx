import React, { useEffect, useState } from 'react';
import { api, errorText } from '../../api/axios';
import { useAuthStore } from '../../store/authStore';
import { useTenantStore } from '../../store/tenantStore';
import { BackupAlertsWorkspace } from './components/BackupAlertsWorkspace';
import { Bell, RefreshCw, X, Server, AlertCircle, CheckCircle2 } from 'lucide-react';

const BackupAlerts = () => {
  const { role } = useAuthStore();
  const { currentTenant } = useTenantStore();

  const isPlatformAdmin = role === 'ROLE_PLATFORM_ADMIN';
  const hasTenantSelected = isPlatformAdmin ? !!currentTenant : true;
  const effectiveTenantId = isPlatformAdmin ? currentTenant?.id : undefined;

  const [summary, setSummary] = useState<any>(null);
  const [alertsPage, setAlertsPage] = useState<any>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [refreshTick, setRefreshTick] = useState(0);

  // Commvault Connection Sync Modal State
  const [isSyncModalOpen, setIsSyncModalOpen] = useState(false);
  const [connections, setConnections] = useState<any[]>([]);
  const [selectedConnectionId, setSelectedConnectionId] = useState('');
  const [loadingConnections, setLoadingConnections] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [syncFeedback, setSyncFeedback] = useState<{ type: 'success' | 'error'; message: string } | null>(null);

  const [filters, setFilters] = useState({
    page: 0,
    size: 25,
    status: '',
    severity: '',
    search: '',
    viewMode: 'actionable',
  });

  const reloadAll = () => setRefreshTick((t) => t + 1);

  // Fetch summary whenever tenant or refreshTick changes
  useEffect(() => {
    let isMounted = true;
    const fetchSummary = async () => {
      try {
        const response = await api.get('/backup/alerts/summary', {
          params: { tenantId: effectiveTenantId },
        });
        if (isMounted) setSummary(response.data);
      } catch (err) {
        console.error('Summary fetch failed:', err);
        if (isMounted) setSummary(null);
      }
    };
    if (hasTenantSelected) {
      fetchSummary();
    }
    return () => { isMounted = false; };
  }, [hasTenantSelected, effectiveTenantId, refreshTick]);

  // Fetch paginated alerts whenever filters, tenant or refreshTick change
  useEffect(() => {
    let isMounted = true;
    const fetchAlerts = async () => {
      setLoading(true);
      setError(null);
      try {
        const params: any = {
          page: filters.page,
          size: filters.size,
          sort: 'externalDetectedAt,DESC',
        };
        if (effectiveTenantId) params.tenantId = effectiveTenantId;
        if (filters.status)   params.status   = filters.status;
        if (filters.severity) params.severity  = filters.severity;
        if (filters.search)   params.search    = filters.search;
        if (filters.viewMode === 'actionable') params.isActionable = true;

        const response = await api.get('/backup/alerts', { params });
        if (isMounted) setAlertsPage(response.data);
      } catch (err) {
        console.error('Alerts fetch failed:', err);
        if (isMounted) setError('Unable to load backup alerts.');
      } finally {
        if (isMounted) setLoading(false);
      }
    };

    if (hasTenantSelected) {
      fetchAlerts();
    } else {
      setAlertsPage(null);
      setSummary(null);
    }
    return () => { isMounted = false; };
  }, [hasTenantSelected, effectiveTenantId, filters, refreshTick]);

  const handleFilterChange = (newFilters: any) => setFilters(newFilters);
  const handlePageChange   = (newPage: number)  => setFilters({ ...filters, page: newPage });

  const fetchAlertDetail = async (id: string) => {
    const response = await api.get(`/backup/alerts/${id}`, {
      params: { tenantId: effectiveTenantId },
    });
    return response.data;
  };

  const handleAcknowledge = async (id: string) => {
    try {
      await api.patch(`/backup/alerts/${id}/acknowledge`, null, { params: { tenantId: effectiveTenantId }, skipForbiddenRedirect: true });
    } catch (e) {
      alert(errorText(e, 'Failed to acknowledge the alert.'));
      return;
    }
    // Refresh both summary and page
    reloadAll();
  };

  const handleResolve = async (id: string) => {
    try {
      await api.patch(`/backup/alerts/${id}/resolve`, null, { params: { tenantId: effectiveTenantId }, skipForbiddenRedirect: true });
    } catch (e) {
      alert(errorText(e, 'Failed to resolve the alert.'));
      return;
    }
    // Refresh both summary and page
    reloadAll();
  };

  // Open Commvault Sync Modal & load tenant connections
  const handleOpenSyncModal = async () => {
    setIsSyncModalOpen(true);
    setSyncFeedback(null);
    setSelectedConnectionId('');
    setLoadingConnections(true);
    try {
      const res = await api.get('/providers', {
        params: effectiveTenantId ? { tenantId: effectiveTenantId } : {},
      });
      const allProviders = Array.isArray(res.data) ? res.data : (res.data?.content ?? []);
      // Filter only enabled Commvault backup connections for this tenant
      const commvaultList = allProviders.filter(
        (p: any) => p.providerType === 'BACKUP' && (p.providerName || '').toUpperCase() === 'COMMVAULT' && p.enabled
      );
      setConnections(commvaultList);
    } catch (err) {
      console.error('Failed to load Commvault connections', err);
      setSyncFeedback({ type: 'error', message: errorText(err, 'Failed to load provider connections for this tenant.') });
    } finally {
      setLoadingConnections(false);
    }
  };

  // Execute manual alert sync for the explicitly selected connection
  const handleExecuteSync = async () => {
    if (!selectedConnectionId) {
      setSyncFeedback({ type: 'error', message: 'Please select a Commvault connection to sync.' });
      return;
    }
    setSyncing(true);
    setSyncFeedback(null);
    try {
      const res = await api.post(
        `/backup/commvault/connections/${selectedConnectionId}/sync-alerts`,
        null,
        {
          params: effectiveTenantId ? { tenantId: effectiveTenantId } : {},
          skipForbiddenRedirect: true,
        }
      );
      const data = res.data;
      setSyncFeedback({
        type: 'success',
        message: `Sync completed: ${data.alertsImported} imported, ${data.alertsUpdated} updated, ${data.alertsSkipped} skipped (${data.feedsReceived} of ${data.totalReported} feeds processed).`,
      });
      // Refresh BOTH summary cards and alerts list
      reloadAll();
    } catch (err: any) {
      console.error('Alert sync failed', err);
      setSyncFeedback({
        type: 'error',
        message: errorText(err, 'Failed to sync alerts from the selected Commvault connection.'),
      });
    } finally {
      setSyncing(false);
    }
  };

  if (!hasTenantSelected) {
    return (
      <div className="h-full flex items-center justify-center bg-slate-100">
        <div className="text-center p-8 bg-white rounded-lg shadow-sm border border-slate-200">
          <Bell className="w-16 h-16 text-slate-300 mx-auto mb-4" />
          <h2 className="text-xl font-bold text-slate-800 mb-2">No Tenant Selected</h2>
          <p className="text-slate-500">Please select a tenant to view backup alerts.</p>
        </div>
      </div>
    );
  }

  if (error) {
    return (
      <div className="p-6 h-full bg-slate-50 flex items-center justify-center">
        <div className="bg-red-50 text-red-600 p-6 rounded-lg border border-red-200 text-center shadow-sm max-w-md">
          <h2 className="text-lg font-bold mb-2">Error</h2>
          <p className="text-sm">{error}</p>
        </div>
      </div>
    );
  }

  return (
    <div className="h-full bg-slate-100 overflow-auto">
      <BackupAlertsWorkspace
        summary={summary}
        alertsPage={alertsPage}
        loading={loading}
        filters={filters}
        onFilterChange={handleFilterChange}
        onPageChange={handlePageChange}
        fetchAlertDetail={fetchAlertDetail}
        onAcknowledge={handleAcknowledge}
        onResolve={handleResolve}
        onOpenSyncModal={handleOpenSyncModal}
      />

      {/* Manual Sync Modal */}
      {isSyncModalOpen && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/50 backdrop-blur-sm p-4">
          <div className="bg-white rounded-xl shadow-2xl max-w-lg w-full overflow-hidden border border-slate-200 animate-in fade-in zoom-in-95 duration-150">
            {/* Modal Header */}
            <div className="px-6 py-4 border-b border-slate-200 bg-slate-50 flex items-center justify-between">
              <div className="flex items-center space-x-3">
                <div className="p-2 bg-blue-100 text-blue-600 rounded-lg">
                  <RefreshCw className="w-5 h-5" />
                </div>
                <div>
                  <h3 className="text-lg font-bold text-slate-900">Sync Commvault Console Alerts</h3>
                  <p className="text-xs text-slate-500">Tenant: {currentTenant?.name || currentTenant?.id || 'Current Tenant'}</p>
                </div>
              </div>
              <button
                onClick={() => setIsSyncModalOpen(false)}
                disabled={syncing}
                className="p-1.5 text-slate-400 hover:text-slate-600 rounded-lg hover:bg-slate-200 transition-colors disabled:opacity-50"
              >
                <X className="w-5 h-5" />
              </button>
            </div>

            {/* Modal Body */}
            <div className="p-6 space-y-4">
              {syncFeedback && (
                <div
                  className={`p-3 rounded-lg border text-sm flex items-start space-x-2 ${
                    syncFeedback.type === 'success'
                      ? 'bg-emerald-50 border-emerald-200 text-emerald-800'
                      : 'bg-red-50 border-red-200 text-red-800'
                  }`}
                >
                  {syncFeedback.type === 'success' ? (
                    <CheckCircle2 className="w-5 h-5 text-emerald-600 flex-shrink-0 mt-0.5" />
                  ) : (
                    <AlertCircle className="w-5 h-5 text-red-600 flex-shrink-0 mt-0.5" />
                  )}
                  <div className="flex-1 leading-relaxed">{syncFeedback.message}</div>
                </div>
              )}

              {loadingConnections ? (
                <div className="py-8 text-center text-slate-500 text-sm">
                  <RefreshCw className="w-6 h-6 animate-spin mx-auto mb-2 text-blue-600" />
                  Loading Commvault connections...
                </div>
              ) : connections.length === 0 ? (
                <div className="py-6 text-center text-slate-500 text-sm bg-slate-50 rounded-lg border border-slate-200 p-4">
                  <Server className="w-8 h-8 text-slate-400 mx-auto mb-2" />
                  <p className="font-semibold text-slate-700">No active Commvault connections</p>
                  <p className="text-xs text-slate-500 mt-1">There are no enabled Commvault backup connections configured for this tenant.</p>
                </div>
              ) : (
                <div className="space-y-3">
                  <label className="block text-sm font-medium text-slate-700">
                    Select Target Commvault Connection <span className="text-red-500">*</span>
                  </label>
                  <p className="text-xs text-slate-500">
                    This tenant has {connections.length} connection{connections.length > 1 ? 's' : ''}. Select the specific connection you wish to synchronize:
                  </p>
                  <select
                    className="w-full px-3 py-2 border border-slate-300 rounded-lg text-sm focus:outline-none focus:ring-2 focus:ring-blue-500 bg-white"
                    value={selectedConnectionId}
                    onChange={(e) => setSelectedConnectionId(e.target.value)}
                    disabled={syncing}
                  >
                    <option value="">-- Choose a Connection --</option>
                    {connections.map((c) => (
                      <option key={c.id} value={c.id}>
                        {c.displayName || c.id} ({c.baseUrl})
                      </option>
                    ))}
                  </select>

                  {selectedConnectionId && (
                    <div className="p-3 bg-slate-50 border border-slate-200 rounded-lg text-xs text-slate-600 space-y-1">
                      <div><span className="font-medium text-slate-700">Connection ID:</span> {selectedConnectionId}</div>
                      <div>
                        <span className="font-medium text-slate-700">Provider URL:</span>{' '}
                        {connections.find((c) => c.id === selectedConnectionId)?.baseUrl || '—'}
                      </div>
                    </div>
                  )}
                </div>
              )}
            </div>

            {/* Modal Footer */}
            <div className="px-6 py-3 border-t border-slate-200 bg-slate-50 flex items-center justify-end space-x-3">
              <button
                type="button"
                onClick={() => setIsSyncModalOpen(false)}
                disabled={syncing}
                className="px-4 py-2 border border-slate-300 rounded-lg text-sm font-medium text-slate-700 hover:bg-slate-100 transition-colors disabled:opacity-50"
              >
                Close
              </button>
              {connections.length > 0 && (
                <button
                  type="button"
                  onClick={handleExecuteSync}
                  disabled={!selectedConnectionId || syncing}
                  className="inline-flex items-center px-4 py-2 bg-blue-600 hover:bg-blue-700 text-white rounded-lg text-sm font-medium transition-colors disabled:opacity-50 disabled:cursor-not-allowed shadow-sm"
                >
                  {syncing ? (
                    <>
                      <RefreshCw className="w-4 h-4 mr-2 animate-spin" />
                      Syncing...
                    </>
                  ) : (
                    'Start Sync'
                  )}
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
};

export default BackupAlerts;
