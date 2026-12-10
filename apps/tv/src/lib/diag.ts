/**
 * Diagnostics log. On the Google TV launcher, events go to the launcher's own log (so both sides
 * share one timeline, readable even when the page can't draw: hold Back → Show diagnostics).
 * Elsewhere they're kept in localStorage. Settings → System → Diagnostics shows them.
 */
import { androidBridge } from './android.ts';

export interface DiagEvent { t: number; src: string; e: string; d: string }
const KEY = 'noir.diag';

export function diagLog(event: string, detail = '') {
  try {
    const b = androidBridge();
    if (b?.diagLog) { b.diagLog(event, detail); return; }
    const list = JSON.parse(localStorage.getItem(KEY) ?? '[]') as DiagEvent[];
    list.push({ t: Date.now(), src: 'page', e: event, d: detail.slice(0, 400) });
    localStorage.setItem(KEY, JSON.stringify(list.slice(-150)));
  } catch { /* logging must never break anything */ }
}

export function diagEvents(): DiagEvent[] {
  try {
    const b = androidBridge();
    return JSON.parse(b?.diagEvents ? b.diagEvents() : localStorage.getItem(KEY) ?? '[]') as DiagEvent[];
  } catch { return []; }
}
