export interface ProviderMappingSummary {
  providerConnectionId: string;
  providerName: string;
  providerDisplayName?: string;
  providerType: 'MONITORING' | 'BACKUP' | 'SECURITY';
  externalResourceId: string;
  syncStatus: 'SYNCED' | 'PENDING' | 'ERROR' | 'STALE';
  lastSyncedAt?: string;
  /** Why the device has or lacks data from this provider; null before the first sync that sets it */
  dataStatus?: 'OK' | 'PARTIAL' | 'STALE' | 'NO_DATA' | 'UNSUPPORTED' | 'SYNC_FAILED' | 'NOT_MONITORED' | null;
  dataDetail?: string | null;
  dataCheckedAt?: string | null;
}

export interface Site {
  id: string;
  tenantId: string;
  name: string;
  identifier?: string;
  description?: string;
  address?: string;
  city?: string;
  country?: string;
  timezone?: string;
  status: 'ACTIVE' | 'INACTIVE';
  deviceCount: number;
  onlineDeviceCount: number;
  activeAlertCount: number; // open or acknowledged, of hosts still found
  criticalAlertCount: number;
  warningAlertCount: number;
  unresolvedTicketCount: number; // open, in progress or pending
  providerMappings: ProviderMappingSummary[];
  createdAt: string;
  updatedAt: string;
}
