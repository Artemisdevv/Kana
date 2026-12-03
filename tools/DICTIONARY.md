# Bundled offline dictionary

Kana uses Open English WordNet 2025 Plus by the Open English WordNet team,
derived from Princeton WordNet. It is distributed under CC BY 4.0 and the
Princeton WordNet license; see the bundled license files. Kana converts WNDB
data into SQLite, normalizes headwords, extracts examples, and supplements
OEWN's exception table with applicable Princeton WordNet 3.0 exceptions.

To regenerate, install Node.js and SQLite's `sqlite3` command-line tool and
run `node tools/build-oewn.mjs <oewn.zip> <wordnet.tar.gz>`. The script also
uses `tar` and checks both archive SHA-256 hashes before extraction:

* https://en-word.net/static/english-wordnet-2025-plus.zip —
  `8360c45a8e066d9f73ff7682172d70ffae48a2604ac23e5ca7f43abcabc004a6`
* https://wordnetcode.princeton.edu/3.0/WordNet-3.0.tar.gz —
  `640db279c949a88f61f851dd54ebbb22d003f8b90b85267042ef85a3781d3a52`

The generated file is `app/src/main/assets/dictionary/oewn-2025-plus.sqlite`.
The old Princeton builder is retained for reproducibility of the baseline.

## Regression benchmark

`node tools/dictionary-benchmark.cjs <baseline-sqlite> [results.json]`
compares the earlier lookup with an approximation of the current lookup over
the retained 120-item convenience corpus. It uses Node's `node:sqlite` and
does not execute Android code. A baseline can be extracted from the previous
revision of Kana. Inspect definitions and headwords, not just hit counts; a
match is not necessarily a useful definition. The original research and its
subjective intended-meaning judgments are in `.gradle/dictionary-research/`
when that local research directory is available.

On this corpus the old baseline matched 90/120 and the new implementation
matched 94/120. Against the earlier single-reviewer judgments, the useful
counts are 83 and 89: the new data adds smartphone, crowdfunding and snarky,
the noun sense of podcast, and the implementation resolves lay to lie and
credit cards to credit card. No baseline matches were lost in this corpus.
Ghosting, woke, fae, wherefore and sorceress still lack the intended useful
definition. This deliberately difficult sample is not representative of all
reading, and the useful counts are judgments rather than automated scores.
The benchmark keeps partial word-part fallbacks separate from complete matches;
with the current fallback rules, two additional selections have labeled
components. A component match does not establish the meaning of the phrase.

An exhaustive comparison of the original exception tables found 4,612 legacy
mappings whose target existed with the correct part of speech in the original
database. 4,610 remain recorded. OEWN lacks the verb nigrify, so nigrified no
longer resolves to that sense; OEWN has penetralium directly, whereas the old
exception mapped it to penetralia. Some remaining entries in Princeton's
exception files did not resolve to a matching indexed sense in the old database
either. Exception targets are never substituted when absent from the new index.
