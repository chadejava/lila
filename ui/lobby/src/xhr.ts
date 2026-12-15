import debounce from 'debounce-promise';

import { json as xhrJson, form } from 'lib/xhr';

import type { NowPlaying, Pool, Seek } from './interfaces';

export const seeks: () => Promise<Seek[]> = debounce(() => xhrJson('/lobby/seeks'), 3000, { leading: true });

type NowPlayingRes = {
  nowPlaying: NowPlaying[];
  nbMyTurn: number;
};

export const nowPlaying = () => xhrJson<NowPlayingRes>('/account/now-playing');

// chessmen: ai = an AI Player may take over after the fallback window (TASK #011 phase 2)
export const anonPoolSeek = (pool: Pool, ai = false) =>
  xhrJson('/setup/hook/' + site.sri + (ai ? '?ai=1' : ''), {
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
