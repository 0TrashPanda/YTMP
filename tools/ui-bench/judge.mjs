#!/usr/bin/env node
// Puts two versions' pictures next to each other for the judges, as A and B in an order only
// key.json knows.
//
//   node tools/ui-bench/judge.mjs <old run> <new run> <folder> <screen-size> [<screen-size> …]
//
// For every judge a folder (1, 2, 3) with A-<screen>.png and B-<screen>.png. key.json, kept
// outside those folders, says which letter is the new one for each judge.
import { copyFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { randomInt } from 'node:crypto';
import { join } from 'node:path';

const [before, after, folder, ...screens] = process.argv.slice(2);
const key = {};
for (const judge of [1, 2, 3]) {
	const dir = join(folder, String(judge));
	mkdirSync(dir, { recursive: true });
	key[judge] = randomInt(2) ? 'A' : 'B';
	for (const screen of screens) {
		copyFileSync(join(after, `${screen}.png`), join(dir, `${key[judge]}-${screen}.png`));
		copyFileSync(join(before, `${screen}.png`), join(dir, `${key[judge] === 'A' ? 'B' : 'A'}-${screen}.png`));
	}
}
writeFileSync(join(folder, 'key.json'), JSON.stringify(key));
console.log(`${folder}: the new one is ${JSON.stringify(key)}`);
