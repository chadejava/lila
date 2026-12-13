// chessmen: load our CMS pages (markdown files in this folder) into the lila database.
// Usage (from the lila folder): mongosh --quiet lichess chessmen/cms/load.js
// English pages are in this folder; translations in a sub-folder per language (e.g. id/about.md).
// A translation is loaded only once Chacha has approved it: add it to `translations` below.
// lila shows the page in the visitor's language and falls back to English.
const fs = require('fs');
const path = require('path');

const pages = [
  { key: 'about', title: 'About chess.men', file: 'about.md' },
  { key: 'privacy', title: 'Privacy Policy', file: 'privacy.md' },
  { key: 'source', title: 'Source code', file: 'source.md' },
  { key: 'support', title: 'Support chess.men', file: 'support.md' },
  { key: 'tos', title: 'Terms of Service', file: 'tos.md' },
];

// approved translations: language (as lila stores it, e.g. 'id' for Bahasa Indonesia) -> page key -> title
const translations = {
  id: {
    about: 'Tentang chess.men', // approved by Chacha 2026-12-12
    privacy: 'Kebijakan Privasi', // approved by Chacha 2026-12-12
    tos: 'Ketentuan Layanan', // approved by Chacha 2026-12-12
    support: 'Dukung chess.men', // approved by Chacha 2026-12-12
    source: 'Kode Sumber', // approved by Chacha 2026-12-12
  },
  // Spanish, French, German: Claude's translation, used as is (Chacha 2026-12-12)
  es: {
    about: 'Acerca de chess.men',
    privacy: 'Política de privacidad',
    tos: 'Condiciones del servicio',
    support: 'Apoye a chess.men',
    source: 'Código fuente',
  },
  fr: {
    about: 'À propos de chess.men',
    privacy: 'Politique de confidentialité',
    tos: "Conditions d'utilisation",
    support: 'Soutenir chess.men',
    source: 'Code source',
  },
  de: {
    about: 'Über chess.men',
    privacy: 'Datenschutzerklärung',
    tos: 'Nutzungsbedingungen',
    support: 'chess.men unterstützen',
    source: 'Quellcode',
  },
};

const dir = path.join(process.cwd(), 'chessmen', 'cms');

// Markdown images must be full https URLs on the site's own domain (lila's image whitelist),
// so pages write {{base_url}} and we fill it in here: from CHESSMEN_BASE_URL, else from the
// server's deploy config (../deploy/lila-*.conf, base_url = "..."), else the dev site.
const baseUrl = (() => {
  if (process.env.CHESSMEN_BASE_URL) return process.env.CHESSMEN_BASE_URL.replace(/\/$/, '');
  const deploy = path.join(process.cwd(), '..', 'deploy');
  try {
    for (const name of fs.readdirSync(deploy).filter(n => /^lila-.*\.conf$/.test(n))) {
      const m = fs.readFileSync(path.join(deploy, name), 'utf8').match(/base_url\s*=\s*"([^"]+)"/);
      if (m) return m[1].replace(/\/$/, '');
    }
  } catch (_) {}
  print('no base_url found, using https://dev.chess.men');
  return 'https://dev.chess.men';
})();

const save = (key, language, title, file) => {
  const markdown = fs.readFileSync(file, 'utf8').replaceAll('{{base_url}}', baseUrl);
  const existing = db.cms_page.findOne({ key, language });
  if (existing) {
    db.cms_page.updateOne(
      { _id: existing._id },
      { $set: { title, markdown, live: true, by: 'lichess', at: new Date() } },
    );
    print(`updated ${key} ${language} (${existing._id})`);
  } else {
    const id = ('cm' + (language === 'en' ? '' : language) + key.replace(/[^a-z0-9]/gi, '')).slice(0, 8);
    db.cms_page.insertOne({ _id: id, key, language, title, markdown, live: true, by: 'lichess', at: new Date() });
    print(`created ${key} ${language} (${id})`);
  }
};

pages.forEach(p => save(p.key, 'en', p.title, path.join(dir, p.file)));

Object.entries(translations).forEach(([language, titles]) =>
  Object.entries(titles).forEach(([key, title]) => {
    const page = pages.find(p => p.key === key);
    save(key, language, title, path.join(dir, language, page.file));
  }),
);
