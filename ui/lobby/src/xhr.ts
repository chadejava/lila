import debounce from 'debounce-promise';

import { json as xhrJson, form } from 'lib/xhr';

import type { NowPlaying, Pool, Seek } from './interfaces';

export const seeks: () => Promise<Seek[]> = debounce(() => xhrJson('/lobby/seeks'), 3000, { leading: true });

type NowPlayingRes = {
  nowPlaying: NowPlaying[];
  nbMyTurn: number;
};

export const nowPlaying = () => xhrJson<NowPlayingRes>('/account/now-playing');

// chessmen: M-194, does the new game of this search exist? (members: by account; guests: by this page's socket id)
export const myGame = (): Promise<{ redirect?: RedirectToObj }> =>
  xhrJson('/lobby/my-game?sri=' + encodeURIComponent(site.sri));

// chessmen: ai = an AI Player may take over after the fallback window (TASK #011 phase 2)
// chessmen: multi = one of several time controls searched at once; aiWait = false for all but the first picked
export const anonPoolSeek = (pool: Pool, ai = false, multi = false, aiWait = true) =>
  xhrJson('/setup/hook/' + site.sri + '?' + (ai ? 'ai=1&' : '') + (multi ? 'multi=1&' : '') + (aiWait ? '' : 'aiw=0'), {
    method: 'POST',
    body: form({
      variant: 1,
      timeMode: 1,
      time: pool.lim,
      increment: pool.inc,
      days: 1,
      color: 'random',
    }),
  });
