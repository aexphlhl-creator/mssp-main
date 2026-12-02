import { clsx, type ClassValue } from 'clsx';
import { twMerge } from 'tailwind-merge';

export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs));
}

const BYTE_UNITS = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];

/**
 * A byte count in powers of 1024 with the labels Zabbix and Windows show (a "TB" is 1024^4 bytes), so a number reads as in
 * the tool it comes from, and the same on every page. Value and unit apart, for tiles that style them differently.
 */
export function bytesParts(bytes: number | string | null | undefined, decimals = 2): { value: string; unit: string } | null {
  const n = bytes === null || bytes === undefined || bytes === '' ? NaN : Number(bytes);
  if (!Number.isFinite(n)) return null;
  const abs = Math.abs(n); // a repository over its capacity has negative free space
  const i = abs < 1 ? 0 : Math.min(Math.floor(Math.log(abs) / Math.log(1024)), BYTE_UNITS.length - 1);
  return { value: String(parseFloat((n / 1024 ** i).toFixed(decimals))), unit: BYTE_UNITS[i] };
}

/** "2.27 TB"; "—" when there is no number. */
export function formatBytes(bytes: number | string | null | undefined, decimals = 2): string {
  const parts = bytesParts(bytes, decimals);
  return parts ? `${parts.value} ${parts.unit}` : '—';
}
