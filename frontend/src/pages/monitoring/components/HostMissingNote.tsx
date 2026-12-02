// Notes on an open alert: what nobody can confirm right now, and what the provider hides.
// A host the last sync no longer found: kept open (nothing proves it ended) but not counted in Open Alerts.
export const HOST_MISSING_HINT =
  'The last sync no longer found this host in the provider (deleted, out of scope, or no longer readable). ' +
  'The alert is kept, but nothing can confirm or end it until the host is back, so it is not counted in Open Alerts.';

// SD-11: its connection has had no successful sync for 15 minutes: the last known state, counted as any other
// (every count is the active alerts, open or acknowledged, of hosts still found: ActiveAlerts on the backend)
const NOT_VERIFIED_HINT =
  'The provider connection has had no successful sync for over 15 minutes, so this is the last known state of the alert. ' +
  'This does not change how it is counted.';

// PROB-10: Zabbix hides it (maintenance or manual suppression); shown and counted as it would be otherwise.
// The API never marks an alert of a missing host: its mark would be the one it had when the host went missing.
const SUPPRESSED_HINT =
  'Zabbix is hiding this problem (maintenance or manual suppression). It is shown and counted here as if it were not.';

type NoteAlert = { hostMissing?: boolean; notVerified?: boolean; lastVerifiedAt?: string | null; suppressed?: boolean };

export const HostMissingNote = ({ alert }: { alert: NoteAlert }) => (
  <>
    {alert.hostMissing ? (
      <span className="block mt-1 text-[11px] font-medium text-amber-700" title={HOST_MISSING_HINT}>
        Host missing · not verified
      </span>
    ) : alert.notVerified ? (
      <span className="block mt-1 text-[11px] font-medium text-amber-700" title={NOT_VERIFIED_HINT}>
        {alert.lastVerifiedAt ? `Not verified since ${new Date(alert.lastVerifiedAt).toLocaleString()}` : 'Not verified: no successful sync yet'}
      </span>
    ) : null}
    {alert.suppressed && (
      <span className="block mt-1 text-[11px] font-medium text-slate-500" title={SUPPRESSED_HINT}>
        Suppressed in Zabbix
      </span>
    )}
  </>
);
