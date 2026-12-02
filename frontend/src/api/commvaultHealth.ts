import { api, errorText } from './axios';
import { CommvaultClientsHealthResponse, CommvaultProviderConnection } from '../types/commvaultHealth';

export const commvaultHealthApi = {
  /**
   * Fetches provider connections for current caller context.
   * Customer caller: backend returns ProviderConnectionSummary (id, displayName, providerName, providerType, status, lastSuccessfulSyncAt, syncOverdue - no enabled field).
   * Platform caller: backend returns ProviderConnectionResponse (contains enabled field).
   * We use displayName to distinguish connections and do NOT infer enabled=true when field is absent.
   */
  getCommvaultConnections: async (signal?: AbortSignal): Promise<CommvaultProviderConnection[]> => {
    try {
      const response = await api.get('/providers', {
        skipForbiddenRedirect: true,
        signal
      });
      const data = response.data;
      const all: any[] = Array.isArray(data) ? data : (data?.content ?? []);
      return all
        .filter((p: any) => p.providerType === 'BACKUP' && (p.providerName || '').toUpperCase() === 'COMMVAULT')
        .map((p: any) => ({
          id: p.id,
          displayName: p.displayName || p.providerName || 'Commvault',
          providerType: p.providerType,
          providerName: p.providerName,
          status: p.status,
          enabled: typeof p.enabled === 'boolean' ? p.enabled : null,
          lastSuccessfulSyncAt: p.lastSuccessfulSyncAt ?? null,
          lastSyncError: p.lastSyncError ?? null,
          syncOverdue: typeof p.syncOverdue === 'boolean' ? p.syncOverdue : undefined
        }));
    } catch (err: any) {
      if (err?.name === 'CanceledError' || err?.code === 'ERR_CANCELED') {
        throw err;
      }
      throw new Error(errorText(err, 'Failed to load Commvault connections'));
    }
  },

  /**
   * Fetches client health rollup summary for a specific Commvault connection.
   * Uses skipForbiddenRedirect: true to handle 403 (unauthorized tenant / missing entitlement) in-place.
   */
  getClientsHealth: async (connectionId: string, signal?: AbortSignal): Promise<CommvaultClientsHealthResponse> => {
    try {
      const response = await api.get<CommvaultClientsHealthResponse>(
        `/backup/commvault/connections/${connectionId}/clients/health`,
        {
          skipForbiddenRedirect: true,
          signal
        }
      );
      return response.data;
    } catch (err: any) {
      if (err?.name === 'CanceledError' || err?.code === 'ERR_CANCELED') {
        throw err;
      }
      throw new Error(errorText(err, 'Failed to load client health summary'));
    }
  }
};
