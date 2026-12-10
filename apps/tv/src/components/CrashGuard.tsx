import { Component, type ReactNode } from 'react';
import { androidBridge } from '../lib/android.ts';
import { diagLog } from '../lib/diag.ts';

/**
 * If the interface throws while drawing, React removes it and leaves a blank (black) screen that
 * nothing short of a restart would fix. Instead: log what happened and reload. If that keeps
 * happening (3 times in 3 minutes), stop reloading and show a recovery screen instead of looping.
 */
const RELOADS_KEY = 'noir.crashReloads';
export let crashed = false;

function recentReloads(): number[] {
  try { return (JSON.parse(localStorage.getItem(RELOADS_KEY) ?? '[]') as number[]).filter((t) => Date.now() - t < 180_000); } catch { return []; }
}

export class CrashGuard extends Component<{ children: ReactNode }, { error: Error | null; looping: boolean }> {
  state = { error: null as Error | null, looping: false };

  static getDerivedStateFromError(error: Error) { return { error }; }

  componentDidCatch(error: Error, info: { componentStack?: string | null }) {
    crashed = true;
    const where = (info.componentStack ?? '').split('\n').map((l) => l.trim()).filter(Boolean)[0] ?? '';
    diagLog('page-error', `${error.message} ${where}`.trim());
    const reloads = recentReloads();
    if (reloads.length >= 3) { this.setState({ looping: true }); return; }
    try { localStorage.setItem(RELOADS_KEY, JSON.stringify([...reloads, Date.now()])); } catch { /* ignore */ }
    setTimeout(() => location.reload(), 1200);
  }

  render() {
    if (!this.state.error) return this.props.children;
    if (!this.state.looping) return <div className="absolute inset-0 bg-ink-900" />;
    const restart = () => { const b = androidBridge(); if (b?.restart) b.restart(); else location.reload(); };
    return (
      <div className="absolute inset-0 grid place-items-center bg-ink-900 text-center"
        ref={(el) => { if (el) { const onKey = (e: KeyboardEvent) => { if (e.key === 'Enter') restart(); }; window.addEventListener('keydown', onKey); } }}>
        <div className="max-w-[56rem]">
          <h1 className="text-[2.6rem] font-semibold text-fg">NOIR ran into a problem</h1>
          <p className="mt-4 text-[1.4rem] leading-relaxed text-fg-muted">It’s been noted in Diagnostics. Press OK to restart NOIR. (Hold Back for more options.)</p>
          <p className="mt-6 font-mono text-[1rem] text-fg-dim">{this.state.error.message}</p>
          <button type="button" onClick={restart} className="mt-8 rounded-full bg-fg px-10 py-4 text-[1.4rem] font-medium text-ink-900 focus-ring">Restart NOIR</button>
        </div>
      </div>
    );
  }
}
