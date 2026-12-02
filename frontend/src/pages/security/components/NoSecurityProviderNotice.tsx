import React from 'react';
import { Link } from 'react-router-dom';
import { Info } from 'lucide-react';
import { RoleGuard } from '../../../components/auth/RoleGuard';

/**
 * Security figures only come from a connected security provider (SRS BR-04/05: no source, no numbers),
 * so with none connected every value shows N/A. This says why instead of leaving a bare N/A.
 */
export const NoSecurityProviderNotice: React.FC<{ summary: any }> = ({ summary }) => {
  if (!summary || summary.availableCapabilities?.length) return null;
  return (
    <div className="m-4 mb-0 p-4 rounded-lg border border-slate-200 bg-white text-sm text-slate-600 flex items-start gap-3 shadow-sm">
      <Info className="w-5 h-5 text-slate-400 shrink-0 mt-0.5" />
      <div>
        <span className="font-semibold text-slate-800 block">No security provider is connected</span>
        Security events, vulnerabilities and endpoints appear here once a security provider (for example Wazuh) is connected and synced. Until then the figures show N/A.
        <RoleGuard roles={['ROLE_PLATFORM_ADMIN', 'ROLE_PLATFORM_TECH']}>
          {' '}<Link to="/settings/providers" className="font-semibold text-indigo-600 hover:text-indigo-800">Go to Providers →</Link>
        </RoleGuard>
      </div>
    </div>
  );
};
