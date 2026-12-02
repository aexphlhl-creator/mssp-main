import React, { useEffect, useState } from 'react';
import { api } from '../../api/axios';
import { useAuthStore } from '../../store/authStore';
import { useTenantStore } from '../../store/tenantStore';
import { BackupJobsWorkspace } from './components/BackupJobsWorkspace';
import { CommvaultClientHealthWorkspace } from './components/CommvaultClientHealthWorkspace';
import { Database, Server } from 'lucide-react';

const BackupJobs = () => {
  const { role, hasEntitlement } = useAuthStore();
  const { currentTenant } = useTenantStore();

  const isPlatformAdmin = role === 'ROLE_PLATFORM_ADMIN';
  const hasTenantSelected = isPlatformAdmin ? !!currentTenant : true;
  const effectiveTenantId = isPlatformAdmin ? currentTenant?.id : undefined;

  // Ma trận role Lát cắt 1: Chỉ hiển thị cho PLATFORM_ADMIN, CUSTOMER_ADMIN, CUSTOMER_USER khi có BACKUP_JOBS
  // Tạm thời ẩn với ROLE_PLATFORM_TECH và ROLE_CUSTOMER_READONLY
  const canViewClientHealth =
    hasEntitlement('BACKUP_JOBS') &&
    (role === 'ROLE_PLATFORM_ADMIN' ||
      role === 'ROLE_CUSTOMER_ADMIN' ||
      role === 'ROLE_CUSTOMER_USER');

  const [activeTab, setActiveTab] = useState<'jobs' | 'client-health'>('jobs');

  // State độc lập của tab Backup Jobs
  const [summary, setSummary] = useState<any>(null);
  const [jobsPage, setJobsPage] = useState<any>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const [filters, setFilters] = useState({
    page: 0,
    size: 25,
    status: '',
    search: ''
  });

  // Fetch summary khi tenant thay đổi (chỉ cho tab jobs)
  useEffect(() => {
    let isMounted = true;
    const fetchSummary = async () => {
      try {
        const response = await api.get('/backup/summary', {
          params: { tenantId: effectiveTenantId }
        });
        if (isMounted) {
          setSummary(response.data);
        }
      } catch (err) {
        console.error(err);
        if (isMounted) {
          setError('Unable to load backup jobs (Summary API failed).');
        }
      }
    };
    if (hasTenantSelected) {
      fetchSummary();
    }
    return () => {
      isMounted = false;
    };
  }, [hasTenantSelected, effectiveTenantId]);

  // Fetch paginated jobs khi filters hoặc tenant thay đổi
  useEffect(() => {
    let isMounted = true;
    const fetchJobs = async () => {
      setLoading(true);
      setError(null);
      try {
        const params: any = {
          page: filters.page,
          size: filters.size,
          sort: 'lastRunAt,DESC'
        };
        if (effectiveTenantId) params.tenantId = effectiveTenantId;
        if (filters.status) params.status = filters.status;
        if (filters.search) params.search = filters.search;

        const response = await api.get('/backup/jobs', { params });
        if (isMounted) {
          setJobsPage(response.data);
        }
      } catch (err) {
        console.error(err);
        if (isMounted) {
          setError('Unable to load backup jobs.');
        }
      } finally {
        if (isMounted) {
          setLoading(false);
        }
      }
    };

    if (hasTenantSelected) {
      fetchJobs();
    } else {
      setJobsPage(null);
      setSummary(null);
    }
    return () => {
      isMounted = false;
    };
  }, [hasTenantSelected, effectiveTenantId, filters]);

  const handleFilterChange = (newFilters: any) => {
    setFilters(newFilters);
  };

  const handlePageChange = (newPage: number) => {
    setFilters({ ...filters, page: newPage });
  };

  const fetchJobDetail = async (id: string) => {
    const response = await api.get(`/backup/jobs/${id}`, {
      params: { tenantId: effectiveTenantId }
    });
    return response.data;
  };

  const fetchExecutions = async (id: string) => {
    const response = await api.get(`/backup/jobs/${id}/executions`, {
      params: { tenantId: effectiveTenantId }
    });
    return response.data;
  };

  if (!hasTenantSelected) {
    return (
      <div className="h-full flex items-center justify-center bg-slate-100">
        <div className="text-center p-8 bg-white rounded-lg shadow-sm border border-slate-200">
          <Database className="w-16 h-16 text-slate-300 mx-auto mb-4" />
          <h2 className="text-xl font-bold text-slate-800 mb-2">No Tenant Selected</h2>
          <p className="text-slate-500">Please select a tenant to view backup information.</p>
        </div>
      </div>
    );
  }

  return (
    <div className="h-full flex flex-col bg-slate-100 overflow-hidden">
      {/* Tab Switcher Bar - luôn hiển thị độc lập với lỗi của Jobs */}
      <div className="bg-white border-b border-slate-200 px-6 shrink-0 flex items-center justify-between shadow-sm z-10">
        <div className="flex space-x-8">
          <button
            onClick={() => setActiveTab('jobs')}
            className={`py-3.5 px-1 border-b-2 font-medium text-sm flex items-center gap-2 transition-colors ${
              activeTab === 'jobs'
                ? 'border-blue-600 text-blue-600'
                : 'border-transparent text-slate-500 hover:text-slate-700 hover:border-slate-300'
            }`}
          >
            <Database className="w-4 h-4" />
            Backup Jobs
          </button>

          {canViewClientHealth && (
            <button
              onClick={() => setActiveTab('client-health')}
              className={`py-3.5 px-1 border-b-2 font-medium text-sm flex items-center gap-2 transition-colors ${
                activeTab === 'client-health'
                  ? 'border-blue-600 text-blue-600'
                  : 'border-transparent text-slate-500 hover:text-slate-700 hover:border-slate-300'
              }`}
            >
              <Server className="w-4 h-4" />
              Client Health (Commvault)
            </button>
          )}
        </div>
      </div>

      {/* Tab Content Area */}
      <div className="flex-1 overflow-auto">
        {activeTab === 'jobs' ? (
          error ? (
            <div className="p-6 h-full flex items-center justify-center">
              <div className="bg-red-50 text-red-600 p-6 rounded-lg border border-red-200 text-center shadow-sm max-w-md">
                <h2 className="text-lg font-bold mb-2">Error</h2>
                <p className="text-sm">{error}</p>
              </div>
            </div>
          ) : (
            <BackupJobsWorkspace
              summary={summary}
              jobsPage={jobsPage}
              loading={loading}
              filters={filters}
              onFilterChange={handleFilterChange}
              onPageChange={handlePageChange}
              fetchJobDetail={fetchJobDetail}
              fetchExecutions={fetchExecutions}
            />
          )
        ) : (
          <CommvaultClientHealthWorkspace
            key={effectiveTenantId || 'default-tenant'}
            currentTenantId={effectiveTenantId}
          />
        )}
      </div>
    </div>
  );
};

export default BackupJobs;
