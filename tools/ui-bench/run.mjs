#!/usr/bin/env node
// Measures the web app: see README.md.
//
//   node tools/ui-bench/run.mjs [--out folder] [--build folder] [--holdout]
//                               [--only tasks|screens|speed] [--base result.json]
//
// YTMP_CSS: a style sheet put over the app (the judges' broken versions). YTMP_WHY=1 also says why a way of doing a task didn't work.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { check, durations, focus } from './checks.mjs';
import { startHost } from './host.mjs';
import { Miss, isPhone, launch, open, sleep } from './page.mjs';
import { SCREENS } from './screens.mjs';
import { HOLDOUT_TASKS, TASKS, openNext, openPlayer } from './tasks.mjs';

const at = (name) => process.argv.indexOf(`--${name}`);
const arg = (name) => (at(name) > 0 ? process.argv[at(name) + 1] : undefined);
const holdout = at('holdout') > 0;
const only = arg('only');
const does = (part) => !only || only === part;
const why = (...words) => process.env.YTMP_WHY && console.log(...words);
const out = arg('out') ?? 'ui-bench-out';
const SIZES = holdout ? [[375, 667], [768, 1024], [1920, 1080]] : [[360, 800], [412, 915], [1440, 900]];
const PHONE = holdout ? [375, 667] : [412, 915];
const tasks = holdout ? [...TASKS, ...HOLDOUT_TASKS] : TASKS;
const label = (size) => size.join('x');
const round = (n, to = 10) => Math.round(n * to) / to;
const sum = (list) => list.reduce((a, b) => a + b, 0);
const median = (list) => (list.length ? [...list].sort((a, b) => a - b)[Math.floor(list.length / 2)] : 0);

/** Does [jobs], [n] at a time. */
async function pool(jobs, n) {
	const left = [...jobs];
	await Promise.all(
		Array.from({ length: n }, async () => {
			while (left.length) await left.shift()();
		})
	);
}

mkdirSync(out, { recursive: true });
const began = Date.now();
const mark = (part) => why(part, Math.round((Date.now() - began) / 1000), 's');
const host = await startHost(arg('build'));
// Several browsers, as each draws all its pages in one process.
const browsers = await Promise.all([launch(), launch(), launch(), launch()]);
let turn = 0;
const newPage = (options) => open(browsers[turn++ % browsers.length], host, options);
const result = { holdout, tasks: {}, screens: {}, speed: {}, shapes: {}, dropped: {} };

function add(kind, values) {
	const all = (result.shapes[kind] ??= {});
	for (const [v, n] of Object.entries(values)) all[v] = (all[v] ?? 0) + n;
}

/** Every way of doing a task, at every size; the one with the fewest steps counts. */
async function tryWay(task, size, name) {
	const h = await newPage({ path: task.path, size, still: true });
	try {
		await task.ways[name](h);
		for (let i = 0; i < 8 && !(await task.goal(h)); i++) await sleep(50);
		if (!(await task.goal(h))) return why(task.id, label(size), name, 'did not get there', h.room.commands.join());
		const found = { way: name, steps: h.steps, hidden: h.hidden, far: h.far };
		const entry = ((result.tasks[task.id] ??= {})[label(size)] ??= { steps: Infinity, hidden: 0, far: 0, seen: null });
		const better = found.steps - entry.steps || found.hidden - entry.hidden || found.far - entry.far || Object.keys(task.ways).indexOf(name) - Object.keys(task.ways).indexOf(entry.way);
		if (entry.steps === Infinity || better < 0) Object.assign(entry, found);
		if (!found.hidden && (entry.seen === null || found.steps < entry.seen)) entry.seen = found.steps;
	} catch (e) {
		if (!(e instanceof Miss) && !/Timeout/.test(String(e))) throw e;
		why(task.id, label(size), name, String(e).split('\n')[0]);
	} finally {
		await h.close();
	}
}

/** A screen's picture, what's wrong on it, and how much of everything there is. */
async function tryScreen(name, size, empty) {
	const screen = SCREENS[name];
	const h = await newPage({ path: screen.path, mode: screen.mode, size, still: true });
	const entry = ((result.screens[name] ??= {})[label(size)] = {});
	try {
		await screen.go?.(h);
		await sleep(150);
		await h.settle();
		await h.page.screenshot({ path: join(out, `${name}-${label(size)}.png`) });
		const { problems, controls, ...shapes } = await check(h, empty);
		if (['home', 'player', 'results'].includes(name) && !isPhone(size)) problems.push(...(await focus(h)));
		Object.assign(entry, { problems: problems.map((p) => p.join(': ')).sort(), controls });
		for (const [kind, values] of Object.entries(shapes)) add(kind, values);
	} catch (e) {
		Object.assign(entry, { problems: [`broken: ${String(e).split('\n')[0]}`], controls: 0 });
	} finally {
		await h.close();
	}
}

/** How fast it answers, on a phone four times slower than this computer. */
async function tryTask(task, way) {
	const h = await newPage({ path: task.path, size: PHONE, cpu: 4 });
	try {
		await task.ways[way](h);
		const speed = (result.speed[task.id] ??= { first: [], done: [], shift: [] });
		speed.first.push(...h.responses);
		speed.done.push(h.done);
		speed.shift.push(await h.page.evaluate(() => window.__bench.shift));
		add('times', await h.page.evaluate(durations));
	} catch (e) {
		why('speed', task.id, String(e).split('\n')[0]);
	} finally {
		await h.close();
	}
}

async function tryFrames() {
	const h = await newPage({ size: PHONE, cpu: 4 });
	const during = async (what, act) => {
		await h.page.evaluate(() => window.__bench.count());
		await act();
		const frames = await h.page.evaluate(() => {
			window.__bench.counting = false;
			return window.__bench.frames;
		});
		(result.dropped[what] ??= []).push(sum(frames.map((d) => Math.max(0, Math.round(d / 16.67) - 1))));
	};
	try {
		await during('scroll', () => h.cdp.send('Input.synthesizeScrollGesture', { x: 200, y: 500, yDistance: -1200, speed: 1600, gestureSourceType: 'touch' }));
		await during('player', () => openPlayer(h));
		await during('next', () => openNext(h));
	} finally {
		await h.close();
	}
}

try {
	if (only !== 'screens') {
		const sizes = only === 'speed' ? [PHONE] : SIZES;
		await pool(sizes.flatMap((size) => tasks.flatMap((task) => Object.keys(task.ways).map((name) => () => tryWay(task, size, name)))), 11);
		mark('tasks');
	}
	if (does('screens')) {
		const empties = [];
		const jobs = SIZES.flatMap((size) =>
			Object.keys(SCREENS).map((name) => async () => {
				const empty = empties.pop() ?? (await browsers[0].newPage());
				await tryScreen(name, size, empty);
				empties.push(empty);
			})
		);
		await pool(jobs, 10);
		mark('screens');
	}
	if (does('speed')) {
		// Few at a time, so they don't slow each other.
		const can = tasks.filter((t) => result.tasks[t.id]?.[label(PHONE)]);
		await pool([0, 1, 2].flatMap(() => can.map((task) => () => tryTask(task, result.tasks[task.id][label(PHONE)].way))), 4);
		for (const s of Object.values(result.speed)) {
			Object.assign(s, { first: round(median(s.first)), worst: round(Math.max(0, ...s.first)), done: round(median(s.done)), shift: round(median(s.shift), 1000) });
		}
		await pool(Array.from({ length: 5 }, () => tryFrames), 2);
		mark('speed');
		for (const k of Object.keys(result.dropped)) result.dropped[k] = median(result.dropped[k]);
	}
} finally {
	await Promise.all(browsers.map((b) => b.close()));
	host.stop();
}

// What it comes to.
const perSize = (f) => Object.fromEntries(SIZES.map((s) => [label(s), f(label(s))]));
const total = (key) => perSize((s) => sum(tasks.map((t) => result.tasks[t.id]?.[s]?.[key] ?? 0)));
const kinds = {};
for (const sizes of Object.values(result.screens)) {
	for (const { problems } of Object.values(sizes)) for (const p of problems) kinds[p.split(':')[0]] = (kinds[p.split(':')[0]] ?? 0) + 1;
}
const speeds = Object.values(result.speed);
result.total = {
	impossible: does('tasks') ? tasks.flatMap((t) => SIZES.map(label).filter((s) => !result.tasks[t.id]?.[s]).map((s) => `${t.id} ${s}`)) : null,
	steps: total('steps'),
	far: total('far'),
	onlyHidden: perSize((s) => tasks.filter((t) => result.tasks[t.id]?.[s]?.seen === null).map((t) => t.id).join(' ')),
	problems: kinds,
	controls: Object.fromEntries(Object.keys(result.screens).filter((n) => SCREENS[n].main).map((n) => [n, perSize((s) => result.screens[n][s].controls)])),
	different: Object.fromEntries(Object.entries(result.shapes).map(([k, v]) => [k, Object.keys(v).length])),
	first: round(median(speeds.map((s) => s.first))),
	worst: round(Math.max(0, ...speeds.map((s) => s.worst))),
	done: round(sum(speeds.map((s) => s.done))),
	shift: round(sum(speeds.map((s) => s.shift)), 1000),
	dropped: result.dropped,
	seconds: Math.round((Date.now() - began) / 1000)
};
writeFileSync(join(out, 'result.json'), JSON.stringify(result, null, '\t'));
console.log(Object.entries(result.total).map(([k, v]) => `${k.padEnd(11)} ${JSON.stringify(v)}`).join('\n'));

// Against an earlier run: what's newly wrong.
if (arg('base')) {
	const base = JSON.parse(readFileSync(arg('base'), 'utf8'));
	const worse = [];
	for (const [name, sizes] of Object.entries(result.screens)) {
		for (const [size, { problems }] of Object.entries(sizes)) {
			const before = base.screens[name]?.[size]?.problems ?? [];
			for (const kind of new Set(problems.map((p) => p.split(':')[0]))) {
				const [a, b] = [before, problems].map((list) => list.filter((p) => p.startsWith(`${kind}:`)));
				if (b.length > a.length) worse.push(`${name} ${size} ${kind} ${a.length} → ${b.length}: ${b.filter((p) => !a.includes(p)).join(' | ')}`);
			}
		}
	}
	for (const t of tasks) {
		for (const s of SIZES.map(label)) {
			const [a, b] = [base.tasks[t.id]?.[s], result.tasks[t.id]?.[s]];
			if (a && b && b.steps > a.steps) worse.push(`${t.id} ${s}: ${a.steps} → ${b.steps} steps`);
		}
	}
	console.log(worse.length ? `\nWorse than before:\n${worse.join('\n')}` : '\nNothing newly wrong.');
}
