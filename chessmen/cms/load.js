// chessmen: load our CMS pages (markdown files in this folder) into the lila database.
// Usage (from the lila folder): mongosh --quiet lichess chessmen/cms/load.js
// Each entry: CMS page key -> markdown file and title. English only for now.
const fs = require('fs');
const path = require('path');

const pages = [
  { key: 'about', title: 'About chess.men', file: 'about.md' },
  { key: 'privacy', title: 'Privacy Policy', file: 'privacy.md' },
  { key: 'source', title: 'Source code', file: 'source.md' },
  { key: 'support', title: 'Support chess.men', file: 'support.md' },
  { key: 'tos', title: 'Terms of Service', file: 'tos.md' },
];

const dir = path.join(process.cwd(), 'chessmen', 'cms');

pages.forEach(p => {
  const markdown = fs.readFileSync(path.join(dir, p.file), 'utf8');
  const existing = db.cms_page.findOne({ key: p.key, language: 'en' });
  if (existing) {
    db.cms_page.updateOne(
      { _id: existing._id },
      { $set: { title: p.title, markdown, live: true, by: 'lichess', at: new Date() } },
    );
    print(`updated ${p.key} (${existing._id})`);
  } else {
    const id = 'cm' + p.key.replace(/[^a-z0-9]/gi, '').slice(0, 6);
    db.cms_page.insertOne({
      _id: id,
      key: p.key,
      language: 'en',
      title: p.title,
      markdown,
      live: true,
      by: 'lichess',
      at: new Date(),
    });
    print(`created ${p.key} (${id})`);
  }
});
