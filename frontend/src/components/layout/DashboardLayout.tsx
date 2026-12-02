import React from 'react';
import { Outlet } from 'react-router-dom';
import { Sidebar } from './Sidebar';
import { Header } from './Header';
import { useTenantStore } from '../../store/tenantStore';

export const DashboardLayout = () => {
  const tenantId = useTenantStore((state) => state.currentTenant?.id);
  return (
    <div className="flex h-screen bg-[#f8fafc] overflow-hidden font-sans text-slate-900">
      <Sidebar />
      <div className="flex flex-col flex-1 min-w-0 relative"> {/* min-w-0: no wider than the room next to the sidebar */}
        <Header />
        <main className="flex-1 overflow-y-auto p-6 md:p-8">
          <div className="max-w-[1600px] mx-auto">
            <Outlet key={tenantId ?? 'own'} /> {/* another tenant picked: the page loads again with its data */}
          </div>
        </main>
      </div>
    </div>
  );
};
