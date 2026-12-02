import React, { useState, useEffect } from 'react';
import { api, errorText } from '../../../api/axios';
import { useAuthStore } from '../../../store/authStore';
import { useTenantStore } from '../../../store/tenantStore';
import { X, RefreshCw, AlertCircle, AlertTriangle, CheckCircle2 } from 'lucide-react';

interface SyncDevicesModalProps {
  isOpen: boolean;
  onClose: () => void;
  onComplete: () => void;
}

interface Provider {
  id: string;
  providerName: string;
  providerType: string;
  status: string;
  capabilities: string[];
  enabled: boolean;
  displayName?: string;
  scopeGroupIds?: string[];
  allGroups?: boolean; // saved before groups had to be ticked: reads every group
}

/** A host of the connection with what importing it would do, as the backend's import rules decide. */
interface DiscoveredResource {
  externalId: string;
  name: string;
  type: string;
  rawProperties?: any;
  status: 'NEW' | 'IN_PORTAL' | 'MOVES_HERE' | 'BLOCKED';
  siteId?: string | null; // IN_PORTAL, MOVES_HERE: the device's site (null: no site)
  reason?: string | null; // BLOCKED: why import refuses it; MOVES_HERE: where the device comes from
}

interface Site {
  id: string;
  name: string;
}

export const SyncDevicesModal: React.FC<SyncDevicesModalProps> = ({ isOpen, onClose, onComplete }) => {
  const [step, setStep] = useState<1 | 2 | 3 | 4 | 5>(1);
  const [providers, setProviders] = useState<Provider[]>([]);
  const [selectedProvider, setSelectedProvider] = useState<Provider | null>(null);
  
  const [isDiscovering, setIsDiscovering] = useState(false);
  const [discoveredResources, setDiscoveredResources] = useState<DiscoveredResource[]>([]);
  const [selectedResources, setSelectedResources] = useState<Set<string>>(new Set());
  
  const [sites, setSites] = useState<Site[]>([]);
  const [selectedSiteId, setSelectedSiteId] = useState<string>('');

  const [isImporting, setIsImporting] = useState(false);
  const [importResult, setImportResult] = useState<{
    newlyCreated: number;
    updated: number;
    alreadyImported: number;
    failed: number;
    rejected?: { externalId: string; name: string; reason: string }[];
  } | null>(null);

  const [error, setError] = useState<string | null>(null);

  // MSP staff work in the tenant picked in the header; the backend ignores tenantId for customers
  const { role } = useAuthStore();
  const { currentTenant } = useTenantStore();
  const tenantParams = role?.startsWith('ROLE_PLATFORM_') && currentTenant ? { tenantId: currentTenant.id } : undefined;

  useEffect(() => {
    if (isOpen) {
      reset();
      fetchProviders();
    }
  }, [isOpen, currentTenant?.id]);

  const reset = () => {
    setStep(1);
    setSelectedProvider(null);
    setDiscoveredResources([]);
    setSelectedResources(new Set());
    setSelectedSiteId('');
    setImportResult(null);
    setError(null);
  };

  const fetchProviders = async () => {
    try {
      const response = await api.get('/providers', { params: tenantParams });
      setProviders((response.data || []).filter((p: Provider) => p.providerType === 'MONITORING' && p.enabled));
    } catch (err: any) {
      setError(errorText(err, 'Failed to load providers.'));
    }
  };

  const handleDiscover = async (provider: Provider) => {
    setSelectedProvider(provider);
    setIsDiscovering(true);
    setError(null);
    setStep(2);
    try {
      const response = await api.get('/monitoring/devices/import-candidates', {
        params: { ...tenantParams, providerConnectionId: provider.id }
      });
      const resources: DiscoveredResource[] = response.data || [];
      setDiscoveredResources(resources);
      // new hosts and devices another connection lost are picked at first; picking one already here moves it to the chosen site
      setSelectedResources(new Set(resources.filter(r => r.status === 'NEW' || r.status === 'MOVES_HERE').map(r => r.externalId)));
      
      const sitesResponse = await api.get('/monitoring/sites', { params: tenantParams });
      setSites(sitesResponse.data || []);
      
    } catch (err: any) {
      setError(errorText(err, 'Discovery failed or provider is unavailable.'));
    } finally {
      setIsDiscovering(false);
    }
  };

  const handleImport = async () => {
    if (!selectedProvider) return;
    setIsImporting(true);
    setError(null);
    
    try {
      // the backend reads each host from the provider again: the ids are all it needs
      const resourcesToImport = discoveredResources.filter(r => selectedResources.has(r.externalId)).map(r => ({ externalId: r.externalId }));

      const payload = {
        providerConnectionId: selectedProvider.id,
        siteId: selectedSiteId || null,
        resources: resourcesToImport
      };
      
      const response = await api.post('/monitoring/devices/import', payload, { params: tenantParams });
      setImportResult(response.data);
      setStep(5);
    } catch (err: any) {
      setError(errorText(err, 'Import failed. See backend logs.'));
    } finally {
      setIsImporting(false); // after a success too: the dialog stays mounted, and a stale flag hides Import next time
    }
  };

  if (!isOpen) return null;

  const siteName = (id: string | null | undefined) => (id ? sites.find(s => s.id === id)?.name ?? 'another site' : 'No site');
  const picked = discoveredResources.filter(r => selectedResources.has(r.externalId));
  const target = selectedSiteId || null;
  const newOnes = picked.filter(r => r.status === 'NEW');
  const moves = picked.filter(r => r.status === 'IN_PORTAL' && (r.siteId ?? null) !== target);
  const arriving = picked.filter(r => r.status === 'MOVES_HERE'); // these keep their site
  const unchanged = picked.length - newOnes.length - moves.length - arriving.length;
  const pickable = discoveredResources.filter(r => r.status !== 'BLOCKED'); // import refuses the blocked ones

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/50">
      <div className="bg-white rounded-lg shadow-xl w-full max-w-3xl flex flex-col max-h-[90vh]">
        <div className="flex items-center justify-between px-6 py-4 border-b">
          <h2 className="text-lg font-semibold flex items-center">
            <RefreshCw className="w-5 h-5 mr-2 text-indigo-600" />
            Import Devices
          </h2>
          <button onClick={onClose} className="text-gray-400 hover:text-gray-600">
            <X className="w-5 h-5" />
          </button>
        </div>

        <div className="p-6 overflow-y-auto flex-1">
          {error && (
            <div className="mb-4 p-4 bg-red-50 text-red-700 rounded-md border border-red-100 flex items-start">
              <AlertCircle className="w-5 h-5 mr-2 flex-shrink-0 mt-0.5" />
              <span>{error}</span>
            </div>
          )}

          {step === 1 && (
            <div>
              <p className="text-gray-600 mb-6">Discover devices from your connected monitoring and management providers.</p>
              
              <h3 className="text-sm font-medium text-gray-900 mb-3">Select Provider</h3>
              {providers.length === 0 ? (
                <div className="text-center py-8 border rounded-lg bg-gray-50">
                  <p className="text-gray-500 mb-2">No connected providers support device discovery.</p>
                  <p className="text-sm text-gray-400">Connect a monitoring provider before synchronizing devices.</p>
                </div>
              ) : (
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                  {providers.map(provider => (
                    <div 
                      key={provider.id} 
                      onClick={() => handleDiscover(provider)}
                      className="border rounded-lg p-4 cursor-pointer hover:border-indigo-500 hover:shadow-sm transition-all"
                    >
                      <div className="flex justify-between items-center mb-2">
                        <span className="font-medium">{provider.displayName || provider.providerName}</span>
                        <span className={`text-xs px-2 py-1 rounded-full ${provider.status === 'CONNECTED' ? 'bg-green-100 text-green-800' : 'bg-gray-100 text-gray-700'}`}>{provider.status}</span>
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}

          {step === 2 && (
            <div>
              <div className="flex items-center justify-between mb-4">
                <h3 className="text-lg font-medium">Devices discovered</h3>
                <span className="text-sm text-gray-500">
                  {isDiscovering ? 'Discovering...' : `Found ${discoveredResources.length} devices from ${selectedProvider?.displayName || selectedProvider?.providerName}`}
                </span>
              </div>
              
              {isDiscovering ? (
                <div className="flex justify-center items-center py-12">
                  <RefreshCw className="w-8 h-8 animate-spin text-indigo-500" />
                </div>
              ) : discoveredResources.length === 0 && !error ? (
                <div className="text-center py-8 border rounded-lg bg-gray-50">
                  <p className="text-gray-500">
                    {selectedProvider && !selectedProvider.allGroups && !selectedProvider.scopeGroupIds?.length
                      ? 'This connection has no host group: choose its groups in Providers → Edit, then import.'
                      : 'No devices were discovered from this provider.'}
                  </p>
                </div>
              ) : (
                <div>
                  <div className="border rounded-lg overflow-hidden max-h-96 overflow-y-auto">
                    <table className="min-w-full divide-y divide-gray-200 text-sm">
                      <thead className="bg-gray-50 sticky top-0">
                        <tr>
                          <th className="px-4 py-3 text-left">
                            <input
                              type="checkbox"
                              checked={selectedResources.size === pickable.length && pickable.length > 0}
                              disabled={pickable.length === 0}
                              onChange={(e) => {
                                if (e.target.checked) {
                                  setSelectedResources(new Set(pickable.map(r => r.externalId)));
                                } else {
                                  setSelectedResources(new Set());
                                }
                              }}
                            />
                          </th>
                          <th className="px-4 py-3 text-left font-medium text-gray-500">DEVICE</th>
                          <th className="px-4 py-3 text-left font-medium text-gray-500">TYPE</th>
                          <th className="px-4 py-3 text-left font-medium text-gray-500">IP</th>
                          <th className="px-4 py-3 text-left font-medium text-gray-500">IN PORTAL</th>
                        </tr>
                      </thead>
                      <tbody className="bg-white divide-y divide-gray-200">
                        {discoveredResources.map((res) => (
                          <tr key={res.externalId} className={res.status === 'BLOCKED' ? 'text-gray-400' : 'hover:bg-gray-50'}>
                            <td className="px-4 py-2">
                              <input
                                type="checkbox"
                                checked={selectedResources.has(res.externalId)}
                                disabled={res.status === 'BLOCKED'}
                                onChange={(e) => {
                                  const newSet = new Set(selectedResources);
                                  if (e.target.checked) newSet.add(res.externalId);
                                  else newSet.delete(res.externalId);
                                  setSelectedResources(newSet);
                                }}
                              />
                            </td>
                            <td className="px-4 py-2 font-medium">{res.name || 'Unknown'}</td>
                            <td className="px-4 py-2 text-gray-500">{res.type || 'Endpoint'}</td>
                            <td className="px-4 py-2 text-gray-500">{res.rawProperties?.ipAddress || '—'}</td>
                            <td className="px-4 py-2 text-gray-500">
                              {res.status === 'IN_PORTAL' ? `Yes · Site: ${siteName(res.siteId)}`
                                : res.status === 'MOVES_HERE' ? <span className="text-blue-700">{res.reason} · Site: {siteName(res.siteId)}</span>
                                : res.status === 'BLOCKED' ? <span className="text-amber-700">Not available: {res.reason}</span>
                                : <span className="text-green-700">New</span>}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                  {pickable.length === 0 ? (
                    <p className="mt-3 text-sm text-gray-600">None of these hosts can be imported through this connection.</p>
                  ) : pickable.every(r => r.status === 'IN_PORTAL') && (
                    <p className="mt-3 text-sm text-gray-600">No new hosts here. Tick one already in the portal to move it to another site.</p>
                  )}
                  {pickable.length < discoveredResources.length && (
                    <p className="mt-2 text-sm text-gray-500">Just moved a host group here? The old connection lets go of its hosts within a minute: press Back and pick this connection again.</p>
                  )}
                </div>
              )}
            </div>
          )}
          
          {step === 3 && (
            <div>
              <h3 className="text-lg font-medium mb-4">Site</h3>
              <p className="text-sm text-gray-600 mb-6">Every selected device goes to this site: new ones are created there, ones already in the portal are moved there.{arriving.length > 0 && ' Devices moving here from another connection keep their site.'}</p>
              
              <div className="max-w-md">
                <label className="block text-sm font-medium text-gray-700 mb-1">Put the selected devices in</label>
                <select
                  value={selectedSiteId}
                  onChange={(e) => setSelectedSiteId(e.target.value)}
                  className="mt-1 block w-full pl-3 pr-10 py-2 text-base border-gray-300 focus:outline-none focus:ring-indigo-500 focus:border-indigo-500 sm:text-sm rounded-md"
                >
                  <option value="">No site</option>
                  {sites.map(site => (
                    <option key={site.id} value={site.id}>{site.name}</option>
                  ))}
                </select>
              </div>
            </div>
          )}

          {step === 4 && (
            <div>
              <h3 className="text-lg font-medium mb-4">Import Summary</h3>
              
              <div className="bg-gray-50 p-4 rounded-lg border mb-6">
                <div className="grid grid-cols-2 gap-y-3 text-sm">
                  <div className="text-gray-500">Provider:</div>
                  <div className="font-medium">{selectedProvider?.displayName || selectedProvider?.providerName}</div>
                  
                  <div className="text-gray-500">New devices:</div>
                  <div className="font-medium">{newOnes.length} → {siteName(target)}</div>
                  
                  <div className="text-gray-500">Moved:</div>
                  <div className="font-medium">{moves.length}</div>
                  
                  <div className="text-gray-500">From another connection:</div>
                  <div className="font-medium">{arriving.length}</div>

                  <div className="text-gray-500">Already there:</div>
                  <div className="font-medium">{unchanged}</div>
                </div>
                {moves.length + arriving.length > 0 && (
                  <ul className="mt-3 pt-3 border-t text-sm text-gray-700 space-y-1">
                    {moves.map(r => (
                      <li key={r.externalId}>{r.name}: {siteName(r.siteId)} → {siteName(target)}</li>
                    ))}
                    {arriving.map(r => (
                      <li key={r.externalId}>{r.name}: {r.reason}, stays in {siteName(r.siteId)}</li>
                    ))}
                  </ul>
                )}
              </div>
              
              {isImporting && (
                <div className="flex flex-col items-center justify-center py-6">
                  <RefreshCw className="w-6 h-6 animate-spin text-indigo-500 mb-3" />
                  <span className="text-gray-600 font-medium">Importing devices...</span>
                </div>
              )}
            </div>
          )}

          {step === 5 && importResult && (() => {
            // rejected hosts are refused on purpose, failed ones hit an error: both mean the import is not clean
            const notImported = importResult.rejected?.length ?? 0;
            const problems = notImported + importResult.failed;
            const nothing = importResult.newlyCreated + importResult.updated + importResult.alreadyImported === 0;
            return (
            <div className="text-center py-6">
              {problems > 0
                ? <AlertTriangle className="w-16 h-16 text-amber-500 mx-auto mb-4" />
                : <CheckCircle2 className="w-16 h-16 text-green-500 mx-auto mb-4" />}
              <h3 className="text-2xl font-semibold mb-2">
                {problems === 0 ? 'Import complete' : nothing ? 'Nothing was imported' : 'Import finished with problems'}
              </h3>
              <p className="text-gray-600 mb-8">{importResult.newlyCreated + importResult.updated + importResult.alreadyImported + problems} devices processed</p>
              
              <div className="max-w-xs mx-auto text-left space-y-2 text-sm">
                <div className="flex justify-between items-center text-green-700">
                  <span className="flex items-center"><CheckCircle2 className="w-4 h-4 mr-2" /> New devices</span>
                  <span className="font-bold">{importResult.newlyCreated}</span>
                </div>
                <div className="flex justify-between items-center text-blue-700">
                  <span className="flex items-center"><CheckCircle2 className="w-4 h-4 mr-2" /> Moved</span>
                  <span className="font-bold">{importResult.updated}</span>
                </div>
                <div className="flex justify-between items-center text-gray-700">
                  <span className="flex items-center"><CheckCircle2 className="w-4 h-4 mr-2" /> Already there</span>
                  <span className="font-bold">{importResult.alreadyImported}</span>
                </div>
                <div className="flex justify-between items-center text-red-700">
                  <span className="flex items-center"><AlertCircle className="w-4 h-4 mr-2" /> Failed</span>
                  <span className="font-bold">{importResult.failed}</span>
                </div>
                <div className="flex justify-between items-center text-amber-700">
                  <span className="flex items-center"><AlertTriangle className="w-4 h-4 mr-2" /> Not imported</span>
                  <span className="font-bold">{notImported}</span>
                </div>
                {importResult.rejected?.map((r) => (
                  <p key={r.externalId} className="text-amber-700 flex items-start">
                    <AlertCircle className="w-4 h-4 mr-2 mt-0.5 shrink-0" /> Not imported: {r.name} — {r.reason}
                  </p>
                ))}
              </div>
            </div>
            );
          })()}
        </div>

        <div className="px-6 py-4 border-t flex justify-between bg-gray-50 rounded-b-lg">
          {step === 1 ? (
            <button onClick={onClose} className="px-4 py-2 border rounded-md text-sm font-medium bg-white hover:bg-gray-50 text-gray-700">Cancel</button>
          ) : step === 5 ? (
            <div className="w-full flex justify-end">
              <button 
                onClick={() => { onClose(); onComplete(); }} 
                className="px-4 py-2 border border-transparent rounded-md shadow-sm text-sm font-medium text-white bg-indigo-600 hover:bg-indigo-700"
              >
                View Devices
              </button>
            </div>
          ) : (
            <button 
              onClick={() => setStep(step - 1 as any)} 
              disabled={isImporting}
              className="px-4 py-2 border rounded-md text-sm font-medium bg-white hover:bg-gray-50 text-gray-700 disabled:opacity-50"
            >
              Back
            </button>
          )}

          {step === 2 && (
            <button 
              onClick={() => setStep(3)} 
              disabled={selectedResources.size === 0 || isDiscovering}
              className="px-4 py-2 border border-transparent rounded-md shadow-sm text-sm font-medium text-white bg-indigo-600 hover:bg-indigo-700 disabled:opacity-50"
            >
              Next
            </button>
          )}
          
          {step === 3 && (
            <button 
              onClick={() => setStep(4)} 
              className="px-4 py-2 border border-transparent rounded-md shadow-sm text-sm font-medium text-white bg-indigo-600 hover:bg-indigo-700"
            >
              Next
            </button>
          )}

          {step === 4 && !isImporting && (
            <button 
              onClick={handleImport} 
              className="px-4 py-2 border border-transparent rounded-md shadow-sm text-sm font-medium text-white bg-indigo-600 hover:bg-indigo-700"
            >
              Import Devices
            </button>
          )}
        </div>
      </div>
    </div>
  );
};
