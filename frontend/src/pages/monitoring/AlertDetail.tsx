import React, { useEffect, useState } from 'react';
import { HostMissingNote } from './components/HostMissingNote';
import { api, errorText } from '../../api/axios';
import { LoadingSpinner } from '../../components/ui/LoadingSpinner';
import { useParams } from 'react-router-dom';
import { RoleGuard } from '../../components/auth/RoleGuard';

const AlertDetail = () => {
  const { id } = useParams();
  const [alert, setAlert] = useState<any>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    api.get(`/monitoring/alerts/${id}`)
      .then(res => setAlert(res.data))
      .catch(err => console.error(err))
      .finally(() => setLoading(false));
  }, [id]);

  const handleAction = (action: 'acknowledge' | 'resolve') => {
    api.patch(`/monitoring/alerts/${id}/${action}`, null, { skipForbiddenRedirect: true }) // a refused action is said here, not on /403
      .then(res => setAlert(res.data))
      .catch(err => window.alert(errorText(err, `Failed to ${action} alert`)));
  };

  if (loading) return <LoadingSpinner />;
  if (!alert) return <div>Alert not found</div>;

  const active = alert.status === 'OPEN' || alert.status === 'ACKNOWLEDGED';
  // the provider says when its problem ended, unless the portal can no longer read it (same rule as the API)
  const resolvable = !alert.providerConnectionId || alert.hostMissing || alert.notVerified;

  return (
    <div className="flex flex-col h-full space-y-6">
      <div className="flex justify-between items-center">
        <h1 className="text-2xl font-bold text-slate-800">Alert Details</h1>
        {/* customer users only read alerts: the API refuses both actions to them */}
        <RoleGuard roles={['ROLE_PLATFORM_ADMIN', 'ROLE_PLATFORM_TECH', 'ROLE_CUSTOMER_ADMIN']}>
        <div className="flex items-center gap-3">
          {active && !resolvable && (
            <span className="text-xs text-slate-500 max-w-xs text-right">
              Resolves here when {alert.providerName} reports the problem ended. Acknowledge it, or fix it in {alert.providerName}.
            </span>
          )}
          {alert.status === 'OPEN' && (
            <button 
              onClick={() => handleAction('acknowledge')}
              className="bg-amber-100 text-amber-800 px-4 py-2 rounded-md text-sm font-medium hover:bg-amber-200"
            >
              Acknowledge
            </button>
          )}
          {active && resolvable && (
            <button 
              onClick={() => handleAction('resolve')}
              className="bg-emerald-100 text-emerald-800 px-4 py-2 rounded-md text-sm font-medium hover:bg-emerald-200"
            >
              Resolve
            </button>
          )}
        </div>
        </RoleGuard>
      </div>

      <div className="bg-white shadow-sm rounded-lg border border-slate-200 p-6 space-y-4">
        <div>
          <h3 className="text-lg font-bold text-slate-800">{alert.title}</h3>
          <span className={`mt-2 px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full 
            ${alert.severity === 'CRITICAL' ? 'bg-red-100 text-red-800' : 
              alert.severity === 'WARNING' ? 'bg-amber-100 text-amber-800' : 
              'bg-blue-100 text-blue-800'}`}>
            {alert.severity}
          </span>
          {alert.providerSeverityLabel && (
            <span className="ml-2 text-xs text-gray-500">{alert.providerName}: {alert.providerSeverityLabel} ({alert.providerSeverity})</span>
          )}
          <span className="ml-3 px-2 py-1 inline-flex text-xs leading-5 font-semibold rounded-full bg-slate-100 text-slate-800">
            {alert.status}
          </span>
          <HostMissingNote alert={alert} />
        </div>
        
        <div>
          <h4 className="text-sm font-medium text-gray-500">Message</h4>
          <p className="mt-1 text-sm text-gray-900">{alert.message}</p>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-4 border-t border-gray-100 pt-4 mt-4">
          <div>
            <h4 className="text-xs font-medium text-gray-500 uppercase">Created</h4>
            <p className="mt-1 text-sm text-gray-900">{new Date(alert.createdAt).toLocaleString()}</p>
          </div>
          <div>
            <h4 className="text-xs font-medium text-gray-500 uppercase">Acknowledged</h4>
            <p className="mt-1 text-sm text-gray-900">
              {alert.acknowledgedAt ? `${new Date(alert.acknowledgedAt).toLocaleString()} by ${alert.acknowledgedBy}` : '-'}
            </p>
          </div>
        </div>

        {/* Provenance: only alerts synced from a provider have it */}
        {alert.providerName && (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4 border-t border-gray-100 pt-4">
            <div>
              <h4 className="text-xs font-medium text-gray-500 uppercase">Source</h4>
              <p className="mt-1 text-sm text-gray-900">{alert.providerName} · event {alert.providerObjectId}</p>
            </div>
            <div>
              <h4 className="text-xs font-medium text-gray-500 uppercase">Provider severity</h4>
              <p className="mt-1 text-sm text-gray-900">{alert.providerSeverityLabel} ({alert.providerSeverity})</p>
            </div>
            <div>
              <h4 className="text-xs font-medium text-gray-500 uppercase">Connection</h4>
              <p className="mt-1 text-sm font-mono text-gray-700 break-all">{alert.providerConnectionId}</p>
            </div>
            <div>
              <h4 className="text-xs font-medium text-gray-500 uppercase">Detected in sync run</h4>
              <p className="mt-1 text-sm font-mono text-gray-700 break-all">{alert.syncRunId || '-'}</p>
            </div>
          </div>
        )}
      </div>
    </div>
  );
};

export default AlertDetail;
