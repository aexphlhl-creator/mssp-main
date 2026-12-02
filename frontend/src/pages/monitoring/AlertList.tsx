import React, { useEffect, useState } from 'react';
import { HostMissingNote } from './components/HostMissingNote';
import { api } from '../../api/axios';
import { LoadingSpinner } from '../../components/ui/LoadingSpinner';
import { Link } from 'react-router-dom';

type Status = 'OPEN' | 'ACKNOWLEDGED' | 'RESOLVED';

// One status per tab, read from the server: resolved alerts pile up, so that tab holds the last 30 days only
const TABS: { status: Status; label: string }[] = [
  { status: 'OPEN', label: 'Open' },
  { status: 'ACKNOWLEDGED', label: 'Acknowledged' },
  { status: 'RESOLVED', label: 'Resolved (30 days)' },
];

/** The alerts of one device or site, when shown in its page; none: the Alerts page, the whole tenant's. */
type Scope = { deviceId?: string; siteId?: string };

const AlertList = ({ scope }: { scope?: Scope }) => {
  const [tab, setTab] = useState<Status>('OPEN');
  const [alerts, setAlerts] = useState<any[]>([]);
  const [counts, setCounts] = useState<Partial<Record<Status, number>>>({});
  const [loading, setLoading] = useState(true);
  const [severity, setSeverity] = useState('');
  const [search, setSearch] = useState('');
  const { deviceId, siteId } = scope ?? {};

  useEffect(() => {
    let current = true; // a slower answer of the tab left behind must not replace this one
    setLoading(true);
    api.get('/monitoring/alerts', { params: { status: tab, deviceId, siteId } })
      .then(res => { if (current) setAlerts(res.data.content || res.data); })
      .catch(err => console.error(err))
      .finally(() => { if (current) setLoading(false); });
    if (!deviceId && !siteId) { // the counts are the whole tenant's: a device or site page shows none
      api.get('/monitoring/alerts/counts').then(res => { if (current) setCounts(res.data); }).catch(() => {});
    }
    return () => { current = false; };
  }, [tab, deviceId, siteId]);

  const query = search.trim().toLowerCase();
  const shown = alerts.filter(a =>
    (!severity || a.severity === severity) &&
    (!query || a.title?.toLowerCase().includes(query) || a.deviceName?.toLowerCase().includes(query)));

  return (
    <div className="flex flex-col h-full">
      {!scope && (
        <div className="flex justify-between items-center mb-6">
          <h1 className="text-2xl font-bold text-slate-800">Alerts</h1>
        </div>
      )}

      <div className="flex flex-wrap items-center gap-3 mb-4">
        <div className="flex rounded-lg border border-slate-200 bg-white p-1">
          {TABS.map(t => (
            <button
              key={t.status}
              onClick={() => setTab(t.status)}
              className={`px-3 py-1.5 text-sm font-medium rounded-md ${tab === t.status ? 'bg-indigo-600 text-white' : 'text-slate-600 hover:bg-slate-50'}`}
            >
              {t.label}{counts[t.status] != null && <span className="ml-1.5 opacity-80">{counts[t.status]}</span>}
            </button>
          ))}
        </div>
        <select value={severity} onChange={e => setSeverity(e.target.value)} className="rounded-md border border-slate-200 bg-white px-2 py-1.5 text-sm text-slate-700">
          <option value="">All severities</option>
          <option value="CRITICAL">Critical</option>
          <option value="WARNING">Warning</option>
          <option value="INFO">Info</option>
        </select>
        <input
          value={search}
          onChange={e => setSearch(e.target.value)}
          placeholder="Search title or device..."
          className="flex-1 min-w-[12rem] rounded-md border border-slate-200 bg-white px-3 py-1.5 text-sm"
        />
      </div>

      <div className="bg-white shadow-sm rounded-lg border border-slate-200 overflow-hidden flex-1 flex flex-col">
        {loading ? <LoadingSpinner /> : (
        <div className="overflow-x-auto">
          <table className="min-w-full divide-y divide-gray-200">
            <thead className="bg-gray-50">
              <tr>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Severity</th>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Title</th>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Device</th>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Status</th>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Source</th>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">{tab === 'RESOLVED' ? 'Resolved At' : 'Created At'}</th>
                <th className="px-4 py-3 text-left text-xs font-medium text-gray-500 uppercase tracking-wider">Action</th>
              </tr>
            </thead>
            <tbody className="bg-white divide-y divide-gray-200">
              {shown.length === 0 ? (
                <tr>
                  <td colSpan={7} className="px-6 py-12 text-center text-sm text-gray-500">
                    {alerts.length === 0 ? 'No alerts here.' : 'No alerts match the filters.'}
                  </td>
                </tr>
              ) : (
                shown.map(alert => (
                  <tr key={alert.id} className="hover:bg-gray-50">
                    <td className="px-4 py-4 whitespace-nowrap text-sm">
                      <span className={`px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full
                        ${alert.severity === 'CRITICAL' ? 'bg-red-100 text-red-800' :
                          alert.severity === 'WARNING' ? 'bg-amber-100 text-amber-800' :
                          'bg-blue-100 text-blue-800'}`}>
                        {alert.severity}
                      </span>
                      {alert.providerSeverityLabel && (
                        <span className="block mt-1 text-[11px] text-gray-500">{alert.providerName}: {alert.providerSeverityLabel}</span>
                      )}
                    </td>
                    <td className="px-4 py-4 text-sm text-gray-900 font-medium max-w-md">{alert.title}</td>
                    <td className="px-4 py-4 whitespace-nowrap text-sm">
                      {alert.deviceId
                        ? <Link to={`/devices/${alert.deviceId}`} className="text-blue-600 hover:underline">{alert.deviceName || 'Device'}</Link>
                        : <span className="text-gray-400">—</span>}
                    </td>
                    <td className="px-4 py-4 whitespace-nowrap text-sm text-gray-500">{alert.status}<HostMissingNote alert={alert} /></td>
                    <td className="px-4 py-4 whitespace-nowrap text-sm text-gray-500">
                      <span className="bg-gray-100 text-gray-700 px-2 py-1 rounded text-xs">{alert.providerName || 'Manual'}</span>
                    </td>
                    <td className="px-4 py-4 whitespace-nowrap text-sm text-gray-500">
                      {new Date(tab === 'RESOLVED' && alert.resolvedAt ? alert.resolvedAt : alert.createdAt).toLocaleString()}
                    </td>
                    <td className="px-4 py-4 whitespace-nowrap text-sm text-blue-600">
                      <Link to={`/alerts/${alert.id}`}>View</Link>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
        )}
      </div>
    </div>
  );
};

export default AlertList;
