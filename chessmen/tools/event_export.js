// chessmen: one-time, read-only event export (PULUNG 2026-12-18; investigation for the Event Analytics module).
// Reads lila's game records and the AI decision log; writes nothing to the database.
// Prints CSV: one row per (game, registered participant). A row with eligible = yes is one ticket.
// The participant is the lila user id, which IS the ChessmenNumber (lila creates the account as UserName(number)).
//
// Run on the lila server (read-only):
//   mongosh --quiet lichess --eval 'var START="2026-12-18T14:15:00Z", END="2026-12-18T17:00:00Z", EXCLUDE="1001002125,1001002427", MODE="entries"' event_export.js > entries.csv
// MODE: entries (default) | summary (counts, pending games) | pending (games not finished yet)
//
// Rules (PULUNG configuration, see docs/reports/EVENT_ANALYTICS_INVESTIGATION.md):
//   window by game creation time, START inclusive, END exclusive; a substitution continuation takes the
//   creation time of its original game; registered accounts only (guests and AI Players get no row);
//   completed games only: mate, resignation, running out of time, stalemate, draw, variant end;
//   a game where the person never moved (fewer than 2 half-moves, nothing for 5 minutes) is 'not_started' and does
//   not hold up the drawing;
//   aborted / not started / abandoned (opponent left and the win was claimed or the AI took over) do not qualify;
//   organiser accounts in EXCLUDE get a row with eligible = no.
/* global START, END, EXCLUDE, MODE */
const t0 = new Date(typeof START !== 'undefined' ? START : '2026-12-18T14:15:00Z');
const t1 = new Date(typeof END !== 'undefined' ? END : '2026-12-18T17:00:00Z');
const excluded = new Set((typeof EXCLUDE !== 'undefined' ? EXCLUDE : '').split(',').map(s => s.trim()).filter(Boolean));
const mode = typeof MODE !== 'undefined' ? MODE : 'entries';

const STATUS = { 10: 'created', 20: 'started', 25: 'aborted', 30: 'mate', 31: 'resign', 32: 'stalemate', 33: 'abandoned',
  34: 'draw', 35: 'outoftime', 36: 'cheat', 37: 'nostart', 38: 'unknown', 60: 'variantend' };
const COMPLETED = new Set([30, 31, 32, 34, 35, 60]);
const SOURCE = { 1: 'lobby', 2: 'friend', 3: 'ai', 4: 'api', 6: 'position', 12: 'quick_pairing' };
const lim = b => (b < 181 ? b * 60 : (b - 180) * 15);
const tcOf = x => {
  if (!x.c) return 'correspondence';
  const b = x.c.buffer ? x.c.buffer : x.c.read(0, 2);
  return lim(b[0]) / 60 + '+' + b[1];
};
const speedOf = tc => {
  const [m, i] = tc.split('+').map(Number);
  const e = m * 60 + 40 * i;
  return isNaN(e) ? 'correspondence' : e < 30 ? 'ultrabullet' : e < 180 ? 'bullet' : e < 480 ? 'blitz' : e < 1500 ? 'rapid' : 'classical';
};

// games created in the window, plus continuations whose original game is in the window
const inWin = db.game5.find({ ca: { $gte: t0, $lt: t1 } }).toArray();
const ids = new Set(inWin.map(x => x._id));
const contRecs = db.chessmen_ci_game.find({ origin: 'substitution', originalGame: { $in: [...ids] } }, { originalGame: 1 }).toArray();
const extra = db.game5.find({ _id: { $in: contRecs.map(c => c._id).filter(id => !ids.has(id)) } }).toArray();
const games = inWin.concat(extra);
const ciGame = {};
db.chessmen_ci_game.find({ _id: { $in: games.map(x => x._id) } }, { origin: 1, originalGame: 1 }).forEach(c => (ciGame[c._id] = c));
const persona = {};
db.chessmen_ci_persona.find({ _id: { $in: games.map(x => x._id) } }, { strategy: 1, origin: 1, from: 1 }).forEach(p => (persona[p._id] = p));
const created = {};
games.forEach(x => (created[x._id] = x.ca));

const rows = [];
const pending = [];
for (const x of games) {
  const ai = (x.p0 && x.p0.ai) || (x.p1 && x.p1.ai) || 0;
  const cg = ciGame[x._id] || {};
  const pe = persona[x._id] || {};
  const origin = cg.origin || pe.origin || (ai ? 'new-game' : '');
  const original = origin === 'substitution' ? cg.originalGame || pe.from || '' : '';
  const qo = (pe.strategy || '').startsWith('queenOdds');
  const kind = ai
    ? qo ? 'queen_odds' : origin === 'substitution' ? 'ai_substitution' : x.so === 12 ? (origin === 'rematch' ? 'ai_fallback_rematch' : 'ai_fallback') : 'ai_other'
    : x.so === 2 ? 'friend' : x.so === 12 ? 'human_quick_pairing' : 'human_' + (SOURCE[x.so] || 'src' + x.so);
  const windowTime = original && created[original] ? created[original] : x.ca;
  const status = STATUS[x.s] || 'status' + x.s;
  const tc = tcOf(x);
  // fewer than 2 half-moves: the person never moved (lila deletes such games days later as unplayed): not started
  // (and nobody moved for 5 minutes: a newer game may still start)
  const notStarted = x.s < 25 && (x.t || 0) < 2 && Date.now() - (x.ua || x.ca) > 5 * 60000;
  if (x.s < 25) pending.push({ id: x._id, created: x.ca, last: x.ua || x.ca, status: notStarted ? 'not_started' : status, kind,
    members: (x.us || []).filter(u => u).length, blocks: !notStarted && (x.us || []).some(u => u) });
  const us = x.us || [];
  for (const [i, color] of [[0, 'white'], [1, 'black']]) {
    const p = i === 0 ? x.p0 : x.p1;
    if (p && p.ai) continue; // AI Players get no row
    // lila keeps registered players in `us`: [white] or ["", black] or [white, black] (BSONHandlers playerUids)
    const uid = us[i] || '';
    if (!uid) continue; // a guest: no row
    const opp = i === 0 ? x.p1 : x.p0;
    const oppUid = us[1 - i] || '';
    const opponent = opp && opp.ai ? 'ai' : oppUid ? 'member' : 'guest';
    let reason = '';
    if (windowTime < t0 || windowTime >= t1) reason = 'outside_window';
    else if (excluded.has(uid)) reason = 'organiser_account';
    else if (notStarted) reason = 'not_started';
    else if (x.s < 25) reason = 'not_finished';
    else if (x.s === 25 || x.s === 37) reason = 'aborted';
    else if (x.s === 33) reason = 'abandoned';
    else if (!COMPLETED.has(x.s)) reason = 'termination_' + status;
    rows.push({
      game_id: x._id, original_game_id: original, created_utc: x.ca.toISOString(),
      finished_utc: x.s >= 25 ? (x.ua || x.ca).toISOString() : '', chessmen_number: uid, color, opponent,
      game_type: kind, source: SOURCE[x.so] || 'src' + x.so, time_control: tc, speed: speedOf(tc),
      moves: Math.ceil((x.t || 0) / 2), termination: status, eligible: reason ? 'no' : 'yes', exclusion_reason: reason,
    });
  }
}
rows.sort((a, b) => (a.created_utc < b.created_utc ? -1 : a.created_utc > b.created_utc ? 1 : a.game_id < b.game_id ? -1 : a.game_id > b.game_id ? 1 : a.color < b.color ? -1 : 1));

if (mode === 'pending') {
  // blocks_drawing = yes: a registered player's game that is really being played; the drawing waits for it
  print('game_id,created_utc,last_move_utc,status,game_type,registered_players,minutes_since_last_move,blocks_drawing');
  pending.forEach(p => print([p.id, p.created.toISOString(), p.last.toISOString(), p.status, p.kind, p.members,
    Math.round((Date.now() - p.last) / 60000), p.blocks ? 'yes' : 'no'].join(',')));
} else if (mode === 'summary') {
  const elig = rows.filter(r => r.eligible === 'yes');
  const by = (arr, k) => arr.reduce((m, r) => ((m[r[k]] = (m[r[k]] || 0) + 1), m), {});
  printjson({
    window: { start: t0, endExclusive: t1, generatedAt: new Date() },
    gamesInWindow: games.length, pendingGames: pending.length, pendingBlockingDrawing: pending.filter(p => p.blocks).length,
    participantRows: rows.length, eligibleTickets: elig.length,
    eligibleAccounts: new Set(elig.map(r => r.chessmen_number)).size,
    accountsWithAnyRow: new Set(rows.map(r => r.chessmen_number)).size,
    exclusions: by(rows.filter(r => r.eligible === 'no'), 'exclusion_reason'),
    ticketsByGameType: by(elig, 'game_type'), ticketsBySpeed: by(elig, 'speed'),
  });
} else {
  const cols = ['game_id', 'original_game_id', 'created_utc', 'finished_utc', 'chessmen_number', 'color', 'opponent', 'game_type',
    'source', 'time_control', 'speed', 'moves', 'termination', 'eligible', 'exclusion_reason'];
  print(cols.join(','));
  rows.forEach(r => print(cols.map(c => r[c]).join(',')));
}
