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
// M-398: the guest win target's state per guest key, removed one year after the guest's last game
db.chessmen_guest_ai.createIndex({ updatedAt: 1 }, { expireAfterSeconds: 365 * 24 * 3600 });
db.chessmen_guest_ai.createIndex({ pending: 1 }); // chessmen: M-420, a rematch finds the guest of the previous game
print('chessmen_ci indexes ok');
