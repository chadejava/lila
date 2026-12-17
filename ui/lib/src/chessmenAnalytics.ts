// chessmen: analytics events (TASK #015 phase 1B, lila-fork/docs/ANALYTICS.md).
// public/javascripts/chessmen-analytics.js does the work (allowlists, consent, debug log); this only hands
// events over, and queues them when that script has not started yet. Never throws, never waits.

type Params = Record<string, string | number | undefined>;
interface Opts {
  once?: string; // keep the event once per browser tab for this key (refresh, reconnect, re-render)
  onceMinutes?: number;
}

export function cmTrack(event: string, params: Params = {}, opts?: Opts): void {
  try {
    const w = window as any;
    if (w.cmAnalytics?.track) w.cmAnalytics.track(event, params, opts);
    else {
      const q = (w.cmAnalyticsQ ||= []);
      if (Array.isArray(q) && q.length < 50) q.push([event, params, opts]);
    }
  } catch {}
}

export const cmWaitBucket = (seconds: number): string =>
  seconds < 10 ? '0-10s' : seconds < 30 ? '10-30s' : seconds < 60 ? '30-60s' : seconds < 120 ? '60-120s' : '120s+';

export const cmMovesBucket = (moves: number): string =>
  moves < 10 ? '0-9 moves' : moves < 30 ? '10-29 moves' : moves < 60 ? '30-59 moves' : '60+ moves';

/* a short local key for "once" (never sent: the analytics script keeps it in this tab only) */
export const cmOnceKey = (id: string): string => {
  let h = 0;
  for (let i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) | 0;
  return (h >>> 0).toString(36);
};

/* TASK #027 phase 1.2: a queen odds game (either start without a queen) and where it came from: "hero" (home card) or
 * "menu" (?cm= on the first game page, kept for this game in this tab and taken out of the address), "rematch"
 * (a rematch asked from a queen odds game in this tab), else "other". undefined: not a queen odds game. */
const qoBoards = ['rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNB1KBNR', 'rnb1kbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR'];

export function cmQueenOddsOrigin(gameId: string, initialFen?: string): string | undefined {
  if (!initialFen || !qoBoards.includes(initialFen.split(' ')[0])) return undefined;
  try {
    const key = `cm-qo-origin:${gameId}`;
    const url = new URL(location.href);
    const cm = url.searchParams.get('cm');
    if (cm === 'hero' || cm === 'menu') {
      sessionStorage.setItem(key, cm);
      url.searchParams.delete('cm');
      history.replaceState(history.state, '', url.pathname + url.search + url.hash);
    } else if (!sessionStorage.getItem(key)) {
      const asked = Number(sessionStorage.getItem('cm-qo-rematch') || 0);
      sessionStorage.setItem(key, Date.now() - asked < 5 * 60 * 1000 ? 'rematch' : 'other');
      sessionStorage.removeItem('cm-qo-rematch');
    }
    return sessionStorage.getItem(key) || 'other';
  } catch {
    return 'other';
  }
}

export function cmQueenOddsRematchAsked(): void {
  try {
    sessionStorage.setItem('cm-qo-rematch', String(Date.now()));
  } catch {}
}
