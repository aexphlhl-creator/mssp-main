import { useEffect, useState } from 'react';
import { api } from '../../../api/axios';
import { Site } from '../../../types/monitoring';

type PickerDevice = { id: string; siteId?: string | null; siteName?: string | null };

// MSP staff move a device to another site of its tenant, or to no site ("siteId": null); the API answers with the device.
export const SitePicker = ({ device, onMoved }: { device: PickerDevice; onMoved: (device: any) => void }) => {
  const [sites, setSites] = useState<Site[] | null>(null);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    api.get('/monitoring/sites').then(res => setSites(res.data)).catch(() => setSites([]));
  }, []);

  const move = async (siteId: string) => {
    setSaving(true);
    try {
      const res = await api.patch(`/monitoring/devices/${device.id}`, { siteId: siteId || null });
      onMoved(res.data);
    } catch {
      alert('Could not change the site. Reload the page and try again.');
    } finally {
      setSaving(false);
    }
  };

  return (
    <label className="flex items-center gap-1">
      Site:
      <select
        value={device.siteId ?? ''}
        disabled={saving || sites === null}
        onChange={e => move(e.target.value)}
        className="rounded border border-slate-300 bg-white px-1.5 py-0.5 text-sm text-slate-700 disabled:opacity-60"
      >
        <option value="">No site</option>
        {/* the current site, while the list loads or if it failed: never show "No site" for a device that has one */}
        {device.siteId && !sites?.some(s => s.id === device.siteId) && <option value={device.siteId}>{device.siteName ?? 'Current site'}</option>}
        {sites?.map(s => <option key={s.id} value={s.id}>{s.name}</option>)}
      </select>
    </label>
  );
};
