/** The fields of a device's provider mapping used here (ProviderMappingSummary from the device API). */
interface Mapping {
  providerType?: string;
  providerConnectionId?: string;
  dataStatus?: string | null;
  dataDetail?: string | null;
  dataCheckedAt?: string | null;
}

export interface DataStatusView {
  label: string;
  /** 'show' current values, 'dim' last known values (not current), 'hide' values that mean nothing */
  values: 'show' | 'dim' | 'hide';
  badge: string;
  banner: string;
}

const AMBER = { badge: 'bg-amber-100 text-amber-800', banner: 'bg-amber-50 border-amber-200 text-amber-800' };
const RED = { badge: 'bg-red-100 text-red-800', banner: 'bg-red-50 border-red-200 text-red-700' };
const SLATE = { badge: 'bg-slate-100 text-slate-600', banner: 'bg-slate-50 border-slate-200 text-slate-700' };

/** How each data status from the provider sync is shown; OK and unknown statuses show nothing extra. */
const VIEWS: Record<string, DataStatusView> = {
  PARTIAL: { label: 'Partial data', values: 'show', ...AMBER },
  STALE: { label: 'Stale', values: 'dim', ...AMBER },
  SYNC_FAILED: { label: 'Sync failed', values: 'dim', ...RED },
  NO_DATA: { label: 'No data', values: 'hide', ...SLATE },
  UNSUPPORTED: { label: 'Unsupported', values: 'hide', ...SLATE },
  NOT_MONITORED: { label: 'Not monitored', values: 'hide', ...SLATE },
  // derived by the API: no sync run for several minutes, so nothing shown is being checked
  NOT_CHECKED: { label: 'Not checked', values: 'dim', ...AMBER },
};

/** The device's monitoring mapping: the one of the given connection, else the first monitoring one. */
export function monitoringMapping<T extends Mapping>(mappings?: T[] | null, connectionId?: string | null): T | undefined {
  const monitoring = (mappings ?? []).filter(m => m.providerType === 'MONITORING');
  return monitoring.find(m => m.providerConnectionId === connectionId) ?? monitoring[0];
}

/** Why the device status (ONLINE...) is only the last known one, or undefined when the sync is checking it. */
export function notCheckedReason(mappings?: Mapping[] | null): string | undefined {
  const mapping = monitoringMapping(mappings);
  return mapping?.dataStatus === 'NOT_CHECKED' ? `Last known status. ${formatDataDetail(mapping.dataDetail)}` : undefined;
}

export function dataStatusView(mapping?: Mapping): DataStatusView | undefined {
  return mapping?.dataStatus ? VIEWS[mapping.dataStatus] : undefined;
}

/** Why "Last Data Received" is empty: never sent, sends nothing the portal reads (ping or web checks only), or quiet so
 *  long that its metrics were cleaned up (kept 30 days). */
export const NO_DATA_RECEIVED = 'No data received from this device in the last 30 days';

/** The backend writes times as UTC ISO strings; show them in the viewer's local time. */
export function formatDataDetail(detail?: string | null): string {
  return (detail ?? '').replace(/\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z/g, iso => new Date(iso).toLocaleString());
}
