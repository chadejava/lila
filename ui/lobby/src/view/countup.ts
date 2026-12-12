// chessmen: "Under development" count-up timers (server markup: ChessmenUi.underDevelopment).
// Each `.cm-countup[data-since]` shows the time since the feature was put on the list.

export const countupText = (since: string): string => {
  const s = Math.max(0, Math.floor((Date.now() - new Date(since).getTime()) / 1000));
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${Math.floor(s / 86400)} d ${pad(Math.floor((s % 86400) / 3600))}:${pad(Math.floor((s % 3600) / 60))}:${pad(s % 60)}`;
};

export function startCountups(): void {
  const tick = () =>
    document.querySelectorAll<HTMLElement>('.cm-countup[data-since]').forEach(el => {
      el.textContent = countupText(el.dataset.since!);
    });
  tick();
  setInterval(tick, 1000);
}
