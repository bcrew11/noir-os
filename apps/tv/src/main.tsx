import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { loadFonts } from '@noir/ui';
import { App } from './App.tsx';
import { DreamApp } from './DreamApp.tsx';
import { BootIntro } from './components/BootIntro.tsx';
import { IntroCover } from './components/IntroCover.tsx';
import { CrashGuard, crashed } from './components/CrashGuard.tsx';
import { diagLog } from './lib/diag.ts';
import { setBackground } from './lib/background.ts';
import { useUI } from './store/ui.ts';
import './styles.css';
import { isStandalone } from './lib/android.ts';
import { startStandalone } from './standalone.ts';

// Inside the NOIR Android TV launcher, run self-contained (no NOIR server).
if (isStandalone()) startStandalone();
// Opened by the Android screensaver (NoirDream): show only the ambient display.
const params = new URLSearchParams(location.search);
const isDream = params.get('dream') === '1';
// Rendering the intro video (scripts/render-boot-video.mjs): only the intro, frames stepped by the script.
const isBootCapture = params.get('bootcapture') === '1';

// Anything that slips through gets noted, so a problem can be traced later (Settings → Diagnostics).
window.addEventListener('error', (e) => diagLog('page-error', `${e.message} @ ${String(e.filename).split('/').pop()}:${e.lineno}`));
window.addEventListener('unhandledrejection', (e) => diagLog('page-rejection', String((e.reason as Error)?.message ?? e.reason)));

// The launcher's black-screen watchdog asks this a moment after NOIR comes back on screen.
(window as unknown as { __noirAlive?: () => string }).__noirAlive = () => {
  if (crashed) return 'crashed';
  if (useUI.getState().asleep) { setBackground(false); return 'was-asleep'; } // on screen, so wake up
  const root = document.getElementById('root');
  return root && root.querySelectorAll('*').length > 5 ? 'ok' : 'empty';
};

void loadFonts();
createRoot(document.getElementById('root')!).render(
  <StrictMode>
    {isBootCapture ? <BootIntro level="full" onDone={() => {}} capture /> : isDream ? <DreamApp /> : <CrashGuard><App /><IntroCover /></CrashGuard>}
  </StrictMode>,
);
