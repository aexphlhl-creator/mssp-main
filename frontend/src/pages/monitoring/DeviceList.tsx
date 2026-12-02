import React, { useEffect, useState } from 'react';
import { api } from '../../api/axios';
import { LoadingSpinner } from '../../components/ui/LoadingSpinner';
import { Link } from 'react-router-dom';
import { SyncDevicesModal } from './components/SyncDevicesModal';
import { DeleteDeviceDialog } from './components/DeleteDeviceDialog';
import { RefreshCw } from 'lucide-react';
import { ENABLE_DEVICE_UI_MOCK, mockDeviceData } from './mockDeviceData';
import { RoleGuard } from '../../components/auth/RoleGuard';
import { dataStatusView, formatDataDetail, monitoringMapping, NO_DATA_RECEIVED, notCheckedReason } from './dataStatus';

const PLATFORM_ROLES = ['ROLE_PLATFORM_ADMIN', 'ROLE_PLATFORM_TECH'];

/** CPU / Mem / Disk, told apart from values the provider could not give (see dataStatus.ts). */
const MetricCells = ({ device }: { device: any }) => {
  const mapping = monitoringMapping(device.providerMappings);
  const view = dataStatusView(mapping);
  const detail = formatDataDetail(mapping?.dataDetail) || undefined;
  if (view?.values === 'hide') {
    return <span className={`px-2 py-0.5 rounded text-[11px] font-medium ${view.badge}`} title={detail}>{view.label}</span>;
  }
  const cell = (name: string, value: number | null | undefined) => (
    <span title={value == null && detail ? `${name}: ${detail}` : name}>{value != null ? `${value.toFixed(1)}%` : '—'}</span>
  );
  return (
    <div className="flex items-center space-x-2 text-xs">
      <span className={`flex space-x-2 ${view?.values === 'dim' ? 'opacity-50' : ''}`}>
        {cell('CPU', device.cpuUsage)}
        <span className="text-gray-300">|</span>
        {cell('Memory', device.memoryUsage)}
        <span className="text-gray-300">|</span>
        {cell('Disk space used', device.diskUsage)}
      </span>
      {view && view.values !== 'show' && (
        <span className={`px-1.5 py-0.5 rounded text-[10px] font-medium ${view.badge}`} title={detail}>{view.label}</span>
      )}
    </div>
  );
};

const DeviceList = () => {
  const [devices, setDevices] = useState<any[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(false);
  
  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState('');
  const [siteFilter, setSiteFilter] = useState('');
  const [providerFilter, setProviderFilter] = useState('');
  const [syncStatusFilter, setSyncStatusFilter] = useState('');
  
  const [sites, setSites] = useState<any[]>([]);
  const [providers, setProviders] = useState<any[]>([]);
  
  const [isSyncModalOpen, setIsSyncModalOpen] = useState(false);
  const [deletingDevice, setDeletingDevice] = useState<any>(null);

  // quiet: no spinner, which would replace the table (and close an open dialog) on every refresh
  const fetchDevices = (quiet = false) => {
    if (!quiet) setLoading(true);
    api.get('/monitoring/devices')
      .then(res => {
        let fetchedDevices = res.data.content || res.data;
        if (ENABLE_DEVICE_UI_MOCK) {
          fetchedDevices = [mockDeviceData, ...fetchedDevices];
        }
        setDevices(fetchedDevices);
        setLoadError(false);
      })
      .catch(err => {
        console.error(err);
        if (!quiet) setLoadError(true); // a failed refresh keeps the list it has
      })
      .finally(() => { if (!quiet) setLoading(false); });
  };

  const fetchFilters = () => {
    api.get('/monitoring/sites')
      .then(res => setSites(res.data.content || res.data))
      .catch(err => console.error(err));
    api.get('/providers')
      .then(res => setProviders(res.data || []))
      .catch(err => console.error(err));
  };

  useEffect(() => {
    fetchDevices();
    fetchFilters();
    // the sync stores new values every minute; a hidden tab skips it: the list costs several queries per device
    const timer = setInterval(() => { if (!document.hidden) fetchDevices(true); }, 60_000);
    return () => clearInterval(timer);
  }, []);

  if (loading) return <LoadingSpinner />;

  const filteredDevices = devices.filter(device => {
    if (search && !device.hostname.toLowerCase().includes(search.toLowerCase()) && !(device.ipAddress && device.ipAddress.includes(search))) return false;
    if (statusFilter && device.status !== statusFilter) return false;
    if (siteFilter && device.siteId !== siteFilter) return false;
    if (providerFilter && (!device.providerMappings || !device.providerMappings.some((m:any) => m.providerConnectionId === providerFilter))) return false;
    if (syncStatusFilter && (!device.providerMappings || !device.providerMappings.some((m:any) => m.syncStatus === syncStatusFilter))) return false;
    return true;
  });

  return (
    <div className="flex flex-col h-full relative">
      <div className="flex justify-between items-center mb-6">
        <h1 className="text-2xl font-bold text-slate-800">Devices</h1>
        <RoleGuard roles={PLATFORM_ROLES}>
        <div className="flex items-center space-x-3">
          <button 
            onClick={() => setIsSyncModalOpen(true)}
            className="flex items-center px-4 py-2 bg-indigo-50 text-indigo-700 hover:bg-indigo-100 font-medium rounded-md text-sm border border-indigo-200 transition-colors"
          >
            <RefreshCw className="w-4 h-4 mr-2" />
            Import Devices
          </button>
        </div>
        </RoleGuard>
      </div>
      
      {/* Filters */}
      <div className="bg-white p-4 rounded-lg shadow-sm border border-slate-200 mb-6 flex flex-wrap gap-4">
        <div className="flex-1 min-w-[200px]">
          <input
            type="text"
            placeholder="Search by hostname or IP..."
            className="w-full rounded-md border-gray-300 shadow-sm focus:border-indigo-500 focus:ring-indigo-500 sm:text-sm"
            value={search}
            onChange={e => setSearch(e.target.value)}
          />
        </div>
        
        <div className="w-48">
          <select
            className="w-full rounded-md border-gray-300 shadow-sm focus:border-indigo-500 focus:ring-indigo-500 sm:text-sm"
            value={siteFilter}
            onChange={e => setSiteFilter(e.target.value)}
          >
            <option value="">All Sites</option>
            {sites.map(site => (
              <option key={site.id} value={site.id}>{site.name}</option>
            ))}
          </select>
        </div>
        
        <div className="w-48">
          <select
            className="w-full rounded-md border-gray-300 shadow-sm focus:border-indigo-500 focus:ring-indigo-500 sm:text-sm"
            value={providerFilter}
            onChange={e => setProviderFilter(e.target.value)}
          >
            <option value="">All Providers</option>
            {providers.map(provider => (
              <option key={provider.id} value={provider.id}>{provider.displayName || provider.providerName}</option>
            ))}
          </select>
        </div>
        
        <div className="w-48">
          <select
            className="w-full rounded-md border-gray-300 shadow-sm focus:border-indigo-500 focus:ring-indigo-500 sm:text-sm"
            value={statusFilter}
            onChange={e => setStatusFilter(e.target.value)}
          >
            <option value="">All Statuses</option>
            <option value="ONLINE">Online</option>
            <option value="OFFLINE">Offline</option>
            <option value="WARNING">Warning</option>
            <option value="UNKNOWN">Unknown</option>
          </select>
        </div>
        
        <div className="w-48">
          <select
            className="w-full rounded-md border-gray-300 shadow-sm focus:border-indigo-500 focus:ring-indigo-500 sm:text-sm"
            value={syncStatusFilter}
            onChange={e => setSyncStatusFilter(e.target.value)}
          >
            <option value="">All Sync Status</option>
            <option value="SYNCED">Synced</option>
            <option value="STALE">Stale (gone from provider)</option>
            <option value="PENDING">Pending</option>
          </select>
        </div>
      </div>

      <div className="bg-white shadow-sm rounded-lg border border-slate-200 overflow-hidden flex-1 flex flex-col">
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-gray-200">
            <thead className="bg-gray-50">
              <tr>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Device</th>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Status</th>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Site</th>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Alerts</th>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">CPU / Mem / Disk space</th>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Last Data Received</th>
                <th className="px-3 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Provider</th>
                <RoleGuard roles={PLATFORM_ROLES}>
                  {/* pinned: the table is wider than most screens, and Delete must not need scrolling to */}
                  <th className="sticky right-0 border-l border-gray-200 bg-gray-50 px-3 py-3"><span className="sr-only">Actions</span></th>
                </RoleGuard>
              </tr>
            </thead>
            <tbody className="bg-white divide-y divide-gray-200">
              {loadError ? (
                <tr>
                  <td colSpan={8} className="px-6 py-12 text-center text-sm text-red-600">
                    Could not load devices. Reload the page to try again.
                  </td>
                </tr>
              ) : filteredDevices.length === 0 && devices.length === 0 ? (
                <tr>
                  <td colSpan={8} className="px-6 py-16 text-center">
                    <h2 className="text-xl font-medium text-gray-900 mb-2">No devices yet</h2>
                    <p className="text-gray-500 mb-6">Your connected providers have not synchronized any devices into MSP Portal.</p>
                    <div className="flex justify-center space-x-4">
                      <RoleGuard roles={PLATFORM_ROLES}>
                      <button 
                        onClick={() => setIsSyncModalOpen(true)}
                        className="flex items-center px-4 py-2 bg-indigo-600 text-white hover:bg-indigo-700 font-medium rounded-md shadow-sm transition-colors"
                      >
                        <RefreshCw className="w-4 h-4 mr-2" />
                        Import Devices
                      </button>
                      <Link to="/settings/providers" className="flex items-center px-4 py-2 bg-white border border-gray-300 text-gray-700 hover:bg-gray-50 font-medium rounded-md shadow-sm transition-colors">
                        View Providers
                      </Link>
                      </RoleGuard>
                    </div>
                  </td>
                </tr>
              ) : filteredDevices.length === 0 ? (
                <tr>
                  <td colSpan={8} className="px-6 py-12 text-center text-sm text-gray-500">
                    No devices match the current filters.
                  </td>
                </tr>
              ) : (
                filteredDevices.map(device => (
                  <tr key={device.id} className="bg-white hover:bg-gray-50">
                    <td className="px-3 py-3 text-sm">
                      {/* long names are cut with "…" and shown in full on hover, so they never widen the table */}
                      <Link to={`/devices/${device.id}`} title={device.hostname} className="block max-w-[14rem] truncate font-medium text-indigo-600">{device.hostname}</Link>
                      <span className="block max-w-[14rem] truncate text-xs text-gray-500" title={`${device.deviceType || 'Unknown type'} · ${device.ipAddress || 'no IP'}`}>
                        {device.deviceType || 'Unknown type'} · {device.ipAddress || 'no IP'}
                      </span>
                    </td>
                    <td className="px-3 py-3 whitespace-nowrap text-sm">
                      {device.monitoringEnabled === false ? (
                        <span className="px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full bg-slate-100 text-slate-500" title="Monitoring is disabled for this host in the provider">
                          NOT MONITORED
                        </span>
                      ) : (
                      <span title={notCheckedReason(device.providerMappings)}
                        className={`px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full ${notCheckedReason(device.providerMappings) ? 'opacity-50' : ''}
                        ${device.status === 'ONLINE' ? 'bg-emerald-100 text-emerald-800' : 
                          device.status === 'OFFLINE' ? 'bg-gray-100 text-gray-800' : 
                          device.status === 'WARNING' ? 'bg-amber-100 text-amber-800' : 
                          'bg-slate-100 text-slate-800'}`}>
                        {device.status === 'ONLINE' ? '🟢 ' : device.status === 'OFFLINE' ? '🔴 ' : device.status === 'WARNING' ? '🟡 ' : '⚪ '}{device.status || 'UNKNOWN'}
                      </span>
                      )}
                    </td>
                    <td className="px-3 py-3 text-sm text-gray-700">
                      <span className="block max-w-[10rem] truncate" title={device.siteName || undefined}>{device.siteName || '—'}</span>
                    </td>
                    <td className="px-3 py-3 whitespace-nowrap text-sm">
                      {device.alertCount > 0 ? (
                         // amber once every active alert has someone on it, red while one is still unacknowledged
                         <span className={`px-2 py-1 rounded text-xs font-semibold ${device.acknowledgedAlertCount === device.alertCount ? 'bg-amber-100 text-amber-800' : 'bg-red-100 text-red-800'}`}
                           title={`${device.alertCount - (device.acknowledgedAlertCount ?? 0)} open · ${device.acknowledgedAlertCount ?? 0} acknowledged`}>
                           {device.alertCount} Alerts
                         </span>
                      ) : (
                         <span className="text-gray-400">—</span>
                      )}
                    </td>
                    <td className="px-3 py-3 whitespace-nowrap text-sm text-gray-500">
                      <MetricCells device={device} />
                    </td>
                    <td className="px-3 py-3 whitespace-nowrap text-sm text-gray-500" title={device.lastDataAt ? undefined : NO_DATA_RECEIVED}>
                      {device.lastDataAt ? new Date(device.lastDataAt).toLocaleString() : '—'}
                    </td>
                    <td className="px-3 py-3 text-sm text-gray-500">
                      {device.providerMappings && device.providerMappings.length > 0 ? (
                        <div className="flex flex-col gap-1.5">
                          {device.providerMappings.map((m: any) => (
                            <div key={m.providerConnectionId} className="flex flex-col">
                              <span className="flex items-center gap-1.5">
                                <span className="text-xs font-medium text-slate-700 max-w-[9rem] truncate" title={m.providerDisplayName || m.providerName}>
                                  {m.providerDisplayName || m.providerName}
                                </span>
                                <span className={`px-1.5 py-0.5 text-[10px] leading-3 font-semibold rounded-full ${
                                  m.syncStatus === 'SYNCED' ? 'bg-emerald-100 text-emerald-800' :
                                  m.syncStatus === 'ERROR' ? 'bg-red-100 text-red-800' :
                                  'bg-amber-100 text-amber-800'
                                }`}>
                                  {m.syncStatus}
                                </span>
                              </span>
                              <span className="text-[10px] text-slate-400 truncate max-w-[9rem]" title={`Resource: ${m.externalResourceId}`}>
                                ID: {m.externalResourceId}
                              </span>
                            </div>
                          ))}
                        </div>
                      ) : (
                        <span className="text-gray-400">—</span>
                      )}
                    </td>
                    <RoleGuard roles={PLATFORM_ROLES}>
                      <td className="sticky right-0 border-l border-gray-200 bg-inherit px-3 py-3 whitespace-nowrap text-right">
                        <button
                          onClick={() => setDeletingDevice(device)}
                          aria-label={`Delete ${device.hostname}`}
                          className="px-2.5 py-1 bg-white border border-red-300 text-red-700 rounded text-xs font-medium hover:bg-red-50"
                        >
                          Delete
                        </button>
                      </td>
                    </RoleGuard>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>
      
      <SyncDevicesModal 
        isOpen={isSyncModalOpen} 
        onClose={() => setIsSyncModalOpen(false)} 
        onComplete={() => fetchDevices()}
      />

      {deletingDevice && (
        <DeleteDeviceDialog
          device={deletingDevice}
          onClose={() => setDeletingDevice(null)}
          onDeleted={() => { setDeletingDevice(null); fetchDevices(true); }}
        />
      )}
    </div>
  );
};

export default DeviceList;
