// chessmen: indexes of the Chess Intelligence decision log (TASK #022 phase 0, lila-fork/docs/CI_OBSERVABILITY.md).
// Run once per server, safe to run again:  mongosh lichess chessmen/deploy/ci-log-indexes.js
// The move documents are found by their _id ("<game>:<ply>"); "at" serves the statistics by date and the
// retention cleanup that lila runs every 6 hours.
db.chessmen_ci_move.createIndex({ at: 1 });
db.chessmen_ci_game.createIndex({ at: 1 });
db.chessmen_ci_game.createIndex({ 'end.at': 1 }, { sparse: true });
// TASK #024 phase 2: the per-game AI persona (_id = game id); "from" finds rematches and AI continuations of a game
db.chessmen_ci_persona.createIndex({ from: 1 }, { sparse: true });
db.chessmen_ci_persona.createIndex({ at: 1 });
// chessmen: M-184, the welcome AI's guest-game counter (_id = anonymous guest key); forgotten 30 days after the last game
db.chessmen_welcome.createIndex({ at: 1 }, { expireAfterSeconds: 30 * 24 * 3600 });
print('chessmen_ci indexes ok');
