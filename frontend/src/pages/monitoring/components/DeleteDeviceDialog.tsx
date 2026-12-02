import React, { useState } from 'react';
import { api, errorText } from '../../../api/axios';

interface DeleteDeviceDialogProps {
  device: any;
  onClose: () => void;
  onDeleted: () => void;
}

/** Asks before a device is deleted, from its own page or from the list. */
export const DeleteDeviceDialog: React.FC<DeleteDeviceDialogProps> = ({ device, onClose, onDeleted }) => {
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleDelete = async () => {
    setDeleting(true);
    setError(null);
    try {
      await api.delete(`/monitoring/devices/${device.id}`);
      onDeleted();
    } catch (err) {
      setError(errorText(err, 'Could not delete the device. Please try again.')); // e.g. it still has unresolved tickets
      setDeleting(false);
    }
  };

  // what deleting means depends on whether the provider still lists the host
  const mappings: any[] = device.providerMappings ?? [];
  const providers = mappings.map(m => m.providerDisplayName || m.providerName).join(', ');
  const gone = mappings.length > 0 && mappings.every(m => m.syncStatus === 'STALE');
  const lastSeen = mappings.map(m => m.lastSyncedAt).filter(Boolean).sort().pop();

  return (
    <div className="fixed z-50 inset-0 overflow-y-auto" aria-labelledby="delete-device-title" role="dialog" aria-modal="true">
      <div className="flex items-center justify-center min-h-screen px-4">
        <div className="fixed inset-0 bg-gray-500 bg-opacity-75" aria-hidden="true" onClick={() => !deleting && onClose()}></div>
        <div className="relative bg-white rounded-lg shadow-xl sm:max-w-lg w-full">
          <div className="px-6 pt-5 pb-4">
            <h3 className="text-lg font-medium text-gray-900" id="delete-device-title">Delete device "{device.hostname}"</h3>
            <div className="mt-3 space-y-2 text-sm text-gray-600">
              {gone && <p>Its host is gone from {providers}{lastSeen ? ` since ${new Date(lastSeen).toLocaleString()}` : ''}.</p>}
              {mappings.length > 0 && !gone && (
                <p>Its host is still in {providers}: the portal stops showing it, and the host stays available under Import Devices.</p>
              )}
              <p>Its alerts, including their history, and its metric history are deleted. Resolved and closed tickets keep their text. A device with unresolved tickets cannot be deleted.</p>
              <p className="text-xs text-red-600 font-medium">This cannot be undone.</p>
              {error && <p className="rounded-md bg-red-50 border border-red-200 px-3 py-2 text-red-700">{error}</p>}
            </div>
          </div>
          <div className="bg-gray-50 px-6 py-3 flex flex-row-reverse gap-3 rounded-b-lg">
            <button type="button" onClick={handleDelete} disabled={deleting}
              className="rounded-md px-4 py-2 bg-red-600 text-sm font-medium text-white hover:bg-red-700 disabled:opacity-50">
              {deleting ? 'Deleting...' : 'Delete Device'}
            </button>
            <button type="button" onClick={onClose} disabled={deleting}
              className="rounded-md border border-gray-300 px-4 py-2 bg-white text-sm font-medium text-gray-700 hover:bg-gray-50 disabled:opacity-50">
              Cancel
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
