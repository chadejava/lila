import type { ColorChoice } from 'lib/setup/color';
import type { ClockConfig } from 'lib/setup/interfaces';
import type { TimeMode } from 'lib/setup/timeControl';

export type Sort = 'rating' | 'time';
export type Mode = 'list' | 'chart';
export type Tab = 'pools' | 'real_time' | 'seeks' | 'now_playing';
export type GameType = 'hook' | 'friend' | 'ai';
export type GameMode = 'casual' | 'rated';

export interface Hook {
  id: string;
  clock: string;
  t: number; // time
  s: number; // speed
  i: number; // increment
  perf: Exclude<Perf, 'fromPosition'>;
  prov?: true; // is rating provisional
  u?: string; // username
  rating?: number;
  ra?: 1; // rated
  action: 'cancel' | 'join';
  disabled?: boolean;
}

export interface Seek {
  id: string;
  username: string;
  rating: number;
  mode: number;
  days?: number;
  perf: {
    key: Exclude<Perf, 'fromPosition'>;
  };
  provisional?: boolean;
  variant?: { key: VariantKey };
  action: 'joinSeek' | 'cancelSeek';
}

export interface Pool extends ClockConfig {
  id: PoolId;
}

export interface LobbyOpts {
  appElement: HTMLElement;
  tableElement: HTMLElement;
  socketSend: SocketSend;
  pools: Pool[];
  hasUnreadLichessMessage: boolean;
  playban: boolean;
  showRatings: boolean;
  data: LobbyData;
  bots?: boolean;
  aiOpponent?: boolean; // chessmen: server-side computer opponent (fishnet) available
  aiPlay?: boolean;
  aiNotice?: boolean; // chessmen: show the person-or-AI note and People only (config chessmen.ai-fallback.notice)
  aiFallback?: boolean; // chessmen: Quick Pairing may give an AI Player after a while (TASK #011 phase 2) // chessmen: Play with AI through Chess Intelligence, the /ai page (TASK #011)
  aiWipSince?: string; // chessmen: "under development" since (ISO instant)
  cmText?: Record<string, string>; // chessmen: our texts in the visitor's language (ChessmenUi.lobbyText)
}

export interface LobbyMe {
  isBot: boolean;
  username: string;
}

export interface LobbyData {
  seeks: Seek[];
  me?: LobbyMe;
  nbNowPlaying: number;
  nbMyTurn: number;
  nowPlaying: NowPlaying[];
  ratingMap: Record<Perf, RatingWithProvisional> | null;
  counters: { members: number; rounds: number };
}

type RatingWithProvisional = number;

export interface NowPlaying {
  fullId: string;
  gameId: string;
  fen: FEN;
  color: Color;
  orientation?: Color;
  lastMove: string;
  variant: {
    key: string;
    name: string;
  };
  speed: string;
  perf: string;
  rated: boolean;
  hasMoved: boolean;
  opponent: {
    id: string;
    username: string;
    rating?: number;
    ai?: number;
  };
  isMyTurn: boolean;
  secondsLeft?: number;
}

export interface PoolMember {
  id: PoolId;
  range?: PoolRange;
  blocking?: string;
  ai?: boolean; // chessmen: an AI Player may take over after the fallback window (TASK #011 phase 2)
  // chessmen: multi-time-control Quick Pairing: one of several pools searched at once; aiWait = this search
  // runs the AI fallback timer (only the first picked)
  multi?: boolean;
  aiWait?: boolean;
}

export type PoolId = string;
export type PoolRange = string;

export interface SetupStore {
  variant: VariantKey;
  fen: FEN;
  timeMode: TimeMode;
  gameMode: GameMode;
  color: ColorChoice;
  ratingMin: number;
  ratingMax: number;
  aiLevel: number;
  time: number;
  increment: number;
  days: number;
}

export interface ForceSetupOptions {
  variant?: VariantKey;
  fen?: FEN;
  timeMode?: TimeMode;
  time?: number;
  increment?: number;
  days?: number;
  mode?: GameMode;
  color?: ColorChoice;
}
