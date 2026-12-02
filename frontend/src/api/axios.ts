import axios from 'axios';
import { useAuthStore } from '../store/authStore';
import { useTenantStore } from '../store/tenantStore';

declare module 'axios' {
  interface AxiosRequestConfig {
    // Optional lookups set this so a 403 is handled by the caller instead of redirecting to /403
    skipForbiddenRedirect?: boolean;
  }
}

export const api = axios.create({
  // VITE_API_BASE_URL (frontend/.env, not in git) points a machine at a backend on another port
  baseURL: import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080/api/v1',
  headers: {
    'Content-Type': 'application/json',
  },
});

api.interceptors.request.use((config) => {
  const token = useAuthStore.getState().token;
  if (token && config.headers) {
    config.headers.Authorization = `Bearer ${token}`;
  }
  // The tenant picked in the header applies to every call of an MSP admin (the backend ignores tenantId for customers),
  // except the admin's own profile, tenant list and plan; a call that sets tenantId itself keeps it
  const tenant = useTenantStore.getState().currentTenant;
  const own = config.url?.startsWith('/auth/') || config.url?.startsWith('/subscriptions/my-');
  if (tenant && useAuthStore.getState().role === 'ROLE_PLATFORM_ADMIN' && !own && config.params?.tenantId === undefined) {
    config.params = { ...config.params, tenantId: tenant.id };
  }
  return config;
});

api.interceptors.response.use(
  (response) => response,
  (error) => {
    if (error.response) {
      if (error.response.status === 401) {
        useAuthStore.getState().logout();
        if (window.location.pathname !== '/login') {
          window.location.href = '/login';
        }
      } else if (error.response.status === 403 && !error.config?.skipForbiddenRedirect) {
        if (window.location.pathname !== '/403') {
          window.location.href = '/403';
        }
      }
    }
    return Promise.reject(error);
  }
);

/** The server's reason for a failed call: GlobalExceptionHandler answers plain text, Spring's own errors JSON with a message. */
export const errorText = (err: any, fallback: string): string => {
  const data = err?.response?.data;
  if (typeof data === 'string' && data.trim()) return data;
  return data?.message || fallback;
};
