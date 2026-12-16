// chessmen: indexes of the Chess Intelligence decision log (TASK #022 phase 0, lila-fork/docs/CI_OBSERVABILITY.md).
// Run once per server, safe to run again:  mongosh lichess chessmen/deploy/ci-log-indexes.js
// The move documents are found by their _id ("<game>:<ply>"); "at" serves the statistics by date and the
// retention cleanup that lila runs every 6 hours.
db.chessmen_ci_move.createIndex({ at: 1 });
db.chessmen_ci_game.createIndex({ at: 1 });
db.chessmen_ci_game.createIndex({ 'end.at': 1 }, { sparse: true });
print('chessmen_ci indexes ok');
