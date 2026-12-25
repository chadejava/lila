// chessmen: M-220 (CL Lab M-217 A4). Reseeds the AI ratings of the weak levels that rest on almost no games:
// member-beginner 450, member-easy 1100 blitz / 1150 bullet, member-casual 1250 / 1300, deviation 200.
// Only documents with at most 5 games are touched (a measured rating stays). Run once per database, at the release:
//   mongosh --quiet lichess chessmen/deploy/m220_reseed.js            (dry run: prints what it would do)
//   mongosh --quiet lichess --eval 'var apply=true' chessmen/deploy/m220_reseed.js
const seeds = {
  'member-beginner': { blitz: 450, bullet: 450 },
  'member-easy': { blitz: 1100, bullet: 1150 },
  'member-casual': { blitz: 1250, bullet: 1300 },
};
const doIt = typeof apply !== 'undefined' && apply === true;
let changed = 0;
for (const [key, s] of Object.entries(seeds)) {
  db.chessmen_ai_rating.find({ key: key }).forEach(d => {
    const seed = d.speed === 'bullet' ? s.bullet : s.blitz; // rapid, classical and "all" use blitz
    if ((d.nb || 0) > 5) return print(`keep ${d._id}: ${Math.round(d.r)} after ${d.nb} games`);
    print(`${doIt ? 'set' : 'would set'} ${d._id}: ${Math.round(d.r)} (d ${Math.round(d.d)}, ${d.nb} games) -> ${seed} (d 200)`);
    if (doIt) {
      db.chessmen_ai_rating.updateOne(
        { _id: d._id },
        { $set: { r: seed, d: 200, seed: seed, at: new Date(), m220: { r: d.r, d: d.d, seed: d.seed } } },
      );
      changed++;
    }
  });
}
print(doIt ? `changed ${changed}` : 'dry run: nothing changed');
