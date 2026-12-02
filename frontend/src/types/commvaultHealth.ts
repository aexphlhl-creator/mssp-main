export type ClientRollupStatus =
  | 'HAS_FAILED_SUBCLIENT'
  | 'HAS_WARNING_SUBCLIENT'
  | 'HAS_CANCELLED_SUBCLIENT'
  | 'ACTIVE_RUNNING'
  | 'ACTIVE_PENDING'
  | 'HAS_UNKNOWN_SUBCLIENT'
  | 'PARTIAL_DATA'
  | 'ALL_OBSERVED_SUBCLIENTS_SUCCESS'
  | 'NO_RECORDED_EXECUTIONS_IN_DB';

export type SubclientRunOutcome =
  | 'LAST_RUN_SUCCESS'
  | 'LAST_RUN_FAILED'
  | 'LAST_RUN_WARNING'
  | 'CANCELLED'
  | 'RUNNING'
  | 'PENDING'
  | 'UNKNOWN'
  | 'NO_RECORDED_EXECUTIONS_IN_DB';

export interface SubclientHealthResponse {
  subclientId: string;
  subclientName: string;
  jobId: string;
  lastRunOutcome: SubclientRunOutcome;
  observedConsecutiveFailures: number | null;
  lastSuccessfulRunAt: string | null;
  finishedAtEstimated: boolean;
  finishedAtMissing: boolean;
}

export interface ClientHealthSummaryResponse {
  clientId: string;
  clientName: string;
  clientRollupStatus: ClientRollupStatus;
  observedConsecutiveFailures: number | null;
  lastSuccessfulRunAt: string | null;
  finishedAtEstimated: boolean;
  finishedAtMissing: boolean;
  protectionStatus: string | null;
  subclients: SubclientHealthResponse[];
}

export interface CommvaultClientsHealthResponse {
  connectionId: string;
  connectionEnabled: boolean;
  connectionStatus: string;
  connectionLastError: string | null;
  lastSuccessfulSyncAt: string | null;
  syncReferenceAt: string | null;
  lastSuccessfulJobSyncAt: string | null;
  dataFreshnessStatus: string;
  jobDataFreshnessStatus: string;
  isStale: boolean | null;
  clients: ClientHealthSummaryResponse[];
}

export interface CommvaultProviderConnection {
  id: string;
  displayName: string;
  providerType: string;
  providerName: string;
  status: string;
  enabled: boolean | null; // null đối với customer caller (do ProviderConnectionSummary không chứa field enabled)
  lastSuccessfulSyncAt?: string | null;
  lastSyncError?: string | null;
  syncOverdue?: boolean;
}
