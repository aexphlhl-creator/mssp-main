import React, { useEffect, useState } from 'react';
import { 
  Plus, Settings, RefreshCw, CheckCircle, XCircle,
  Trash2, Key
} from 'lucide-react';
import { api, errorText } from '../../../api/axios';
import { useAuthStore } from '../../../store/authStore';
import { useTenantStore } from '../../../store/tenantStore';

interface ProviderConnection {
  id: string;
  providerType: 'BACKUP' | 'MONITORING' | 'SECURITY';
  providerName: string;
  displayName?: string;
  baseUrl: string;
  commvaultConnectIp?: string | null;
  commvaultTrustedCertConfigured?: boolean;
  authenticationType: string;
  status: 'CONNECTED' | 'READY_FOR_CREDENTIALS' | 'CONNECTION_FAILED' | 'ERROR' | 'NOT_CONFIGURED';
  enabled: boolean;
  capabilities: string[];
  lastSyncAt?: string;
  lastSuccessfulSyncAt?: string;
  syncOverdue?: boolean;
  lastError?: string;
  lastFailure?: { at: string; status: string; message?: string } | null; // kept after a recovery
  createdAt: string;
  credentialConfigured: boolean;
  scopeGroupIds?: string[];
  allGroups?: boolean; // saved before groups had to be ticked: reads every group until its groups are saved
  providerVersion?: string;
}

/** One run from GET /monitoring/connections/{id}/sync-runs */
interface SyncRun {
  runId: string;
  status: string;
  startedAt: string;
  completedAt?: string;
  hostsFetched?: number;
  devicesUpdated?: number;
  alertsOpened?: number;
  hostsNotImported?: number;
  // Metric history counters (docs/THIET_KE_METRIC_1_PHUT.md §8)
  devicesDeferred?: number;
  devicesFailed?: number;
  backfillPending?: number;
  oldestGapAt?: string;
  maxLagSeconds?: number;
  snapshotsInserted?: number;
  snapshotsUpdated?: number;
  snapshotsUnchanged?: number;
  snapshotsRejectedOlder?: number;
  recomputedMinutesChanged?: number;
  anomalies?: number;
  historyRowsRead?: number;
  phase1Ms?: number;
  phase1BudgetMs?: number;
  lockRetries?: number;
  lockFailures?: number;
  timeoutRetries?: number;
  timeoutFailures?: number;
  error?: string;
  errors: { step: string; message: string; occurredAt: string }[];
}

type CredentialField = { name: string; label: string; type: string; required: boolean };

const PROVIDER_METADATA: Record<string, {
  displayName: string;
  type: 'BACKUP' | 'MONITORING' | 'SECURITY';
  authType: 'USERNAME_PASSWORD' | 'API_KEY' | 'TOKEN' | 'BASIC_AUTH';
  fields: CredentialField[];
  capabilities?: string[]; // only providers the backend registry does not know; the others' come from their code
  tokenAuth?: boolean; // also accepts an API token instead of username/password
}> = {
  ZABBIX: {
    displayName: 'Zabbix',
    type: 'MONITORING',
    authType: 'USERNAME_PASSWORD',
    fields: [
      { name: 'username', label: 'Username', type: 'text', required: true },
      { name: 'password', label: 'Password', type: 'password', required: true }
    ],
    tokenAuth: true
  },
  COMMVAULT: {
    displayName: 'Commvault',
    type: 'BACKUP',
    authType: 'USERNAME_PASSWORD',
    fields: [
      { name: 'username', label: 'Username', type: 'text', required: true },
      { name: 'password', label: 'Password', type: 'password', required: true }
    ],
    capabilities: ['BACKUP_JOBS']
  },
  COUNTERCRAFT: {
    displayName: 'CounterCraft',
    type: 'SECURITY',
    authType: 'API_KEY',
    fields: [
      { name: 'apiKey', label: 'API Key', type: 'password', required: true }
    ],
    capabilities: ['SECURITY_EVENTS']
  },
  WAZUH: {
    displayName: 'Wazuh',
    type: 'SECURITY',
    authType: 'USERNAME_PASSWORD',
    fields: [
      { name: 'username', label: 'Username', type: 'text', required: true },
      { name: 'password', label: 'Password', type: 'password', required: true }
    ],
    capabilities: ['SECURITY_EVENTS', 'VULNERABILITY']
  }
};

const TOKEN_FIELDS: CredentialField[] = [{ name: 'apiToken', label: 'API Token', type: 'password', required: true }];

const credentialFields = (providerKey: string, authMode: string) =>
  PROVIDER_METADATA[providerKey]?.tokenAuth && authMode === 'API_TOKEN' ? TOKEN_FIELDS : PROVIDER_METADATA[providerKey]?.fields || [];

// '' when the secret field is empty, so an edit without a new secret keeps the stored one
const buildSecret = (authType: string, values: Record<string, string>) => {
  if (authType === 'API_TOKEN') return values.apiToken || '';
  if (authType === 'API_KEY') return values.apiKey || '';
  return values.password ? `${values.username || ''}:${values.password}` : '';
};

interface HostGroup {
  externalId: string;
  name: string;
}

interface CommvaultClient {
  clientId: string;
  clientName: string;
  displayName: string;
  hostName: string;
  clientGuid: string;
}

interface CommvaultSubclient {
  subclientId: string;
  subclientName: string;
  clientId: string;
  backupsetName: string;
  appName: string;
  instanceName: string;
}

interface CommvaultBackupJob {
  jobId: string;
  clientId: string;
  subclientId: string;
  subclientName: string;
  status: string;
  backupLevel: string;
  startedAt: string | null;
  elapsedSeconds: number | null;
  percentComplete: number | null;
}

interface CommvaultBackupJobsPage {
  totalRecords: number;
  jobs: CommvaultBackupJob[];
}

interface CommvaultJobSyncResult {
  clientsSynced: number;
  jobsCreated: number;
  jobsUpdated: number;
  executionsCreated: number;
  executionsUpdated: number;
  clientsWithMoreJobs: number;
}

interface CommvaultStorageSyncResult {
  librariesSynced: number;
  librariesWithCapacity: number;
  policiesSynced: number;
  copiesSynced: number;
  warnings: string[];
}

/**
 * LS-10: runs keep failing, an error and no successful sync for over 5 minutes. The status badge stays the Test Health
 * result; this says the sync is failing next to it. Null when the sync is fine.
 */
const syncFailing = (p: ProviderConnection): string | null => {
  if (p.providerType !== 'MONITORING' || !p.enabled || !p.lastError) return null;
  const lastSuccess = p.lastSuccessfulSyncAt ? new Date(p.lastSuccessfulSyncAt) : null;
  if (lastSuccess && Date.now() - lastSuccess.getTime() < 5 * 60_000) return null;
  return lastSuccess ? `No successful sync since ${lastSuccess.toLocaleString()}` : 'No successful sync yet';
};

const ProviderConnections = () => {
  const [providers, setProviders] = useState<ProviderConnection[]>([]);
  const [loading, setLoading] = useState(true);
  const [providersLoadError, setProvidersLoadError] = useState<string | null>(null);
  const [showAddForm, setShowAddForm] = useState(false);
  const [selectedProvider, setSelectedProvider] = useState<ProviderConnection | null>(null);
  const [editingProvider, setEditingProvider] = useState<ProviderConnection | null>(null);

  // Form states
  const [selectedNameKey, setSelectedNameKey] = useState('ZABBIX');
  const [displayName, setDisplayName] = useState('');
  const [baseUrl, setBaseUrl] = useState('');
  const [commvaultConnectIp, setCommvaultConnectIp] = useState('');
  const [commvaultTrustedCertPem, setCommvaultTrustedCertPem] = useState('');
  const [removeCommvaultTrustedCert, setRemoveCommvaultTrustedCert] = useState(false);
  const [credentialValues, setCredentialValues] = useState<Record<string, string>>({});
  const [authMode, setAuthMode] = useState('API_TOKEN');
  const [hostGroups, setHostGroups] = useState<HostGroup[] | null>(null);
  const [hostGroupError, setHostGroupError] = useState('');
  const [scope, setScope] = useState<string[]>([]);
  // what other connections to the same server have, named; the id keeps a late answer off another connection's form
  const [takenScope, setTakenScope] = useState<{
    id: string; groups: Record<string, string>; everyGroupBy: string | null; otherConnection: string | null;
  } | null>(null);
  const [runningSyncId, setRunningSyncId] = useState<string | null>(null);
  const [syncRunResult, setSyncRunResult] = useState<{ id: string; status: string; message: string } | null>(null);
  // Keeps the connection id so a late response for another connection is never shown
  const [syncRuns, setSyncRuns] = useState<{ id: string; runs: SyncRun[] | null } | null>(null); // runs null = could not load
  const [showAllRuns, setShowAllRuns] = useState(false); // false: only slow, failed, deferred or anomalous runs
  const [openRunId, setOpenRunId] = useState<string | null>(null);
  const [testingConnectionId, setTestingConnectionId] = useState<string | null>(null);
  const [testResult, setTestResult] = useState<{ id: string; status: string; error?: string } | null>(null);
  const [commvaultClients, setCommvaultClients] = useState<{ id: string; clients: CommvaultClient[] } | null>(null);
  const [commvaultClientsError, setCommvaultClientsError] = useState<{ id: string; message: string } | null>(null);
  const [discoveringCommvaultId, setDiscoveringCommvaultId] = useState<string | null>(null);
  const [commvaultSubclients, setCommvaultSubclients] = useState<{ connectionId: string; clientId: string; items: CommvaultSubclient[] } | null>(null);
  const [commvaultSubclientsError, setCommvaultSubclientsError] = useState<{ connectionId: string; clientId: string; message: string } | null>(null);
  const [discoveringSubclients, setDiscoveringSubclients] = useState<string | null>(null);
  const [commvaultJobs, setCommvaultJobs] = useState<{ connectionId: string; clientId: string; page: CommvaultBackupJobsPage } | null>(null);
  const [commvaultJobsError, setCommvaultJobsError] = useState<{ connectionId: string; clientId: string; message: string } | null>(null);
  const [discoveringJobs, setDiscoveringJobs] = useState<string | null>(null);
  const [syncingCommvaultId, setSyncingCommvaultId] = useState<string | null>(null);
  const [commvaultSyncResult, setCommvaultSyncResult] = useState<{ id: string; result: CommvaultJobSyncResult } | null>(null);
  const [commvaultSyncError, setCommvaultSyncError] = useState<{ id: string; message: string } | null>(null);
  const [syncingCommvaultStorageId, setSyncingCommvaultStorageId] = useState<string | null>(null);
  const [commvaultStorageResult, setCommvaultStorageResult] = useState<{ id: string; result: CommvaultStorageSyncResult } | null>(null);
  const [commvaultStorageError, setCommvaultStorageError] = useState<{ id: string; message: string } | null>(null);
  const [formError, setFormError] = useState<string | null>(null); // save/update error shown inside the open form
  const [saving, setSaving] = useState(false); // a save tests the connection again, which can take a few seconds
  const [deleteError, setDeleteError] = useState<{ id: string; message: string } | null>(null);

  // MSP staff manage the connections of the tenant picked in the header; without one, their own tenant's
  const { role } = useAuthStore();
  const { currentTenant } = useTenantStore();
  const tenantParams = role?.startsWith('ROLE_PLATFORM_') && currentTenant ? { tenantId: currentTenant.id } : undefined;
  // Older backend builds omit this field entirely. They accept the edit request but silently
  // discard the per-connection IP and certificate, which makes the connection look unchanged.
  const commvaultBackendOutdated = providers.some(p =>
    p.providerName.toUpperCase() === 'COMMVAULT' && typeof p.commvaultTrustedCertConfigured !== 'boolean'
  );

  useEffect(() => {
    fetchProviders();
  }, [currentTenant?.id]);

  const fetchProviders = async () => {
    setLoading(true);
    setProvidersLoadError(null);
    try {
      const res = await api.get('/providers', { params: tenantParams });
      setProviders(res.data);
      // keep the selection but show its fresh copy (sync times, errors)
      setSelectedProvider(prev => res.data.find((p: ProviderConnection) => p.id === prev?.id) || res.data[0] || null);
    } catch (e) {
      console.error('Failed to load provider connections', e);
      setProviders([]);
      setSelectedProvider(null);
      setProvidersLoadError(errorText(e, 'Could not load provider connections.'));
    } finally {
      setLoading(false);
    }
  };

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    const meta = PROVIDER_METADATA[selectedNameKey];
    const authenticationType = meta.tokenAuth ? authMode : meta.authType;

    const payload = {
      providerType: meta.type,
      providerName: selectedNameKey,
      displayName: displayName || meta.displayName,
      baseUrl,
      commvaultConnectIp: selectedNameKey === 'COMMVAULT' ? commvaultConnectIp : undefined,
      commvaultTrustedCertPem: selectedNameKey === 'COMMVAULT' ? commvaultTrustedCertPem || undefined : undefined,
      authenticationType,
      capabilities: meta.capabilities,
      credentialSecret: buildSecret(authenticationType, credentialValues)
    };

    setFormError(null);
    setSaving(true);
    try {
      const res = await api.post('/providers', payload, { params: tenantParams });
      setSelectedProvider(res.data);
      fetchProviders(); // the version is recorded by the connection test that runs on save
      setShowAddForm(false);
      resetForm();
    } catch (err: any) {
      setFormError(errorText(err, 'Failed to save connection. Please verify configurations.'));
    } finally {
      setSaving(false);
    }
  };

  const handleUpdate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!editingProvider) return;
    if (editingProvider.providerName.toUpperCase() === 'COMMVAULT' && commvaultBackendOutdated) {
      setFormError('The backend is still running an older build. Restart the backend, then reload this page before saving the Connect IP and certificate.');
      return;
    }
    const meta = PROVIDER_METADATA[editingProvider.providerName];
    const authenticationType = meta?.tokenAuth ? authMode : editingProvider.authenticationType;

    const payload = {
      providerType: editingProvider.providerType,
      providerName: editingProvider.providerName,
      displayName: displayName || editingProvider.displayName,
      baseUrl,
      commvaultConnectIp: editingProvider.providerName.toUpperCase() === 'COMMVAULT' ? commvaultConnectIp : undefined,
      commvaultTrustedCertPem: editingProvider.providerName.toUpperCase() === 'COMMVAULT'
        ? removeCommvaultTrustedCert ? '' : commvaultTrustedCertPem || undefined : undefined,
      authenticationType,
      enabled: editingProvider.enabled,
      capabilities: meta?.capabilities || editingProvider.capabilities,
      credentialSecret: buildSecret(authenticationType, credentialValues) || undefined,
      // only sent once the group list loaded, so a failed lookup never wipes the saved scope
      // an old every-group connection with nothing ticked keeps reading every group: [] would make it read no host
      scopeGroupIds: hostGroups && !(editingProvider.allGroups && scope.length === 0) ? scope : undefined
    };

    setFormError(null);
    setSaving(true);
    try {
      await api.put(`/providers/${editingProvider.id}`, payload, { params: tenantParams });
      fetchProviders();
      setEditingProvider(null);
      resetForm();
    } catch (err: any) {
      setFormError(errorText(err, 'Failed to update provider configuration.'));
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async (id: string) => {
    if (!confirm('Are you sure you want to delete this provider connection?')) return;
    setDeleteError(null);
    try {
      await api.delete(`/providers/${id}`, { params: tenantParams });
      const updated = providers.filter(p => p.id !== id);
      setProviders(updated);
      setSelectedProvider(updated.length > 0 ? updated[0] : null);
    } catch (err: any) {
      setDeleteError({ id, message: errorText(err, 'Failed to delete provider.') });
    }
  };

  const handleTestConnection = async (id: string) => {
    setTestingConnectionId(id);
    setTestResult(null);
    try {
      const res = await api.post(`/providers/${id}/test`, null, { params: tenantParams });
      setTestResult({ id, status: res.data.status, error: res.data.reason });
      fetchProviders(); // status and reported version
    } catch (err) {
      // the provider's own failures come back as a 200 with their reason; this is the portal's request failing
      setTestResult({ id, status: 'CONNECTION_FAILED', error: errorText(err, 'Could not run Test Health. Reload the page and try again.') });
    } finally {
      setTestingConnectionId(null);
    }
  };

  const handleDiscoverCommvaultClients = async (id: string) => {
    setDiscoveringCommvaultId(id);
    setCommvaultClientsError(null);
    setCommvaultClients(null);
    setCommvaultSubclients(null);
    setCommvaultSubclientsError(null);
    setCommvaultJobs(null);
    setCommvaultJobsError(null);
    try {
      const clientsRes = await api.get<CommvaultClient[]>(`/backup/commvault/connections/${id}/clients`, { params: tenantParams });
      setCommvaultClients({ id, clients: clientsRes.data });
    } catch (err) {
      setCommvaultClientsError({ id, message: errorText(err, 'Could not read Commvault clients.') });
      setDiscoveringCommvaultId(null);
      return;
    }
    setDiscoveringCommvaultId(null);
  };

  const handleDiscoverCommvaultSubclients = async (connectionId: string, clientId: string) => {
    setDiscoveringSubclients(`${connectionId}:${clientId}`);
    setCommvaultSubclients(null);
    setCommvaultSubclientsError(null);
    try {
      const res = await api.get<CommvaultSubclient[]>(
        `/backup/commvault/connections/${connectionId}/clients/${clientId}/subclients`,
        { params: tenantParams }
      );
      setCommvaultSubclients({ connectionId, clientId, items: res.data });
    } catch (err) {
      setCommvaultSubclientsError({ connectionId, clientId, message: errorText(err, 'Could not read Commvault subclients.') });
    } finally {
      setDiscoveringSubclients(null);
    }
  };

  const handleDiscoverCommvaultJobs = async (connectionId: string, clientId: string) => {
    setDiscoveringJobs(`${connectionId}:${clientId}`);
    setCommvaultJobs(null);
    setCommvaultJobsError(null);
    try {
      const res = await api.get<CommvaultBackupJobsPage>(
        `/backup/commvault/connections/${connectionId}/clients/${clientId}/backup-jobs`, { params: tenantParams });
      setCommvaultJobs({ connectionId, clientId, page: res.data });
    } catch (err) {
      setCommvaultJobsError({ connectionId, clientId, message: errorText(err, 'Could not read Commvault backup jobs.') });
    } finally {
      setDiscoveringJobs(null);
    }
  };

  const handleSyncCommvaultJobs = async (connectionId: string) => {
    setSyncingCommvaultId(connectionId);
    setCommvaultSyncResult(null);
    setCommvaultSyncError(null);
    try {
      const res = await api.post<CommvaultJobSyncResult>(
        `/backup/commvault/connections/${connectionId}/sync-jobs`, null, { params: tenantParams });
      setCommvaultSyncResult({ id: connectionId, result: res.data });
    } catch (err) {
      setCommvaultSyncError({ id: connectionId, message: errorText(err, 'Could not sync Commvault backup jobs.') });
    } finally {
      setSyncingCommvaultId(null);
    }
  };

  const handleSyncCommvaultStorage = async (connectionId: string) => {
    setSyncingCommvaultStorageId(connectionId);
    setCommvaultStorageResult(null);
    setCommvaultStorageError(null);
    try {
      const res = await api.post<CommvaultStorageSyncResult>(
        `/backup/commvault/connections/${connectionId}/sync-storage`, null, { params: tenantParams });
      setCommvaultStorageResult({ id: connectionId, result: res.data });
    } catch (err) {
      setCommvaultStorageError({ id: connectionId, message: errorText(err, 'Could not sync Commvault storage.') });
    } finally {
      setSyncingCommvaultStorageId(null);
    }
  };

  const handleRunSync = async (id: string) => {
    setRunningSyncId(id);
    setSyncRunResult(null);
    try {
      const res = await api.post(`/monitoring/connections/${id}/sync`, null, { params: tenantParams });
      const r = res.data;
      setSyncRunResult({
        id,
        status: r.status,
        message: r.error || `${r.hostsFetched ?? 0} hosts fetched, ${r.devicesUpdated ?? 0} devices updated, ${r.alertsOpened ?? 0} new alerts.${r.hostsNotImported ? ` ${r.hostsNotImported} hosts not imported yet: use Import Devices on the Devices page.` : ''}`
      });
    } catch (err: any) {
      setSyncRunResult({
        id,
        status: 'FAILED',
        message: err.response?.status === 409 ? 'A sync for this connection is already running.' : errorText(err, 'Sync request failed.')
      });
    } finally {
      setRunningSyncId(null);
      fetchProviders(); // picks up lastSyncAt / lastError
      loadSyncRuns(id);
    }
  };

  const loadSyncRuns = async (id: string, all = showAllRuns) => {
    try {
      const res = await api.get(`/monitoring/connections/${id}/sync-runs?all=${all}`, { params: tenantParams });
      setSyncRuns({ id, runs: res.data || [] });
    } catch {
      setSyncRuns({ id, runs: null });
    }
  };

  // Sync history only exists for monitoring connections
  useEffect(() => {
    setOpenRunId(null);
    setDeleteError(null);
    if (selectedProvider?.providerType === 'MONITORING') loadSyncRuns(selectedProvider.id);
  }, [selectedProvider?.id]);
  const shownRuns = syncRuns && syncRuns.id === selectedProvider?.id ? syncRuns.runs : [];

  const startEdit = async (p: ProviderConnection) => {
    setEditingProvider(p);
    setFormError(null);
    setDisplayName(p.displayName || '');
    setBaseUrl(p.baseUrl || '');
    setCommvaultConnectIp(p.commvaultConnectIp || '');
    setCommvaultTrustedCertPem('');
    setRemoveCommvaultTrustedCert(false);
    setCredentialValues({});
    setAuthMode(p.authenticationType === 'API_TOKEN' ? 'API_TOKEN' : 'USERNAME_PASSWORD');
    setScope(p.scopeGroupIds || []);
    setHostGroups(null);
    setTakenScope(null);
    setHostGroupError('');
    if (p.capabilities?.includes('DISCOVER_SITES')) {
      // what another connection to this server has is refused when saved, so the form locks it
      api.get(`/providers/${p.id}/scope-taken`, { params: tenantParams })
        .then(res => setTakenScope({ id: p.id, groups: res.data?.groups || {}, everyGroupBy: res.data?.everyGroupBy ?? null,
          otherConnection: res.data?.otherConnection ?? null }))
        .catch(() => setTakenScope(null)); // nothing locked then: the save still checks
      try {
        const res = await api.get(`/providers/${p.id}/discover/SITE`, { params: tenantParams });
        setHostGroups(res.data || []);
      } catch (err: any) {
        setHostGroupError(errorText(err, 'Could not load host groups. Check the credential, then try again.'));
      }
    }
  };

  const resetForm = () => {
    setDisplayName('');
    setBaseUrl('');
    setCommvaultConnectIp('');
    setCommvaultTrustedCertPem('');
    setRemoveCommvaultTrustedCert(false);
    setCredentialValues({});
    setAuthMode('API_TOKEN');
    setFormError(null);
  };

  const authModeSelect = (
    <div className="md:col-span-2">
      <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">Authentication</label>
      <select
        className="w-full border border-slate-200 rounded-lg p-2.5 bg-slate-50 text-slate-700 text-sm font-semibold"
        value={authMode}
        onChange={(e) => { setAuthMode(e.target.value); setCredentialValues({}); }}
      >
        <option value="API_TOKEN">API token (recommended)</option>
        <option value="USERNAME_PASSWORD">Username and password</option>
      </select>
    </div>
  );

  const selectProviderMeta = PROVIDER_METADATA[selectedNameKey];

  const commvaultTransportFields = (existing?: ProviderConnection) => (
    <div className="md:col-span-2 grid grid-cols-1 md:grid-cols-2 gap-4 rounded-lg border border-indigo-100 bg-indigo-50/40 p-3">
      <div>
        <label className="block text-xs font-bold text-slate-500 uppercase tracking-wider mb-1">Connect IP (optional)</label>
        <input
          type="text"
          inputMode="decimal"
          className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-800 text-sm"
          placeholder="192.168.1.123"
          value={commvaultConnectIp}
          onChange={(e) => setCommvaultConnectIp(e.target.value)}
        />
        <p className="text-xs text-slate-500 mt-1">Use the IP reachable from the backend. HTTPS still checks the hostname in API Base URL.</p>
      </div>
      <div>
        <label className="block text-xs font-bold text-slate-500 uppercase tracking-wider mb-1">Trusted CA or server certificate (PEM)</label>
        <input
          type="file"
          accept=".pem,.crt,.cert,text/plain"
          className="w-full text-xs text-slate-700"
          onChange={async (e) => {
            const file = e.target.files?.[0];
            if (!file) return;
            if (file.size > 65536) {
              setFormError('Certificate file is larger than 64 KB.');
              return;
            }
            setCommvaultTrustedCertPem(await file.text());
            setRemoveCommvaultTrustedCert(false);
            setFormError(null);
          }}
        />
        <p className="text-xs text-slate-500 mt-1">
          {commvaultTrustedCertPem ? 'New certificate selected.' : existing?.commvaultTrustedCertConfigured ? 'Certificate configured; leave empty to keep it.' : 'Upload only when the server uses a private CA or self-signed certificate.'}
        </p>
        {existing?.commvaultTrustedCertConfigured && (
          <label className="flex items-center gap-2 text-xs text-slate-600 mt-2">
            <input type="checkbox" checked={removeCommvaultTrustedCert} onChange={(e) => setRemoveCommvaultTrustedCert(e.target.checked)} />
            Remove stored certificate
          </label>
        )}
      </div>
    </div>
  );

  return (
    <div className="max-w-7xl mx-auto space-y-6 animate-fadeIn">
      {/* Title section */}
      <div className="flex justify-between items-center pb-4 border-b border-slate-100">
        <div>
          <h1 className="text-3xl font-extrabold text-slate-900 tracking-tight">Provider Connections</h1>
          <p className="text-slate-500 mt-1 text-sm">
            Configure, manage, and test integrations for backup repositories, security systems, and monitoring agents.
          </p>
        </div>
        <button 
          onClick={() => { setShowAddForm(true); resetForm(); }}
          className="bg-indigo-600 hover:bg-indigo-700 text-white font-bold px-4 py-2.5 rounded-lg flex items-center shadow-sm text-sm"
        >
          <Plus className="h-4.5 w-4.5 mr-2" />
          Add Integration
        </button>
      </div>

      {commvaultBackendOutdated && (
        <div className="rounded-xl border border-amber-200 bg-amber-50 px-4 py-3 text-sm text-amber-900">
          The backend is still running an older build. Restart it, then reload this page before saving a Commvault Connect IP or certificate.
        </div>
      )}

      {/* Forms Area */}
      {showAddForm && (
        <div className="bg-white p-6 rounded-2xl shadow-sm border border-slate-200">
          <h2 className="text-lg font-bold text-slate-800 mb-4">Add New Provider</h2>
          <form onSubmit={handleCreate} className="space-y-4">
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <div>
                <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">Select Provider Type</label>
                <select 
                  className="w-full border border-slate-200 rounded-lg p-2.5 bg-slate-50 text-slate-700 text-sm font-semibold"
                  value={selectedNameKey}
                  onChange={(e) => { setSelectedNameKey(e.target.value); resetForm(); }}
                  required
                >
                  {Object.keys(PROVIDER_METADATA).map(k => (
                    <option key={k} value={k}>{PROVIDER_METADATA[k].displayName} ({PROVIDER_METADATA[k].type})</option>
                  ))}
                </select>
              </div>

              <div>
                <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">Display Name</label>
                <input 
                  type="text" 
                  className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-800 text-sm focus:ring-2 focus:ring-indigo-500 outline-none"
                  placeholder={selectProviderMeta.displayName + " Main"}
                  value={displayName}
                  onChange={(e) => setDisplayName(e.target.value)}
                />
              </div>

              <div className="md:col-span-2">
                <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">API Base URL</label>
                <input 
                  type="text" 
                  className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-800 text-sm focus:ring-2 focus:ring-indigo-500 outline-none"
                  placeholder="https://commvault-hostname/SearchSvc/CVWebService.svc"
                  value={baseUrl}
                  onChange={(e) => setBaseUrl(e.target.value)}
                  required
                />
              </div>

              {selectedNameKey === 'COMMVAULT' && commvaultTransportFields()}

              {/* Dynamic authentication fields */}
              {selectProviderMeta.tokenAuth && authModeSelect}
              {credentialFields(selectedNameKey, authMode).map(field => (
                <div key={field.name}>
                  <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">
                    {field.label}
                  </label>
                  <input 
                    type={field.type} 
                    className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-850 text-sm focus:ring-2 focus:ring-indigo-500 outline-none"
                    value={credentialValues[field.name] || ''}
                    onChange={(e) => setCredentialValues({ ...credentialValues, [field.name]: e.target.value })}
                    required={field.required}
                  />
                </div>
              ))}
            </div>

            {formError && (
              <div className="p-3 rounded-xl text-xs font-semibold flex items-start gap-2 border bg-red-50 text-red-800 border-red-200">
                <XCircle className="w-4 h-4 text-red-500 shrink-0 mt-0.5" />
                <span>{formError}</span>
              </div>
            )}

            <div className="flex justify-end gap-2 mt-6">
              <button 
                type="button" 
                onClick={() => setShowAddForm(false)}
                className="px-4 py-2 border border-slate-200 rounded-lg text-slate-650 hover:bg-slate-50 text-sm font-semibold"
              >
                Cancel
              </button>
              <button 
                type="submit" 
                disabled={saving}
                className="px-5 py-2 bg-indigo-600 text-white font-bold rounded-lg hover:bg-indigo-700 text-sm shadow-sm disabled:opacity-60"
              >
                {saving ? 'Saving...' : 'Save Connection'}
              </button>
            </div>
          </form>
        </div>
      )}

      {/* Edit Form */}
      {editingProvider && (
        <div className="bg-white p-6 rounded-2xl shadow-sm border border-slate-200">
          <h2 className="text-lg font-bold text-slate-800 mb-4">Edit Configuration: {editingProvider.displayName || editingProvider.providerName}</h2>
          <form onSubmit={handleUpdate} className="space-y-4">
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <div>
                <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">Display Name</label>
                <input 
                  type="text" 
                  className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-800 text-sm outline-none"
                  value={displayName}
                  onChange={(e) => setDisplayName(e.target.value)}
                />
              </div>

              <div>
                <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">API Base URL</label>
                <input 
                  type="text" 
                  className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-800 text-sm outline-none"
                  value={baseUrl}
                  onChange={(e) => setBaseUrl(e.target.value)}
                  required
                />
              </div>

              {editingProvider.providerName.toUpperCase() === 'COMMVAULT' && commvaultTransportFields(editingProvider)}

              {/* Dynamic authentication fields */}
              {PROVIDER_METADATA[editingProvider.providerName]?.tokenAuth && authModeSelect}
              {credentialFields(editingProvider.providerName, authMode).map(field => {
                // switching auth method needs a new secret; otherwise empty keeps the stored one
                const modeChanged = PROVIDER_METADATA[editingProvider.providerName]?.tokenAuth && authMode !== editingProvider.authenticationType;
                return (
                <div key={field.name}>
                  <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">
                    {field.label} {field.type === 'password' && !modeChanged && '(Leave empty to keep existing)'}
                  </label>
                  <input
                    type={field.type}
                    className="w-full border border-slate-200 rounded-lg p-2.5 text-slate-850 text-sm outline-none"
                    placeholder={field.type === 'password' && editingProvider.credentialConfigured && !modeChanged ? 'Configured' : ''}
                    value={credentialValues[field.name] || ''}
                    onChange={(e) => setCredentialValues({ ...credentialValues, [field.name]: e.target.value })}
                    required={field.required && (modeChanged || (field.type !== 'password' && !!credentialValues.password))}
                  />
                </div>
                );
              })}

              {/* Host group scope: which part of a shared Zabbix belongs to this tenant */}
              {editingProvider.capabilities?.includes('DISCOVER_SITES') && (() => {
                const taken = takenScope?.id === editingProvider.id ? takenScope : null;
                return (
                <div className="md:col-span-2">
                  <label className="block text-xs font-bold text-slate-400 uppercase tracking-wider mb-1">
                    Host group scope (the connection reads the hosts of the ticked groups only)
                  </label>
                  {hostGroupError ? (
                    <p className="text-xs text-red-700 bg-red-50 border border-red-100 rounded-lg p-2.5">{hostGroupError}</p>
                  ) : hostGroups === null ? (
                    <p className="text-xs text-slate-400">Loading host groups...</p>
                  ) : (
                    <div className="space-y-2">
                      {hostGroups.length === 0 ? (
                        <p className="text-xs text-slate-400">The credential cannot read any host group.</p>
                      ) : (
                        <>
                          {taken?.everyGroupBy && (
                            <p className="text-xs text-amber-700">{taken.everyGroupBy} reads every group of this server: choose its groups first, then this connection's.</p>
                          )}
                          <div className="border border-slate-200 rounded-lg p-2.5 max-h-48 overflow-y-auto grid grid-cols-1 sm:grid-cols-2 gap-1">
                            {hostGroups.map(g => {
                              const owner = taken?.groups[g.externalId];
                              // a group saved here before stays free to untick; one another connection has cannot be added
                              const locked = (!!owner || !!taken?.everyGroupBy) && !editingProvider.scopeGroupIds?.includes(g.externalId);
                              return (
                                <label key={g.externalId} className={`flex items-center gap-2 text-sm ${locked ? 'text-slate-400' : 'text-slate-700'}`}>
                                  <input
                                    type="checkbox"
                                    checked={scope.includes(g.externalId)}
                                    disabled={locked}
                                    onChange={(e) => setScope(e.target.checked ? [...scope, g.externalId] : scope.filter(id => id !== g.externalId))}
                                  />
                                  {g.name}
                                  {owner && (locked
                                    ? <span className="text-xs">(in {owner})</span>
                                    : <span className="text-xs text-amber-700">also in {owner}: untick it in one of them</span>)}
                                </label>
                              );
                            })}
                          </div>
                          {scope.length === 0 && (editingProvider.allGroups ? (
                            <p className="text-xs text-amber-700">
                              Saved before groups had to be ticked, this connection reads every group the credential can read. Tick its groups to keep only those.
                            </p>
                          ) : (
                            <p className="text-xs text-amber-700">
                              No group: this connection reads no host. Its devices go missing at its next sync, and their hosts can then be imported through another connection.
                            </p>
                          ))}
                        </>
                      )}
                    </div>
                  )}
                </div>
                );
              })()}
            </div>

            {formError && (
              <div className="p-3 rounded-xl text-xs font-semibold flex items-start gap-2 border bg-red-50 text-red-800 border-red-200">
                <XCircle className="w-4 h-4 text-red-500 shrink-0 mt-0.5" />
                <span>{formError}</span>
              </div>
            )}

            <div className="flex justify-end gap-2 mt-6">
              <button 
                type="button" 
                onClick={() => setEditingProvider(null)}
                className="px-4 py-2 border border-slate-200 rounded-lg text-slate-650 hover:bg-slate-50 text-sm font-semibold"
              >
                Cancel
              </button>
              <button 
                type="submit" 
                disabled={saving}
                className="px-5 py-2 bg-indigo-600 text-white font-bold rounded-lg hover:bg-indigo-700 text-sm shadow-sm disabled:opacity-60"
              >
                {saving ? 'Saving...' : 'Save Updates'}
              </button>
            </div>
          </form>
        </div>
      )}

      {/* Main List and details block */}
      <div className="grid grid-cols-1 lg:grid-cols-3 gap-6">
        
        {/* Table column */}
        <div className="lg:col-span-2 bg-white rounded-2xl border border-slate-200 shadow-sm overflow-hidden flex flex-col justify-between">
          <div className="overflow-x-auto">
            <table className="min-w-full divide-y divide-slate-100 text-xs text-left">
              <thead className="bg-slate-50 border-b border-slate-150 text-[10px] font-extrabold text-slate-400 uppercase tracking-wider">
                <tr>
                  <th className="px-6 py-4">Provider</th>
                  <th className="px-6 py-4">Type</th>
                  <th className="px-6 py-4">Status</th>
                  <th className="px-6 py-4 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100 bg-white">
                {providers.map((p) => {
                  const isSelected = selectedProvider?.id === p.id;
                  return (
                    <tr 
                      key={p.id} 
                      className={`hover:bg-slate-50 cursor-pointer transition-colors ${isSelected ? 'bg-slate-50 border-l-4 border-indigo-600' : ''}`}
                      onClick={() => setSelectedProvider(p)}
                    >
                      <td className="px-6 py-4">
                        <div className="flex items-center gap-2">
                          <Settings className="h-4 w-4 text-slate-400" />
                          <div>
                            <span className="font-bold text-slate-800 block">{p.displayName || p.providerName}</span>
                            <span className="text-[10px] text-slate-400 truncate max-w-[180px] block">{p.baseUrl}</span>
                          </div>
                        </div>
                      </td>
                      <td className="px-6 py-4 font-bold text-slate-600">
                        {p.providerType}
                      </td>
                      <td className="px-6 py-4">
                        <span title={p.enabled ? undefined : 'Last Test Health result; the connection is disabled'}
                          className={`inline-flex items-center px-2 py-0.5 rounded-full font-bold text-[9px] uppercase tracking-wider ${p.enabled ? '' : 'opacity-50'} ${
                          p.status === 'CONNECTED' ? 'bg-emerald-50 text-emerald-700 border border-emerald-100' :
                          p.status === 'READY_FOR_CREDENTIALS' ? 'bg-blue-50 text-blue-700 border border-blue-100' :
                          p.status === 'CONNECTION_FAILED' ? 'bg-red-50 text-red-700 border border-red-100' :
                          'bg-slate-50 text-slate-700 border border-slate-100'
                        }`}>
                          {p.status === 'CONNECTED' ? <CheckCircle className="w-2.5 h-2.5 mr-1" /> : <XCircle className="w-2.5 h-2.5 mr-1" />}
                          {p.status}
                        </span>
                        {syncFailing(p) && (
                          <span title={syncFailing(p) ?? undefined}
                            className="ml-1 inline-flex items-center px-2 py-0.5 rounded-full font-bold text-[9px] uppercase tracking-wider bg-red-50 text-red-700 border border-red-100">
                            Sync failing
                          </span>
                        )}
                        {!p.enabled && (
                          <span title="The portal does not sync this connection: its devices and alerts are not updated"
                            className="ml-1 inline-flex items-center px-2 py-0.5 rounded-full font-bold text-[9px] uppercase tracking-wider bg-amber-50 text-amber-800 border border-amber-200">
                            Disabled
                          </span>
                        )}
                      </td>
                      <td className="px-6 py-4 text-right gap-2" onClick={(e) => e.stopPropagation()}>
                        <button 
                          onClick={() => handleTestConnection(p.id)}
                          disabled={testingConnectionId === p.id}
                          className="text-indigo-600 hover:text-indigo-800 font-bold mr-3"
                        >
                          {testingConnectionId === p.id ? 'Testing...' : 'Test'}
                        </button>
                        <button 
                          onClick={() => startEdit(p)}
                          className="text-slate-500 hover:text-slate-750 font-bold"
                        >
                          Edit
                        </button>
                      </td>
                    </tr>
                  );
                })}
                {providers.length === 0 && !loading && (
                  <tr>
                    <td colSpan={4} className="px-6 py-12 text-center text-sm font-semibold text-slate-400">
                      {providersLoadError || 'No provider integrations configured.'}
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </div>

        {/* Details card column */}
        <div className="lg:col-span-1">
          {selectedProvider ? (
            <div className="bg-white rounded-2xl border border-slate-200 shadow-sm p-6 space-y-6">
              <div className="flex justify-between items-start">
                <div>
                  <h3 className="text-lg font-bold text-slate-800">
                    {selectedProvider.displayName || selectedProvider.providerName}
                  </h3>
                  <span className="text-xs text-slate-400 block mt-0.5">Connection ID: {selectedProvider.id.substring(0, 8)}</span>
                </div>
                <button 
                  onClick={() => handleDelete(selectedProvider.id)}
                  className="p-2 text-rose-500 hover:bg-rose-50 rounded-lg transition-colors"
                  title="Remove Connection"
                >
                  <Trash2 className="w-4.5 h-4.5" />
                </button>
              </div>

              {deleteError && deleteError.id === selectedProvider.id && (
                <div className="p-3 rounded-xl text-xs font-semibold flex items-start gap-2 border bg-red-50 text-red-800 border-red-200">
                  <XCircle className="w-4 h-4 text-red-500 shrink-0 mt-0.5" />
                  <span>{deleteError.message}</span>
                </div>
              )}

              {/* Status and summary */}
              <div className="p-4 bg-slate-50 rounded-xl space-y-3 border border-slate-100">
                <div className="flex justify-between items-center text-xs font-semibold text-slate-600">
                  <span>Connection Status:</span>
                  <span className={`font-bold uppercase tracking-wider px-2 py-0.5 rounded-full ${
                    selectedProvider.status === 'CONNECTED' ? 'bg-emerald-100 text-emerald-800' : 'bg-red-100 text-red-800'
                  }`}>
                    {selectedProvider.status}
                  </span>
                </div>
                {selectedProvider.providerType === 'MONITORING' && (
                  <div className="flex justify-between items-center text-xs font-semibold text-slate-600">
                    <span>Sync:</span>
                    {selectedProvider.enabled
                      ? <span className="text-slate-800">On, every minute</span>
                      : <span className="font-bold uppercase tracking-wider px-2 py-0.5 rounded-full bg-amber-100 text-amber-800"
                          title="Its devices and alerts are not updated until the connection is enabled again">Disabled</span>}
                  </div>
                )}
                <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                  <span>Authentication Type:</span>
                  <span className="font-bold text-slate-800">{selectedProvider.authenticationType}</span>
                </div>
                <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                  <span>Credentials Status:</span>
                  <span className="flex items-center text-slate-800">
                    <Key className="w-3.5 h-3.5 mr-1 text-slate-400" />
                    {selectedProvider.credentialConfigured ? 'Configured' : 'Not Configured'}
                  </span>
                </div>
                {selectedProvider.providerVersion && (
                  <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                    <span>Server Version:</span>
                    <span className="font-bold text-slate-800">{selectedProvider.providerVersion}</span>
                  </div>
                )}
                {selectedProvider.providerType === 'MONITORING' && (
                  <>
                    <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                      <span>Last Sync:</span>
                      <span className="text-slate-800">{selectedProvider.lastSyncAt ? new Date(selectedProvider.lastSyncAt).toLocaleString() : 'Never'}</span>
                    </div>
                    <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                      <span>Last Successful Sync:</span>
                      <span className="text-slate-800">{selectedProvider.lastSuccessfulSyncAt ? new Date(selectedProvider.lastSuccessfulSyncAt).toLocaleString() : 'Never'}</span>
                    </div>
                    <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                      <span>Last Failure:</span>
                      <span className="text-slate-800" title={selectedProvider.lastFailure?.message ?? undefined}>
                        {selectedProvider.lastFailure
                          ? `${new Date(selectedProvider.lastFailure.at).toLocaleString()} (${selectedProvider.lastFailure.status})`
                          : 'None'}
                      </span>
                    </div>
                    {selectedProvider.lastFailure?.message && !selectedProvider.lastError && (
                      <p className="text-xs text-slate-600 bg-slate-50 border border-slate-200 rounded-lg p-2 break-words">
                        Last failure: {selectedProvider.lastFailure.message}
                      </p>
                    )}
                    <div className="flex justify-between items-center text-xs font-semibold text-slate-650">
                      <span>Host Group Scope:</span>
                      <span className="text-slate-800">{selectedProvider.allGroups ? 'All groups (old setting)'
                        : selectedProvider.scopeGroupIds?.length ? `${selectedProvider.scopeGroupIds.length} group(s)` : 'No group (reads no host)'}</span>
                    </div>
                    {selectedProvider.syncOverdue && (
                      <p className="text-xs text-amber-800 bg-amber-50 border border-amber-200 rounded-lg p-2">
                        No sync run for over 5 minutes: the devices of this connection are not being checked.
                      </p>
                    )}
                    {syncFailing(selectedProvider) && (
                      <p className="text-xs font-bold text-red-800">Sync failing: {syncFailing(selectedProvider)}</p>
                    )}
                    {selectedProvider.lastError && (
                      <p className="text-xs text-red-700 bg-red-50 border border-red-100 rounded-lg p-2 break-words">{selectedProvider.lastError}</p>
                    )}
                  </>
                )}
              </div>

              {/* API and URL Details */}
              <div className="space-y-1.5">
                <span className="text-[10px] font-bold text-slate-400 uppercase tracking-wider block">Endpoint Configuration</span>
                <div className="flex items-center gap-1.5 p-2 bg-slate-50 rounded-lg border border-slate-100 overflow-x-auto">
                  <span className="text-xs font-bold text-slate-700 select-all whitespace-nowrap">{selectedProvider.baseUrl}</span>
                </div>
                {selectedProvider.providerName.toUpperCase() === 'COMMVAULT' && (
                  <p className="text-xs text-slate-500">
                    Connect IP: {selectedProvider.commvaultConnectIp || 'DNS'} · Custom certificate: {selectedProvider.commvaultTrustedCertConfigured ? 'configured' : 'none'}
                  </p>
                )}
              </div>

              {/* Capabilities list */}
              <div className="space-y-2">
                <span className="text-[10px] font-bold text-slate-400 uppercase tracking-wider block">Declared Provider Capabilities</span>
                <div className="flex flex-wrap gap-1.5">
                  {selectedProvider.capabilities?.map(cap => (
                    <span key={cap} className="px-2 py-1 rounded bg-indigo-50 border border-indigo-100 text-indigo-700 text-[10px] font-bold">
                      {cap}
                    </span>
                  ))}
                  {(!selectedProvider.capabilities || selectedProvider.capabilities.length === 0) && (
                    <span className="text-xs text-slate-400">No capabilities enabled.</span>
                  )}
                </div>
              </div>

              {/* Connection test triggers */}
              <div className="grid grid-cols-2 gap-2 pt-4 border-t border-slate-100">
                <button
                  onClick={() => handleTestConnection(selectedProvider.id)}
                  disabled={testingConnectionId === selectedProvider.id}
                  className="py-2.5 border border-slate-200 hover:bg-slate-50 text-slate-750 font-bold rounded-lg text-xs flex items-center justify-center transition-colors"
                >
                  <RefreshCw className={`w-3.5 h-3.5 mr-1.5 ${testingConnectionId === selectedProvider.id ? 'animate-spin' : ''}`} />
                  Test Health
                </button>
                {selectedProvider.providerType === 'MONITORING' && (
                  <button
                    onClick={() => handleRunSync(selectedProvider.id)}
                    disabled={runningSyncId === selectedProvider.id || !selectedProvider.enabled}
                    title={selectedProvider.enabled ? 'Refresh status, metrics and alerts of imported devices now'
                      : 'The connection is disabled: the portal does not sync it'}
                    className="py-2.5 border border-indigo-200 bg-indigo-50 hover:bg-indigo-100 text-indigo-700 font-bold rounded-lg text-xs flex items-center justify-center transition-colors disabled:opacity-60"
                  >
                    <RefreshCw className={`w-3.5 h-3.5 mr-1.5 ${runningSyncId === selectedProvider.id ? 'animate-spin' : ''}`} />
                    {runningSyncId === selectedProvider.id ? 'Syncing...' : 'Sync Now'}
                  </button>
                )}
                {selectedProvider.providerName.toUpperCase() === 'COMMVAULT' && (
                  <button
                    onClick={() => handleDiscoverCommvaultClients(selectedProvider.id)}
                    disabled={discoveringCommvaultId === selectedProvider.id || !selectedProvider.enabled}
                    className="py-2.5 border border-indigo-200 bg-indigo-50 hover:bg-indigo-100 text-indigo-700 font-bold rounded-lg text-xs disabled:opacity-60"
                  >
                    {discoveringCommvaultId === selectedProvider.id ? 'Loading clients...' : 'Discover Clients'}
                  </button>
                )}
                {selectedProvider.providerName.toUpperCase() === 'COMMVAULT' && role === 'ROLE_PLATFORM_ADMIN' && (
                  <button
                    onClick={() => handleSyncCommvaultJobs(selectedProvider.id)}
                    disabled={syncingCommvaultId === selectedProvider.id || !selectedProvider.enabled}
                    className="col-span-2 py-2.5 border border-indigo-200 bg-indigo-50 hover:bg-indigo-100 text-indigo-700 font-bold rounded-lg text-xs disabled:opacity-60"
                  >
                    {syncingCommvaultId === selectedProvider.id ? 'Syncing backup jobs...' : 'Sync all Commvault clients’ jobs'}
                  </button>
                )}
                {selectedProvider.providerName.toUpperCase() === 'COMMVAULT' && role === 'ROLE_PLATFORM_ADMIN' && (
                  <button
                    onClick={() => handleSyncCommvaultStorage(selectedProvider.id)}
                    disabled={syncingCommvaultStorageId === selectedProvider.id || !selectedProvider.enabled}
                    className="col-span-2 py-2.5 border border-indigo-200 bg-indigo-50 hover:bg-indigo-100 text-indigo-700 font-bold rounded-lg text-xs disabled:opacity-60"
                  >
                    {syncingCommvaultStorageId === selectedProvider.id ? 'Syncing storage...' : 'Sync Storage Policy / Library'}
                  </button>
                )}
              </div>

              {commvaultStorageResult?.id === selectedProvider.id && (
                <div className="p-3 rounded-xl border border-emerald-200 bg-emerald-50 text-emerald-800 text-xs">
                  Synced {commvaultStorageResult.result.librariesSynced} libraries ({commvaultStorageResult.result.librariesWithCapacity} with measured capacity),
                  {' '}{commvaultStorageResult.result.policiesSynced} policies and {commvaultStorageResult.result.copiesSynced} copies.
                  {commvaultStorageResult.result.warnings.map((warning, index) => <div key={index} className="mt-1 text-amber-800">{warning}</div>)}
                </div>
              )}
              {commvaultStorageError?.id === selectedProvider.id && (
                <div className="p-3 rounded-xl border border-red-200 bg-red-50 text-red-800 text-xs">{commvaultStorageError.message}</div>
              )}

              {commvaultSyncResult?.id === selectedProvider.id && (
                <div className="p-3 rounded-xl border border-emerald-200 bg-emerald-50 text-emerald-800 text-xs">
                  Synced {commvaultSyncResult.result.clientsSynced} clients: {commvaultSyncResult.result.jobsCreated} new backup jobs,
                  {' '}{commvaultSyncResult.result.executionsCreated} new executions. Updated {commvaultSyncResult.result.executionsUpdated} executions.
                  {commvaultSyncResult.result.clientsWithMoreJobs > 0 &&
                    ` ${commvaultSyncResult.result.clientsWithMoreJobs} clients have more jobs than the first page; this sync is partial.`}
                </div>
              )}
              {commvaultSyncError?.id === selectedProvider.id && (
                <div className="p-3 rounded-xl border border-red-200 bg-red-50 text-red-800 text-xs">{commvaultSyncError.message}</div>
              )}

              {/* Test Connection feedback banner */}
              {testResult && testResult.id === selectedProvider.id && (
                <div className={`p-4 rounded-xl text-xs font-semibold flex items-start gap-2 border ${
                  testResult.status === 'CONNECTED' ? 'bg-emerald-50 text-emerald-800 border-emerald-250' : 'bg-red-50 text-red-800 border-red-250'
                }`}>
                  {testResult.status === 'CONNECTED' ? (
                    <>
                      <CheckCircle className="w-4 h-4 text-emerald-500 shrink-0 mt-0.5" />
                      <div>
                        <span className="font-bold block text-emerald-900">Success!</span>
                        The provider API answered and accepted the credential.
                      </div>
                    </>
                  ) : (
                    <>
                      <XCircle className="w-4 h-4 text-red-500 shrink-0 mt-0.5" />
                      <div>
                        <span className="font-bold block text-red-900">Connection Failed</span>
                        {testResult.error || 'Unauthorized credentials or invalid URL configuration.'}
                      </div>
                    </>
                  )}
                </div>
              )}

              {commvaultClientsError?.id === selectedProvider.id && (
                <div className="p-3 rounded-xl border border-red-200 bg-red-50 text-red-800 text-xs">
                  {commvaultClientsError.message}
                </div>
              )}
              {commvaultClients?.id === selectedProvider.id && (
                <div className="rounded-xl border border-slate-200 overflow-hidden">
                  <div className="p-3 bg-slate-50 text-xs font-bold text-slate-700">
                    Commvault clients ({commvaultClients.clients.length})
                    <span className="block font-normal text-slate-500 mt-1">
                      This Commvault connection belongs to the selected tenant. Sync imports jobs for all clients visible to this connection.
                    </span>
                  </div>
                  <div className="max-h-64 overflow-y-auto divide-y divide-slate-100">
                    {commvaultClients.clients.length === 0 ? (
                      <p className="p-3 text-xs text-slate-500">No clients are visible to this credential.</p>
                    ) : commvaultClients.clients.map(client => (
                      <div key={client.clientId} className="p-3 text-xs">
                        <div className="flex items-center justify-between gap-2">
                          <div className="font-semibold text-slate-800">{client.displayName || client.clientName}</div>
                          <div className="flex gap-3">
                            <button
                              type="button"
                              onClick={() => handleDiscoverCommvaultSubclients(selectedProvider.id, client.clientId)}
                              disabled={discoveringSubclients === `${selectedProvider.id}:${client.clientId}`}
                              className="text-indigo-700 font-semibold hover:underline disabled:opacity-60"
                            >
                              {discoveringSubclients === `${selectedProvider.id}:${client.clientId}` ? 'Loading...' : 'View subclients'}
                            </button>
                            <button
                              type="button"
                              onClick={() => handleDiscoverCommvaultJobs(selectedProvider.id, client.clientId)}
                              disabled={discoveringJobs === `${selectedProvider.id}:${client.clientId}`}
                              className="text-indigo-700 font-semibold hover:underline disabled:opacity-60"
                            >
                              {discoveringJobs === `${selectedProvider.id}:${client.clientId}` ? 'Loading...' : 'View backup jobs'}
                            </button>
                          </div>
                        </div>
                        <div className="text-slate-500 mt-0.5">ID {client.clientId} · {client.hostName || client.clientName}</div>
                        {commvaultJobsError?.connectionId === selectedProvider.id && commvaultJobsError.clientId === client.clientId && (
                          <div className="mt-2 rounded border border-red-200 bg-red-50 p-2 text-red-800">{commvaultJobsError.message}</div>
                        )}
                        {commvaultJobs?.connectionId === selectedProvider.id && commvaultJobs.clientId === client.clientId && (
                          <div className="mt-2 rounded border border-slate-200 bg-white p-2 space-y-2">
                            <div className="font-semibold text-slate-700">Backup jobs, last 7 days ({commvaultJobs.page.jobs.length})</div>
                            <p className="text-slate-500">Preview of the first Commvault page. Sync imports jobs for all clients of this connection.</p>
                            {commvaultJobs.page.jobs.length === 0 ? (
                              <p className="text-slate-500">No backup jobs found for this client in the last 7 days.</p>
                            ) : commvaultJobs.page.jobs.map(job => (
                              <div key={job.jobId} className="border-t border-slate-100 pt-2">
                                <div className="font-medium text-slate-800">Job {job.jobId} · {job.status}</div>
                                <div className="text-slate-500">{job.subclientName || `Subclient ${job.subclientId || 'unknown'}`}{job.backupLevel ? ` · ${job.backupLevel}` : ''}</div>
                                <div className="text-slate-500">{job.startedAt ? new Date(job.startedAt).toLocaleString() : 'Start time unknown'}{job.percentComplete != null ? ` · ${job.percentComplete}%` : ''}</div>
                              </div>
                            ))}
                            {commvaultJobs.page.totalRecords > commvaultJobs.page.jobs.length && (
                              <p className="text-slate-500">Provider reported {commvaultJobs.page.totalRecords} records before filtering or paging.</p>
                            )}
                          </div>
                        )}
                        {commvaultSubclientsError?.connectionId === selectedProvider.id && commvaultSubclientsError.clientId === client.clientId && (
                          <div className="mt-2 rounded border border-red-200 bg-red-50 p-2 text-red-800">{commvaultSubclientsError.message}</div>
                        )}
                        {commvaultSubclients?.connectionId === selectedProvider.id && commvaultSubclients.clientId === client.clientId && (
                          <div className="mt-2 rounded border border-slate-200 bg-white p-2 space-y-2">
                            <div className="font-semibold text-slate-700">Subclients ({commvaultSubclients.items.length})</div>
                            {commvaultSubclients.items.length === 0 ? (
                              <p className="text-slate-500">No subclients are configured for this client.</p>
                            ) : commvaultSubclients.items.map(item => (
                              <div key={item.subclientId} className="border-t border-slate-100 pt-2">
                                <div className="font-medium text-slate-800">{item.subclientName} · ID {item.subclientId}</div>
                                <div className="text-slate-500">{item.appName || 'Unknown application'} · {item.backupsetName || 'Unknown backup set'}</div>
                              </div>
                            ))}
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                </div>
              )}

              {syncRunResult && syncRunResult.id === selectedProvider.id && (
                <div className={`p-3 rounded-xl text-xs font-semibold border ${
                  syncRunResult.status === 'COMPLETED' ? 'bg-emerald-50 text-emerald-800 border-emerald-200' :
                  syncRunResult.status === 'PARTIAL' ? 'bg-amber-50 text-amber-800 border-amber-200' :
                  'bg-red-50 text-red-800 border-red-200'
                }`}>
                  <span className="font-bold block">Sync {syncRunResult.status}</span>
                  {syncRunResult.message}
                </div>
              )}

              {/* Sync history: one row per run, click a run to see the errors of its failed steps */}
              {selectedProvider.providerType === 'MONITORING' && (
                <div className="space-y-1.5">
                  <div className="flex items-center justify-between">
                    <span className="text-[10px] font-bold text-slate-400 uppercase tracking-wider">Sync History</span>
                    <button
                      type="button"
                      onClick={() => { setShowAllRuns(!showAllRuns); loadSyncRuns(selectedProvider.id, !showAllRuns); }}
                      className="text-[10px] font-semibold text-indigo-600 hover:underline"
                    >
                      {showAllRuns ? 'Only slow, failed or deferred' : 'Show all'}
                    </button>
                  </div>
                  {shownRuns === null ? (
                    <p className="text-xs text-red-600">Could not load sync history.</p>
                  ) : shownRuns.length === 0 ? (
                    <p className="text-xs text-slate-400">
                      {showAllRuns ? 'No sync has run yet.' : 'No slow, failed or deferred runs. Use Show all to see every run.'}
                    </p>
                  ) : (
                    <ul className="border border-slate-100 rounded-lg divide-y divide-slate-100 max-h-72 overflow-y-auto">
                      {shownRuns.map(run => (
                        <li key={run.runId} className="text-xs">
                          <button
                            type="button"
                            onClick={() => setOpenRunId(openRunId === run.runId ? null : run.runId)}
                            className="w-full text-left px-3 py-2 hover:bg-slate-50 flex items-center gap-2"
                            aria-expanded={openRunId === run.runId}
                          >
                            <span className={`px-1.5 py-0.5 rounded font-bold text-[10px] ${
                              run.status === 'COMPLETED' ? 'bg-emerald-100 text-emerald-800' :
                              run.status === 'PARTIAL' ? 'bg-amber-100 text-amber-800' :
                              run.status === 'FAILED' ? 'bg-red-100 text-red-800' : 'bg-slate-100 text-slate-700'
                            }`}>{run.status}</span>
                            <span className="text-slate-700">{new Date(run.startedAt).toLocaleString()}</span>
                            <span className="ml-auto text-slate-400">{run.hostsFetched ?? 0} hosts · {run.alertsOpened ?? 0} new alerts{run.hostsNotImported ? ` · ${run.hostsNotImported} not imported` : ''}{run.devicesDeferred ? ` · ${run.devicesDeferred} over budget` : ''}{run.devicesFailed ? ` · ${run.devicesFailed} failed` : ''}</span>
                          </button>
                          {openRunId === run.runId && (
                            <div className="px-3 pb-2 text-slate-600 space-y-1">
                              <p>{run.devicesUpdated ?? 0} devices updated{run.completedAt && `, finished ${new Date(run.completedAt).toLocaleTimeString()}`}</p>
                              {!!run.hostsNotImported && <p className="text-amber-700">{run.hostsNotImported} hosts in the provider are not imported through this connection yet. Use Import Devices on the Devices page.</p>}
                              {/* phase1Ms is set only when the metric history step ran: older runs have no history counters */}
                              {run.phase1Ms != null && <p>
                                Snapshots: {run.snapshotsInserted ?? 0} new, {run.snapshotsUpdated ?? 0} updated, {run.snapshotsUnchanged ?? 0} unchanged
                                {!!run.snapshotsRejectedOlder && `, ${run.snapshotsRejectedOlder} older rejected`}
                                {run.maxLagSeconds != null && ` · data lag max ${run.maxLagSeconds} s`}
                              </p>}
                              {!!run.devicesDeferred && <p className="text-amber-700">Over budget: {run.devicesDeferred} devices deferred, out of time in this run; they catch up in the next one.</p>}
                              {!!run.devicesFailed && <p className="text-red-700">{run.devicesFailed} devices failed to update their metric history (see the errors below or the device's data status).</p>}
                              {!!run.backfillPending && (
                                <p className="text-amber-700">
                                  Backfill: {run.backfillPending} devices still filling their history
                                  {run.oldestGapAt && `, oldest gap from ${new Date(run.oldestGapAt).toLocaleString()}`}.
                                </p>
                              )}
                              {run.phase1Ms != null && <p className="text-[10px] text-slate-400">
                                Rows read {run.historyRowsRead ?? 0} · phase 1 {run.phase1Ms}{run.phase1BudgetMs != null && ` of ${run.phase1BudgetMs}`} ms · anomalies {run.anomalies ?? 0}
                                {' '}· recomputed {run.recomputedMinutesChanged ?? 0} · lock retries {run.lockRetries ?? 0}/{run.lockFailures ?? 0} failed
                                {' '}· timeout retries {run.timeoutRetries ?? 0}/{run.timeoutFailures ?? 0} failed
                              </p>}
                              {run.errors.length === 0 && !run.error && <p className="text-slate-400">No errors.</p>}
                              {run.errors.map((e, i) => (
                                <p key={i} className="text-red-700 break-words"><span className="font-semibold">{e.step}:</span> {e.message}</p>
                              ))}
                              {run.errors.length === 0 && run.error && <p className="text-red-700 break-words">{run.error}</p>}
                            </div>
                          )}
                        </li>
                      ))}
                    </ul>
                  )}
                </div>
              )}

            </div>
          ) : (
            <div className="bg-slate-50 border border-dashed border-slate-200 rounded-2xl p-12 text-center text-slate-400 text-xs font-semibold h-full flex items-center justify-center">
              Select a provider to view details.
            </div>
          )}
        </div>

      </div>

    </div>
  );
};

export default ProviderConnections;
