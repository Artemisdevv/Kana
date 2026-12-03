// Usage: node tools/build-oewn.mjs <english-wordnet-2025-plus.zip> <WordNet-3.0.tar.gz>
import { createHash } from 'node:crypto';
import { tmpdir } from 'node:os';
import { mkdtempSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { mkdirSync, readFileSync, renameSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const [oewnArchive, legacyArchive] = process.argv.slice(2);
if (!oewnArchive || !legacyArchive) throw new Error('Pass the pinned OEWN Plus and WordNet 3.0 archives.');
for (const [path, expected] of [[oewnArchive, '8360c45a8e066d9f73ff7682172d70ffae48a2604ac23e5ca7f43abcabc004a6'], [legacyArchive, '640db279c949a88f61f851dd54ebbb22d003f8b90b85267042ef85a3781d3a52']]) {
  const hash = createHash('sha256').update(readFileSync(path)).digest('hex');
  if (hash !== expected) throw new Error(`Unexpected SHA-256 for ${path}: ${hash}`);
}
const temp = mkdtempSync(join(tmpdir(), 'kana-wordnet-'));
for (const archive of [oewnArchive, legacyArchive]) {
  const result = spawnSync('tar', ['-xf', archive, '-C', temp], { encoding: 'utf8' });
  if (result.status !== 0) throw new Error(result.stderr || String(result.error));
}
const source = join(temp, 'oewn2025-plus');
const legacy = join(temp, 'WordNet-3.0', 'dict');
const assets = fileURLToPath(new URL('../app/src/main/assets/dictionary/', import.meta.url));
const database = join(assets, 'oewn-2025-plus.sqlite.staging');
mkdirSync(assets, { recursive: true });
const parts = ['noun', 'verb', 'adj', 'adv'];
const sql = [
  '.bail on', 'PRAGMA journal_mode=OFF;', 'BEGIN;',
  'CREATE TABLE sense(id INTEGER PRIMARY KEY, pos INTEGER NOT NULL, gloss TEXT NOT NULL);',
  'CREATE TABLE term(word TEXT PRIMARY KEY, senses BLOB NOT NULL) WITHOUT ROWID;',
  'CREATE TABLE exception(word TEXT PRIMARY KEY, lemmas TEXT NOT NULL) WITHOUT ROWID;',
];
const quote = value => "'" + value.replaceAll("'", "''") + "'";
const lines = file => readFileSync(join(source, file), 'utf8').split(/\r?\n/);
const normalize = value => value.normalize('NFKC').toLowerCase().replaceAll('_', ' ');
const terms = new Map();
const exceptions = new Map();
const partTerms = parts.map(() => new Set());
const properNames = new Map();
let senseId = 0;

for (const [pos, part] of parts.entries()) {
  const offsets = new Map();
  for (const line of lines('data.' + part)) {
    if (!/^\d{8} /.test(line)) continue;
    offsets.set(line.slice(0, 8), ++senseId);
    const fields = line.split(/\s+/);
    const wordCount = Number.parseInt(fields[3], 16);
    const names = new Set();
    for (let i = 0; i < wordCount; i++) {
      const lemma = fields[4 + i * 2].replace(/\([ap]\)$/, '');
      if (/^[A-Z]/.test(lemma)) names.add(normalize(lemma));
    }
    properNames.set(senseId, names);
    const gloss = line.slice(line.indexOf(' | ') + 3).trim();
    const pieces = gloss.split(/;\s*(?=")/);
    const examples = [];
    while (pieces.length > 1) {
      const example = /^"(.+)"$/.exec(pieces.at(-1));
      if (!example) break;
      pieces.pop();
      examples.unshift(example[1]);
    }
    const formattedGloss = [pieces.join('; '), ...examples].join('\n');
    sql.push(`INSERT INTO sense VALUES(${senseId},${pos},${quote(formattedGloss)});`);
  }

  for (const line of lines('index.' + part)) {
    if (!line || /^\s/.test(line)) continue;
    const fields = line.trim().split(/\s+/);
    const word = normalize(fields[0]);
    partTerms[pos].add(word);
    const ids = fields.slice(6 + Number(fields[3])).map(offset => offsets.get(offset));
    if (ids.length !== Number(fields[2]) || ids.some(id => id === undefined)) {
      throw new Error('Invalid sense offsets for ' + word);
    }
    terms.set(word, [...(terms.get(word) ?? []), ...ids]);
  }

  for (const line of lines(part + '.exc')) {
    const [word, ...lemmas] = line.trim().split(/\s+/).map(normalize);
    if (!word || !lemmas.length) continue;
    const candidates = lemmas.map(lemma => pos + '\t' + lemma);
    exceptions.set(word, [...new Set([...(exceptions.get(word) ?? []), ...candidates])]);
  }
}

// Keep legacy exceptions only when their target remains present in the corresponding OEWN part.
for (const [pos, part] of parts.entries()) {
  for (const line of readFileSync(join(legacy, part + '.exc'), 'utf8').split(/\r?\n/)) {
    const [word, ...lemmas] = line.trim().split(/\s+/).map(normalize);
    if (!word) continue;
    const valid = lemmas.filter(lemma => partTerms[pos].has(lemma)).map(lemma => pos + '\t' + lemma);
    if (valid.length) exceptions.set(word, [...new Set([...(exceptions.get(word) ?? []), ...valid])]);
  }
}
for (const [word, ids] of [...terms].sort()) {
  // Retain source sense order within each group while placing case-marked names
  // and abbreviations after ordinary lexical senses for the same headword.
  ids.sort((a, b) => Number(properNames.get(a).has(word)) - Number(properNames.get(b).has(word)));
  const buffer = Buffer.alloc(ids.length * 4);
  ids.forEach((id, index) => buffer.writeInt32LE(id, index * 4));
  sql.push(`INSERT INTO term VALUES(${quote(word)},X'${buffer.toString('hex')}');`);
}
for (const [word, candidates] of [...exceptions].sort()) {
  sql.push(`INSERT INTO exception VALUES(${quote(word)},${quote(candidates.join('\n'))});`);
}
sql.push('COMMIT;', 'VACUUM;', 'PRAGMA integrity_check;');

try {
  const result = spawnSync('sqlite3', [database], { input: sql.join('\n'), encoding: 'utf8' });
  if (result.status !== 0 || result.stdout.trim().split(/\r?\n/).at(-1) !== 'ok') {
    throw new Error(result.error ?? result.stderr ?? 'SQLite integrity check failed.');
  }
  renameSync(database, join(assets, 'oewn-2025-plus.sqlite'));

  console.log(`${terms.size} terms, ${senseId} senses, ${exceptions.size} inflected forms`);
} finally {
  rmSync(database, { force: true });
  rmSync(temp, { recursive: true, force: true });
}
