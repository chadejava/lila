// chessmen: M-360, a game tile offers the coach's game. A signed-in student with an open game assignment who presses a
// game tile first sees a small window: the coach's game, or the tile's game. All rules are on the chess.men site
// (/api/play/coach-offer, with the chess.men cookie): this page asks once when it opens, so a press never waits for
// it (at most a second while that first answer is still on its way). No answer, or no assignment: the tile starts
// the normal game as before. "Play 10+5" starts the tile's game and we don't ask again today: the cookie
// cm_coach_later on .chess.men, shared with the chess.men site's home page (its js/home.js). Closing starts nothing.
// The site never sends the level, and never that the opponent is artificial intelligence.
import { escapeHtml } from 'lib';
import { domDialog } from 'lib/view';

interface Offer {
  offer: boolean;
  id: number;
  coach: string; // the coach's time control, "" = any time (then the tile's time is used)
  texts: { title: string; clock: string; count: string; play: string; normal: string; close: string };
}

const todayKey = (): string => {
  const d = new Date();
  return `${d.getFullYear()}-${d.getMonth() + 1}-${d.getDate()}`;
};

const laterToday = (): boolean => document.cookie.match(/(?:^|; )cm_coach_later=([^;]*)/)?.[1] === todayKey();

function writeLater(): void {
  const host = location.hostname;
  const domain = host === 'chess.men' || host.endsWith('.chess.men') ? '; domain=.chess.men' : '';
  document.cookie = `cm_coach_later=${todayKey()}${domain}; path=/; max-age=172800; samesite=lax; secure`;
}

const lang = (): string => (document.documentElement.lang?.startsWith('id') ? 'id' : 'en');

export class CoachOffer {
  private offer?: Offer;
  private asked?: Promise<void>;
  private settled = false;
  private site = '';

  constructor(private readonly me: string | undefined) {
    if (!me || laterToday()) return;
    try {
      this.site = new URL(
        document.querySelector<HTMLElement>('#top [data-cm-menu]')?.dataset.cmMenu ?? '',
      ).origin;
    } catch {
      return;
    }
    this.asked = fetch(`${this.site}/api/play/coach-offer?n=${encodeURIComponent(me)}&lang=${lang()}`, {
      credentials: 'include',
    })
      .then(r => (r.ok ? r.json() : undefined))
      .then((d?: Offer) => {
        if (d?.offer && d.id > 0 && d.texts) this.offer = d;
      })
      .catch(() => {})
      .finally(() => (this.settled = true));
  }

  /** A game tile was pressed: normal() starts the tile's game as before. */
  tile(tc: string, normal: () => void): void {
    if (!this.asked || laterToday()) return normal();
    const decide = () => (this.offer ? this.show(this.offer, tc, normal) : normal());
    if (this.settled) decide();
    else Promise.race([this.asked, new Promise(r => setTimeout(r, 1000))]).then(decide);
  }

  private show(o: Offer, tc: string, normal: () => void): void {
    const t = o.texts;
    const html =
      `<h2 class="cm-offer__title">${escapeHtml(t.title)}</h2>` +
      (o.coach && t.clock ? `<p class="cm-offer__line">${escapeHtml(t.clock.replace('{1}', tc))}</p>` : '') +
      `<p class="cm-offer__count">${escapeHtml(t.count)}</p>` +
      `<p class="cm-offer__error none"></p>` +
      `<div class="cm-offer__actions">` +
      `<button type="button" class="button cm-offer__play">${escapeHtml(t.play)}</button>` +
      `<button type="button" class="button button-empty cm-offer__normal">${escapeHtml(t.normal.replace('{0}', tc))}</button>` +
      `</div>`;
    domDialog({
      htmlText: html,
      class: 'cm-offer',
      modal: true,
      show: true,
      closeButton: true,
      focus: '.cm-offer__play',
      actions: [
        {
          selector: '.cm-offer__normal',
          listener: (_, dlg) => {
            writeLater();
            this.offer = undefined;
            dlg.close();
            normal();
          },
        },
        {
          selector: '.cm-offer__play',
          listener: (_, dlg) => {
            const buttons = dlg.view.querySelectorAll<HTMLButtonElement>('button');
            buttons.forEach(b => (b.disabled = true));
            const body = new URLSearchParams({ id: String(o.id), n: this.me ?? '', tc, lang: lang() });
            fetch(`${this.site}/api/play/coach-offer`, { method: 'POST', credentials: 'include', body })
              .then(r => r.json())
              .then((d: { ok?: boolean; url?: string; message?: string }) => {
                if (!d.ok || !d.url) return Promise.reject(d.message);
                location.href = d.url;
                return undefined;
              })
              .catch((msg?: unknown) => {
                buttons.forEach(b => (b.disabled = false));
                const err = dlg.view.querySelector<HTMLElement>('.cm-offer__error');
                if (err && typeof msg === 'string' && msg) {
                  err.textContent = msg;
                  err.classList.remove('none');
                }
              });
          },
        },
      ],
    });
  }
}
