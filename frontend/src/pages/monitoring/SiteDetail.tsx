import React, { useEffect, useState, useCallback } from 'react';
import { NO_DATA_RECEIVED } from './dataStatus';
import { api } from '../../api/axios';
import { LoadingSpinner } from '../../components/ui/LoadingSpinner';
import { useParams, Link, useNavigate } from 'react-router-dom';
import { Site } from '../../types/monitoring';
import { ProviderResourceMapping } from '../../types/integration';
import { integrationApi } from '../../api/integration';
import EditSiteModal from './components/EditSiteModal';
import DiscoverResourcesModal from './components/DiscoverResourcesModal';
import { RoleGuard } from '../../components/auth/RoleGuard';
import AlertList from './AlertList';

const PLATFORM_ROLES = ['ROLE_PLATFORM_ADMIN', 'ROLE_PLATFORM_TECH'];

const SiteDetail = () => {
  const { id } = useParams();
  const navigate = useNavigate();
  const [site, setSite] = useState<Site | null>(null);
  const [devices, setDevices] = useState<any[]>([]);
  const [tickets, setTickets] = useState<any[]>([]);
  const [mappings, setMappings] = useState<ProviderResourceMapping[]>([]);
  
  const [loading, setLoading] = useState(true);
  const [devicesLoading, setDevicesLoading] = useState(true);
  const [ticketsLoading, setTicketsLoading] = useState(true);
  const [mappingsLoading, setMappingsLoading] = useState(true);
  
  const [activeTab, setActiveTab] = useState('DEVICES');
  
  const [isEditModalOpen, setIsEditModalOpen] = useState(false);
  const [isDiscoverModalOpen, setIsDiscoverModalOpen] = useState(false);

  // Device filtering and pagination state
  const [deviceSearch, setDeviceSearch] = useState('');
  const [deviceStatusFilter, setDeviceStatusFilter] = useState('');
  const [deviceTypeFilter, setDeviceTypeFilter] = useState('');
  const [devicePage, setDevicePage] = useState(1);
  const devicesPerPage = 5;

  // Ticket filtering and pagination state
  const [ticketSearch, setTicketSearch] = useState('');
  const [ticketStatusFilter, setTicketStatusFilter] = useState('');
  const [ticketPriorityFilter, setTicketPriorityFilter] = useState('');
  const [ticketPage, setTicketPage] = useState(1);
  const ticketsPerPage = 5;

  const fetchSite = useCallback(() => {
    if (!id) return;
    setLoading(true);
    api.get(`/monitoring/sites/${id}`)
      .then(res => setSite(res.data))
      .catch(err => console.error(err))
      .finally(() => setLoading(false));
  }, [id]);

  const fetchDevices = useCallback(() => {
    if (!id) return;
    setDevicesLoading(true);
    api.get(`/monitoring/devices?siteId=${id}`)
      .then(res => setDevices(res.data.content || res.data))
      .catch(err => console.error(err))
      .finally(() => setDevicesLoading(false));
  }, [id]);

  const fetchTickets = useCallback(() => {
    if (!id) return;
    setTicketsLoading(true);
    api.get(`/tickets?siteId=${id}`)
      .then(res => setTickets(res.data.content || res.data))
      .catch(err => console.error(err))
      .finally(() => setTicketsLoading(false));
  }, [id]);

  const fetchMappings = useCallback(() => {
    if (!id) return;
    setMappingsLoading(true);
    integrationApi.getMappingsForResource("SITE", id)
      .then(res => setMappings(res))
      .catch(err => console.error(err))
      .finally(() => setMappingsLoading(false));
  }, [id]);

  const handleUnmap = async (mappingId: string) => {
    if (!window.confirm('Are you sure you want to disconnect this resource?')) return;
    try {
      await integrationApi.deleteMapping(mappingId);
      fetchMappings();
      fetchSite(); // Refresh summary metrics
    } catch (err) {
      console.error(err);
      alert('Failed to disconnect resource.');
    }
  };

  useEffect(() => {
    fetchSite();
    fetchDevices();
    fetchTickets();
    fetchMappings();
  }, [fetchSite, fetchDevices, fetchTickets, fetchMappings]);

  if (loading) return <LoadingSpinner />;
  if (!site) return (
    <div className="flex flex-col items-center justify-center h-full">
      <div className="text-xl text-gray-500 mb-4">Site not found</div>
      <button onClick={() => navigate('/sites')} className="text-blue-600 hover:underline">
        &larr; Back to Sites
      </button>
    </div>
  );

  return (
    <div className="flex flex-col h-full space-y-6 pb-12">
      {/* Header */}
      <div className="flex justify-between items-center bg-white p-6 shadow-sm rounded-lg border border-slate-200">
        <div className="flex flex-col">
          <div className="flex items-center space-x-4 mb-2">
            <button onClick={() => navigate('/sites')} className="text-gray-500 hover:text-gray-700">
              &larr; Back
            </button>
            <h1 className="text-2xl font-bold text-slate-800">{site.name}</h1>
            <span className={`px-3 py-1 inline-flex text-xs leading-5 font-semibold rounded-full ${site.status === 'ACTIVE' ? 'bg-emerald-100 text-emerald-800' : 'bg-gray-100 text-gray-800'}`}>
              {site.status}
            </span>
          </div>
          <div className="flex space-x-6 text-sm text-gray-500 ml-12">
            <div><span className="font-medium text-gray-700">ID:</span> {site.identifier || '-'}</div>
            <div><span className="font-medium text-gray-700">Location:</span> {[site.address, site.city, site.country].filter(Boolean).join(', ') || '-'}</div>
            <div><span className="font-medium text-gray-700">Timezone:</span> {site.timezone || '-'}</div>
            <div>
              <span className="font-medium text-gray-700">Last Sync:</span>{' '}
              {site.providerMappings && site.providerMappings.length > 0 
                ? (() => {
                    const latest = [...site.providerMappings]
                      .filter(m => m.lastSyncedAt)
                      .sort((a, b) => new Date(b.lastSyncedAt!).getTime() - new Date(a.lastSyncedAt!).getTime())[0];
                    return latest ? new Date(latest.lastSyncedAt!).toLocaleString() : 'Not available';
                  })()
                : 'Not available'}
            </div>
          </div>
        </div>
        <RoleGuard roles={PLATFORM_ROLES}>
          <button 
            onClick={() => setIsEditModalOpen(true)}
            className="px-4 py-2 bg-white border border-gray-300 rounded-md shadow-sm text-sm font-medium text-gray-700 hover:bg-gray-50 focus:outline-none"
          >
            Edit Site
          </button>
        </RoleGuard>
      </div>

      {/* Overview Metrics */}
      <div className="grid grid-cols-2 md:grid-cols-4 lg:grid-cols-7 gap-4">
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center">Total Devices</span>
          <span className="text-2xl font-bold text-slate-800 mt-1">{site.deviceCount}</span>
        </div>
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center border-b-4 border-b-emerald-500">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center">Online Devices</span>
          <span className="text-2xl font-bold text-emerald-600 mt-1">{site.onlineDeviceCount}</span>
        </div>
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center border-b-4 border-b-gray-400">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center">Offline Devices</span>
          <span className="text-2xl font-bold text-gray-600 mt-1">{Math.max(0, site.deviceCount - site.onlineDeviceCount)}</span>
        </div>
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center border-b-4 border-b-red-500">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center">Critical Alerts</span>
          <span className="text-2xl font-bold text-red-600 mt-1">{site.criticalAlertCount || 0}</span>
        </div>
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center border-b-4 border-b-yellow-500">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center">Warning Alerts</span>
          <span className="text-2xl font-bold text-yellow-600 mt-1">{site.warningAlertCount || 0}</span>
        </div>
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center border-b-4 border-b-blue-500">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center" title="Open, in progress or pending">Unresolved Tickets</span>
          <span className="text-2xl font-bold text-blue-600 mt-1">{site.unresolvedTicketCount || 0}</span>
        </div>
        <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-4 flex flex-col items-center justify-center">
          <span className="text-gray-500 text-sm font-medium text-center leading-tight min-h-[2.5rem] flex items-center">Provider Conns</span>
          <span className="text-2xl font-bold text-slate-800 mt-1">{site.providerMappings?.length || 0}</span>
        </div>
      </div>

      {/* Tabs. shortcut: Providers is hidden for now, its panel stays below; put 'PROVIDERS' back in the list to show it */}
      <div className="border-b border-gray-200 mb-6">
        <nav className="-mb-px flex space-x-8" aria-label="Tabs">
          {['DEVICES', 'ALERTS', 'TICKETS'].map((tab) => (
            <button
              key={tab}
              onClick={() => setActiveTab(tab)}
              className={`
                whitespace-nowrap py-4 px-1 border-b-2 font-medium text-sm
                ${activeTab === tab 
                  ? 'border-blue-500 text-blue-600' 
                  : 'border-transparent text-gray-500 hover:text-gray-700 hover:border-gray-300'
                }
              `}
            >
              {tab.charAt(0) + tab.slice(1).toLowerCase()}
            </button>
          ))}
        </nav>
      </div>

      <div className="space-y-6">
        {activeTab === 'DEVICES' && (
          /* Devices Table */
          <div className="bg-white shadow-sm rounded-lg border border-slate-200 overflow-hidden">
            <div className="p-4 border-b border-gray-200 bg-gray-50 flex flex-col sm:flex-row justify-between items-start sm:items-center space-y-3 sm:space-y-0">
              <h2 className="text-lg font-medium text-gray-900">Devices</h2>
              <div className="flex flex-wrap items-center space-x-2">
                <input
                  type="text"
                  placeholder="Search devices..."
                  className="shadow-sm focus:ring-blue-500 focus:border-blue-500 block sm:text-sm border-gray-300 rounded-md"
                  value={deviceSearch}
                  onChange={e => { setDeviceSearch(e.target.value); setDevicePage(1); }}
                />
                <select
                  className="shadow-sm focus:ring-blue-500 focus:border-blue-500 block sm:text-sm border-gray-300 rounded-md"
                  value={deviceStatusFilter}
                  onChange={e => { setDeviceStatusFilter(e.target.value); setDevicePage(1); }}
                >
                  <option value="">All Statuses</option>
                  <option value="ONLINE">Online</option>
                  <option value="OFFLINE">Offline</option>
                  <option value="UNKNOWN">Unknown</option>
                </select>
                <select
                  className="shadow-sm focus:ring-blue-500 focus:border-blue-500 block sm:text-sm border-gray-300 rounded-md"
                  value={deviceTypeFilter}
                  onChange={e => { setDeviceTypeFilter(e.target.value); setDevicePage(1); }}
                >
                  <option value="">All Types</option>
                  <option value="SERVER">Server</option>
                  <option value="WORKSTATION">Workstation</option>
                  <option value="NETWORK">Network</option>
                  <option value="STORAGE">Storage</option>
                </select>
              </div>
            </div>
            {devicesLoading ? (
              <div className="p-12 flex justify-center"><LoadingSpinner /></div>
            ) : devices.length === 0 ? (
              <div className="p-12 text-center text-gray-500">No devices discovered.</div>
            ) : (
              (() => {
                const filteredDevices = devices.filter(d => {
                  const matchSearch = (d.hostname || '').toLowerCase().includes(deviceSearch.toLowerCase()) || 
                                      (d.ipAddress || '').toLowerCase().includes(deviceSearch.toLowerCase());
                  const matchStatus = deviceStatusFilter ? d.status === deviceStatusFilter : true;
                  const matchType = deviceTypeFilter ? d.deviceType === deviceTypeFilter : true;
                  return matchSearch && matchStatus && matchType;
                });
                
                // Client-side pagination
                const totalPages = Math.ceil(filteredDevices.length / devicesPerPage);
                const currentDevices = filteredDevices.slice((devicePage - 1) * devicesPerPage, devicePage * devicesPerPage);

                return (
                  <div>
                    <div className="overflow-x-auto">
                      <table className="min-w-full divide-y divide-gray-200">
                        <thead className="bg-white">
                          <tr>
                            <th className="px-6 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Hostname</th>
                            <th className="px-6 py-3 text-center text-xs font-medium text-gray-500 uppercase tracking-wider">Type / OS</th>
                            <th className="px-6 py-3 text-center text-xs font-medium text-gray-500 uppercase tracking-wider">IP Address</th>
                            <th className="px-6 py-3 text-center text-xs font-medium text-gray-500 uppercase tracking-wider">Last Data Received</th>
                            <th className="px-6 py-3 text-center text-xs font-medium text-gray-500 uppercase tracking-wider">Status</th>
                          </tr>
                        </thead>
                        <tbody className="bg-white divide-y divide-gray-200">
                          {currentDevices.length === 0 ? (
                            <tr><td colSpan={5} className="px-6 py-4 text-center text-sm text-gray-500">No matching devices found.</td></tr>
                          ) : currentDevices.map(device => (
                            <tr key={device.id} className="hover:bg-gray-50">
                              <td className="px-6 py-4 whitespace-nowrap text-sm font-medium text-blue-600">
                                <Link to={`/devices/${device.id}`}>{device.hostname || device.displayName}</Link>
                              </td>
                              <td className="px-6 py-4 whitespace-nowrap text-sm text-center text-gray-500">
                                <div>{device.deviceType || '-'}</div>
                                {device.operatingSystem && <div className="text-xs text-gray-400">{device.operatingSystem}</div>}
                              </td>
                              <td className="px-6 py-4 whitespace-nowrap text-sm text-center text-gray-900">{device.ipAddress || '-'}</td>
                              <td className="px-6 py-4 whitespace-nowrap text-sm text-center text-gray-500" title={device.lastDataAt ? undefined : NO_DATA_RECEIVED}>
                                {device.lastDataAt ? new Date(device.lastDataAt).toLocaleString() : '-'}
                              </td>
                              <td className="px-6 py-4 whitespace-nowrap text-sm text-center">
                                <span className={`px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full ${device.status === 'ONLINE' ? 'bg-emerald-100 text-emerald-800' : 'bg-red-100 text-red-800'}`}>
                                  {device.status}
                                </span>
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                    {totalPages > 1 && (
                      <div className="px-4 py-3 border-t border-gray-200 bg-gray-50 flex items-center justify-between sm:px-6">
                        <div className="hidden sm:flex-1 sm:flex sm:items-center sm:justify-between">
                          <div>
                            <p className="text-sm text-gray-700">
                              Showing <span className="font-medium">{(devicePage - 1) * devicesPerPage + 1}</span> to <span className="font-medium">{Math.min(devicePage * devicesPerPage, filteredDevices.length)}</span> of <span className="font-medium">{filteredDevices.length}</span> results
                            </p>
                          </div>
                          <div>
                            <nav className="relative z-0 inline-flex rounded-md shadow-sm -space-x-px" aria-label="Pagination">
                              <button
                                onClick={() => setDevicePage(Math.max(1, devicePage - 1))}
                                disabled={devicePage === 1}
                                className="relative inline-flex items-center px-2 py-2 rounded-l-md border border-gray-300 bg-white text-sm font-medium text-gray-500 hover:bg-gray-50 disabled:bg-gray-100"
                              >
                                Previous
                              </button>
                              <button
                                onClick={() => setDevicePage(Math.min(totalPages, devicePage + 1))}
                                disabled={devicePage === totalPages}
                                className="relative inline-flex items-center px-2 py-2 rounded-r-md border border-gray-300 bg-white text-sm font-medium text-gray-500 hover:bg-gray-50 disabled:bg-gray-100"
                              >
                                Next
                              </button>
                            </nav>
                          </div>
                        </div>
                      </div>
                    )}
                  </div>
                );
              })()
            )}
          </div>
        )}

        {/* the Alerts page, for this site's devices: its status tabs, filters and order */}
        {activeTab === 'ALERTS' && <AlertList scope={{ siteId: id }} />}

        {activeTab === 'TICKETS' && (
          /* Tickets Table */
          <div className="bg-white shadow-sm rounded-lg border border-slate-200 overflow-hidden">
            <div className="p-4 border-b border-gray-200 bg-gray-50 flex flex-col sm:flex-row justify-between items-start sm:items-center space-y-3 sm:space-y-0">
              <h2 className="text-lg font-medium text-gray-900">Tickets</h2>
              <div className="flex flex-wrap items-center space-x-2">
                <input
                  type="text"
                  placeholder="Search tickets..."
                  className="shadow-sm focus:ring-blue-500 focus:border-blue-500 block sm:text-sm border-gray-300 rounded-md"
                  value={ticketSearch}
                  onChange={e => { setTicketSearch(e.target.value); setTicketPage(1); }}
                />
                <select
                  className="shadow-sm focus:ring-blue-500 focus:border-blue-500 block sm:text-sm border-gray-300 rounded-md"
                  value={ticketStatusFilter}
                  onChange={e => { setTicketStatusFilter(e.target.value); setTicketPage(1); }}
                >
                  <option value="">All Statuses</option>
                  <option value="OPEN">Open</option>
                  <option value="IN_PROGRESS">In Progress</option>
                  <option value="PENDING_CUSTOMER">Pending Customer</option>
                  <option value="PENDING_VENDOR">Pending Vendor</option>
                  <option value="RESOLVED">Resolved</option>
                  <option value="CLOSED">Closed</option>
                  <option value="CANCELLED">Cancelled</option>
                </select>
                <select
                  className="shadow-sm focus:ring-blue-500 focus:border-blue-500 block sm:text-sm border-gray-300 rounded-md"
                  value={ticketPriorityFilter}
                  onChange={e => { setTicketPriorityFilter(e.target.value); setTicketPage(1); }}
                >
                  <option value="">All Priorities</option>
                  <option value="CRITICAL">Critical</option>
                  <option value="HIGH">High</option>
                  <option value="MEDIUM">Medium</option>
                  <option value="LOW">Low</option>
                </select>
              </div>
            </div>
            {ticketsLoading ? (
              <div className="p-12 flex justify-center"><LoadingSpinner /></div>
            ) : tickets.length === 0 ? (
              <div className="p-12 text-center text-gray-500">No tickets for this Site.</div>
            ) : (
              (() => {
                const filteredTickets = tickets.filter(t => {
                  const matchSearch = (t.title || '').toLowerCase().includes(ticketSearch.toLowerCase()) ||
                                      (t.ticketNumber || '').toLowerCase().includes(ticketSearch.toLowerCase());
                  const matchStatus = ticketStatusFilter ? t.status === ticketStatusFilter : true;
                  const matchPriority = ticketPriorityFilter ? t.priority === ticketPriorityFilter : true;
                  return matchSearch && matchStatus && matchPriority;
                });
                
                // Client-side pagination
                const totalTicketPages = Math.ceil(filteredTickets.length / ticketsPerPage);
                const currentTickets = filteredTickets.slice((ticketPage - 1) * ticketsPerPage, ticketPage * ticketsPerPage);

                return (
                  <div>
                    <div className="overflow-x-auto">
                      <table className="min-w-full divide-y divide-gray-200">
                        <thead className="bg-white">
                          <tr>
                            <th className="px-6 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">ID</th>
                            <th className="px-6 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Title</th>
                            <th className="px-6 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Status</th>
                            <th className="px-6 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Priority</th>
                          </tr>
                        </thead>
                        <tbody className="bg-white divide-y divide-gray-200">
                          {currentTickets.length === 0 ? (
                            <tr><td colSpan={4} className="px-6 py-4 text-center text-sm text-gray-500">No matching tickets found.</td></tr>
                          ) : currentTickets.map(ticket => (
                            <tr key={ticket.id} className="hover:bg-gray-50">
                              <td className="px-6 py-4 whitespace-nowrap text-sm text-gray-500">{ticket.ticketNumber}</td>
                              <td className="px-6 py-4 text-sm text-gray-900">
                                <Link to={`/tickets/${ticket.id}`} className="font-medium text-blue-600 truncate max-w-xs block" title={ticket.title}>
                                  {ticket.title}
                                </Link>
                              </td>
                              <td className="px-6 py-4 whitespace-nowrap text-sm text-gray-500">{ticket.status}</td>
                              <td className="px-6 py-4 whitespace-nowrap text-sm">
                                 <span className={`px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full ${
                                   ticket.priority === 'CRITICAL' ? 'bg-red-100 text-red-800' : 
                                   ticket.priority === 'HIGH' ? 'bg-orange-100 text-orange-800' : 
                                   'bg-gray-100 text-gray-800'
                                 }`}>
                                   {ticket.priority}
                                 </span>
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                    {totalTicketPages > 1 && (
                      <div className="px-4 py-3 border-t border-gray-200 bg-gray-50 flex items-center justify-between sm:px-6">
                        <div className="hidden sm:flex-1 sm:flex sm:items-center sm:justify-between">
                          <div>
                            <p className="text-sm text-gray-700">
                              Showing <span className="font-medium">{(ticketPage - 1) * ticketsPerPage + 1}</span> to <span className="font-medium">{Math.min(ticketPage * ticketsPerPage, filteredTickets.length)}</span> of <span className="font-medium">{filteredTickets.length}</span> results
                            </p>
                          </div>
                          <div>
                            <nav className="relative z-0 inline-flex rounded-md shadow-sm -space-x-px" aria-label="Pagination">
                              <button
                                onClick={() => setTicketPage(Math.max(1, ticketPage - 1))}
                                disabled={ticketPage === 1}
                                className="relative inline-flex items-center px-2 py-2 rounded-l-md border border-gray-300 bg-white text-sm font-medium text-gray-500 hover:bg-gray-50 disabled:bg-gray-100"
                              >
                                Previous
                              </button>
                              <button
                                onClick={() => setTicketPage(Math.min(totalTicketPages, ticketPage + 1))}
                                disabled={ticketPage === totalTicketPages}
                                className="relative inline-flex items-center px-2 py-2 rounded-r-md border border-gray-300 bg-white text-sm font-medium text-gray-500 hover:bg-gray-50 disabled:bg-gray-100"
                              >
                                Next
                              </button>
                            </nav>
                          </div>
                        </div>
                      </div>
                    )}
                  </div>
                );
              })()
            )}
          </div>
        )}

        {activeTab === 'PROVIDERS' && (
          /* Connected Providers */
          <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-6">
            <h2 className="text-lg font-medium text-gray-900 mb-4">Connected Providers</h2>
            {mappingsLoading ? (
              <div className="p-6 flex justify-center"><LoadingSpinner /></div>
            ) : mappings.length === 0 ? (
              <div className="text-center p-6 bg-gray-50 rounded-lg border border-dashed border-gray-300">
                <p className="text-sm text-gray-500 mb-2">No providers connected.</p>
                <RoleGuard roles={PLATFORM_ROLES}>
                  <button 
                    onClick={() => setIsDiscoverModalOpen(true)}
                    className="text-sm text-blue-600 hover:text-blue-800 font-medium"
                  >
                    Discover Resources &rarr;
                  </button>
                </RoleGuard>
              </div>
            ) : (
              <ul className="divide-y divide-gray-200">
                {mappings.map((mapping) => (
                  <li key={mapping.id} className="py-4 flex flex-col space-y-2 group">
                    <div className="flex items-center justify-between">
                      <div>
                        <p className="text-sm font-medium text-gray-900">{mapping.providerConnection.displayName || mapping.providerConnection.providerName}</p>
                        <p className="text-xs text-gray-500">Resource: SITE</p>
                      </div>
                      <div className="flex items-center space-x-2">
                        <span className="px-2.5 py-0.5 inline-flex text-xs leading-5 font-semibold rounded-full bg-emerald-100 text-emerald-800">
                          MAPPED
                        </span>
                        <RoleGuard roles={PLATFORM_ROLES}>
                          <button
                            onClick={() => handleUnmap(mapping.id)}
                            className="opacity-0 group-hover:opacity-100 text-red-600 hover:text-red-800 text-xs font-medium bg-red-50 px-2 py-1 rounded transition-opacity"
                          >
                            Disconnect
                          </button>
                        </RoleGuard>
                      </div>
                    </div>
                    <div className="bg-gray-50 p-2 rounded border border-gray-100">
                      <p className="text-xs text-gray-500 font-mono break-all" title="External Resource ID">
                        <span className="font-semibold text-gray-700">Ext ID:</span> {mapping.externalResourceId}
                      </p>
                    </div>
                  </li>
                ))}
              </ul>
            )}
            {mappings.length > 0 && (
              <RoleGuard roles={PLATFORM_ROLES}>
              <div className="mt-4 text-center">
                <button 
                  onClick={() => setIsDiscoverModalOpen(true)}
                  className="text-sm text-blue-600 hover:text-blue-800 font-medium"
                >
                  + Discover More Resources
                </button>
              </div>
              </RoleGuard>
            )}
          </div>
        )}
      </div>
      
      <EditSiteModal 
        isOpen={isEditModalOpen} 
        site={site}
        onClose={() => setIsEditModalOpen(false)} 
        onSiteUpdated={fetchSite} 
      />

      <DiscoverResourcesModal
        isOpen={isDiscoverModalOpen}
        onClose={() => setIsDiscoverModalOpen(false)}
        siteId={site.id}
        onMappingCreated={() => {
          fetchMappings();
          fetchSite();
        }}
      />
    </div>
  );
};

export default SiteDetail;
