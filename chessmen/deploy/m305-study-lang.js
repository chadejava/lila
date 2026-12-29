// chessmen M-305: the language of the 10 public lesson studies on prod (run once at the release):
//   mongosh lichess --quiet chessmen/deploy/m305-study-lang.js
// Only sets a study that has no language yet; prints what it changed.
const set = {
  id: ['LW1f2woR', 'zn9xkwvN', 'ffkoNFi2', 'wj6yHA1H', 'F8BskrWo'],
  en: ['MsOuWIvu', '6WbP5GPS', 'wwgNy93V', 'PHbcFW1O', 'XKPVzR6J'],
};
for (const [lang, ids] of Object.entries(set)) {
  for (const id of ids) {
    const s = db.study.findOne({ _id: id }, { name: 1, lang: 1, visibility: 1 });
    if (!s) print(`missing  ${id}`);
    else if (s.lang) print(`kept     ${id} ${s.lang} ${s.name}`);
    else {
      db.study.updateOne({ _id: id, lang: { $exists: false } }, { $set: { lang } });
      print(`set      ${id} ${lang} ${s.visibility} ${s.name}`);
    }
  }
}
