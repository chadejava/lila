// chessmen: M-230 (CL Lab M-228). Reseeds the AI ratings of Easy, Improver 950 / 1100 and Casual that rest on almost no
// games: blitz (rapid, classical, "all") / bullet = Easy 800 / 850, Improver 950 985 / 1035, Improver 1100 1165 / 1215,
// Casual 1350 / 1400, deviation 200. Only documents with at most 5 games are touched (a measured rating stays); a level
// without a document starts from lila's seed table (ChessmenInternalRating.defaultSeeds, the same values).
// Run once per database, with the release that carries the new seeds:
//   mongosh --quiet lichess chessmen/deploy/m230_reseed.js            (dry run: prints what it would do)
//   mongosh --quiet lichess --eval 'var apply=true' chessmen/deploy/m230_reseed.js
const seeds = {
  'member-easy': { blitz: 800, bullet: 850 },
  'member-improver-950': { blitz: 985, bullet: 1035 },
  'member-improver-1100': { blitz: 1165, bullet: 1215 },
  'member-casual': { blitz: 1350, bullet: 1400 },
};
const doIt = typeof apply !== 'undefined' && apply === true;
let changed = 0;
for (const [key, s] of Object.entries(seeds)) {
  db.chessmen_ai_rating.find({ key: key }).forEach(d => {
    const seed = d.speed === 'bullet' ? s.bullet : s.blitz;
    if ((d.nb || 0) > 5) return print(`keep ${d._id}: ${Math.round(d.r)} after ${d.nb} games`);
    print(`${doIt ? 'set' : 'would set'} ${d._id}: ${Math.round(d.r)} (d ${Math.round(d.d)}, ${d.nb} games) -> ${seed} (d 200)`);
    if (doIt) {
      db.chessmen_ai_rating.updateOne(
        { _id: d._id },
        { $set: { r: seed, d: 200, seed: seed, at: new Date(), m230: { r: d.r, d: d.d, seed: d.seed } } },
      );
      changed++;
    }
  });
}
print(doIt ? `changed ${changed}` : 'dry run: nothing changed');
