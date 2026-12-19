// Opens the web app in a headless, muted browser as a phone or a computer, with the clock
// standing still, and touches it the way a person would. Nothing can sound: the browser is
// muted and the page's audio elements are stand-ins.
import { createRequire } from 'node:module';
import { existsSync, readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { identity } from './host.mjs';
import { NOW } from './data.mjs';

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** playwright-core isn't a dependency of the project: YTMP_PW is the folder it's installed in. */
export function playwright() {
	const folder = process.env.YTMP_PW;
	if (!folder) throw new Error('Set YTMP_PW to a scratch folder where you ran: npm install playwright-core');
	return createRequire(join(resolve(folder), 'x.js'))('playwright-core').chromium;
}

export function launch() {
	const found = [
		process.env.YTMP_CHROME,
		'/usr/bin/chromium',
		'/usr/bin/google-chrome',
		'/usr/bin/microsoft-edge',
		'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
		'C:/Program Files/Google/Chrome/Application/chrome.exe',
		'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
	].find((c) => c && existsSync(c));
	if (!found) throw new Error('No Chromium, Chrome or Edge found: set YTMP_CHROME to one');
	return playwright().launch({ executablePath: found, headless: true, args: ['--mute-audio', '--force-color-profile=srgb', '--font-render-hinting=none', '--disable-lcd-text'] });
}

/** In the page, before anything else runs. */
function prepare({ now, identity, youtubeHere }) {
	const RealDate = Date;
	class StillDate extends RealDate {
		constructor(...args) {
			if (args.length) super(...args);
			else super(now);
		}
		static now() {
			return now;
		}
	}
	window.Date = StillDate;
	Math.random = (() => {
		let n = 1;
		return () => (n = (n * 16807) % 2147483647) / 2147483647;
	})();
	if (!localStorage.getItem('ytmp.name')) {
		localStorage.setItem('ytmp.name', 'Sam');
		localStorage.setItem('ytmp.identity', JSON.stringify(identity));
		localStorage.setItem('ytmp.session', JSON.stringify({ sessionToken: 'bench', account: identity.account }));
		localStorage.setItem('ytmp.youtubeHere', JSON.stringify(youtubeHere));
	}
	// Audio that never loads or plays, but says it does.
	const media = HTMLMediaElement.prototype;
	const of = new WeakMap();
	const state = (el) => of.get(el) ?? (of.set(el, { paused: true, at: 0, src: '' }), of.get(el));
	const tell = (el, ...names) => setTimeout(() => names.forEach((n) => el.dispatchEvent(new Event(n))));
	const define = (name, get, set) => Object.defineProperty(media, name, { configurable: true, get, set });
	define('src', function () { return state(this).src; }, function (v) { state(this).src = String(v); tell(this, 'loadedmetadata', 'canplay'); });
	define('paused', function () { return state(this).paused; });
	define('currentTime', function () { return state(this).at; }, function (v) { state(this).at = v; tell(this, 'seeked', 'timeupdate'); });
	define('duration', () => 214);
	define('readyState', () => 4);
	define('error', () => null);
	media.load = function () {};
	media.play = function () { state(this).paused = false; tell(this, 'play', 'playing'); return Promise.resolve(); };
	media.pause = function () { if (!state(this).paused) { state(this).paused = true; tell(this, 'pause'); } };

	// When the page answers a press: the first change to it, in the next frame that's drawn.
	const bench = (window.__bench = { pressed: 0, first: 0, last: 0, shift: 0, frames: [], counting: false });
	const press = () => Object.assign(bench, { pressed: performance.now(), first: 0, last: 0 });
	for (const type of ['pointerup', 'keydown']) addEventListener(type, (e) => e.isTrusted && press(), true);
	const changed = () => {
		if (!bench.pressed) return;
		const pressed = bench.pressed;
		requestAnimationFrame(() => setTimeout(() => {
			if (bench.pressed !== pressed) return;
			bench.first ||= performance.now();
			bench.last = performance.now();
		}));
	};
	new MutationObserver(changed).observe(document, { subtree: true, childList: true, attributes: true, characterData: true });
	new PerformanceObserver((list) => list.getEntries().forEach((e) => { if (!e.hadRecentInput) bench.shift += e.value; })).observe({ type: 'layout-shift', buffered: true });
	bench.count = () => {
		Object.assign(bench, { frames: [], counting: true });
		let last = 0;
		const tick = (t) => {
			if (last) bench.frames.push(t - last);
			last = t;
			if (bench.counting) requestAnimationFrame(tick);
		};
		requestAnimationFrame(tick);
	};
}

let pages = 0;

export const isPhone = (size) => size[0] < 1024;

/**
 * Opens [path] ("/room/SOLO") at [size]. [mode]: how YouTube Music answers ("slow", "error").
 * [still]: animations are skipped, as with reduced motion (screenshots).
 */
export async function open(browser, host, { path = '/room/SOLO', size = [412, 915], mode = '', still = false, cpu = 1, scale = 1 } = {}) {
	const phone = isPhone(size);
	const id = `p${pages++}`;
	const context = await browser.newContext({
		viewport: { width: size[0], height: size[1] }, isMobile: phone, hasTouch: phone, deviceScaleFactor: scale,
		locale: 'en-GB', timezoneId: 'UTC', colorScheme: 'dark', reducedMotion: still ? 'reduce' : 'no-preference', serviceWorkers: 'block', permissions: []
	});
	await context.addCookies([{ name: 'bench-page', value: id, url: host.url }, { name: 'bench-mode', value: mode, url: host.url }]);
	await context.addInitScript(prepare, { now: NOW, identity: identity(), youtubeHere: { home: true, search: false } });
	const css = process.env.YTMP_CSS && readFileSync(process.env.YTMP_CSS, 'utf8');
	if (css) await context.addInitScript((css) => addEventListener('DOMContentLoaded', () => document.head.append(Object.assign(document.createElement('style'), { textContent: css }))), css);
	const page = await context.newPage();
	page.setDefaultTimeout(4000);
	const errors = [];
	page.on('console', (m) => m.type() === 'error' && !(mode === 'error' && /502/.test(m.text())) && errors.push(m.text()));
	page.on('pageerror', (e) => errors.push(String(e)));
	const cdp = await context.newCDPSession(page);
	await page.goto(host.url + path);
	const it = new Hand(page, cdp, { phone, size, errors, room: host.page(id), context });
	// In the room, with whatever the first screen loads.
	for (let i = 0; i < 200 && path.startsWith('/room/') && !it.room.commands.length; i++) await sleep(25);
	for (let quiet = 0; quiet < 4 && !mode; await sleep(20)) quiet = it.room.busy ? 0 : quiet + 1;
	await it.settle(150);
	if (cpu > 1) await cdp.send('Emulation.setCPUThrottlingRate', { rate: cpu });
	return it;
}

/** A person's hand on the page: counts what it does. */
export class Hand {
	constructor(page, cdp, about) {
		Object.assign(this, about, { page, cdp });
		this.reset();
	}

	reset() {
		Object.assign(this, { taps: 0, swipes: 0, holds: 0, fields: 0, scrolls: 0, far: 0, hidden: 0, responses: [], done: 0 });
	}

	get steps() {
		return this.taps + this.swipes + this.holds + this.fields + this.scrolls;
	}

	close() {
		return this.context.close();
	}

	/** Until nothing has changed for a moment, and pictures and fonts are there. */
	async settle(quiet = 120, most = 3000) {
		await this.page.evaluate(([quiet, most]) => new Promise((resolve) => {
			let timer = setTimeout(done, quiet);
			const watch = new MutationObserver(() => (clearTimeout(timer), (timer = setTimeout(done, quiet))));
			const end = setTimeout(() => finish(), most);
			watch.observe(document, { subtree: true, childList: true, attributes: true, characterData: true });
			function done() {
				const moving = document.getAnimations().some((a) => a.playState === 'running' && a.effect?.getComputedTiming().iterations !== Infinity);
				const loading = [...document.images].some((i) => !i.complete && i.loading !== 'lazy');
				if (moving || loading) timer = setTimeout(done, 40);
				else finish();
			}
			function finish() {
				watch.disconnect();
				clearTimeout(end);
				clearTimeout(timer);
				resolve();
			}
		}), [quiet, most]);
	}

	/** The first thing that's really there to press, by role and name (a RegExp); [within] a part of the page, [x] what has to lie under that point across. */
	async find(name, { role = /button|link|menuitem|menuitemradio|tab|textbox|searchbox|combobox|slider|checkbox|radio|switch/, within = null, last = false, x = null } = {}) {
		const roles = typeof role === 'string' ? [role] : role.source.split('|');
		const from = within ?? this.page;
		const found = (await Promise.all(roles.map((r) => from.getByRole(r, { name }).all()))).flat();
		const all = (
			await Promise.all(
				found.map(async (el) => {
					const box = await el.boundingBox({ timeout: 500 }).catch(() => null);
					return box && (x === null || (box.x <= x && x <= box.x + box.width)) && box.width > 2 && box.height > 2 && (await this.reachable(el)) ? { el, box } : null;
				})
			)
		).filter(Boolean);
		const onScreen = ({ box }) => box.y >= 0 && box.y + box.height / 2 < this.size[1] && box.x >= 0 && box.x + box.width / 2 < this.size[0];
		all.sort((a, b) => onScreen(b) - onScreen(a) || a.box.y - b.box.y || a.box.x - b.box.x);
		return (last ? all.at(-1) : all[0])?.el ?? null;
	}

	/** Not behind something else (off the screen is fine: it can be scrolled to). */
	reachable(el) {
		return el.evaluate((node) => {
			if (node.closest('[inert]') || node.disabled) return false;
			const b = node.getBoundingClientRect();
			const x = b.x + b.width / 2;
			const y = b.y + b.height / 2;
			if (x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) {
				// Off the screen: there when what it scrolls in is in front.
				for (let a = node.parentElement; a; a = a.parentElement) {
					const s = getComputedStyle(a);
					if (s.position === 'fixed') return false;
					const c = a.getBoundingClientRect();
					if (!/auto|scroll/.test(s.overflowX + s.overflowY) || (a.scrollHeight <= a.clientHeight && a.scrollWidth <= a.clientWidth)) continue;
					const [cx, cy] = [c.x + c.width / 2, c.y + c.height / 2];
					if (cx < 0 || cy < 0 || cx >= innerWidth || cy >= innerHeight) continue;
					const at = document.elementFromPoint(cx, cy);
					return !!at && (a.contains(at) || at.contains(a));
				}
				const main = document.elementFromPoint(innerWidth / 2, innerHeight / 2);
				return !main?.closest('[role=dialog], [role=menu]');
			}
			const at = document.elementFromPoint(x, y);
			return !!at && (node.contains(at) || at.contains(node));
		}).catch(() => false);
	}

	/** Where to press [el]: scrolls to it first when needed (a step of its own). */
	async point(el) {
		let b = await el.boundingBox();
		if (!b) throw new Miss('a place to press');
		const seen = () => b.y + b.height / 2 > 0 && b.y + b.height / 2 < this.size[1] && b.x + b.width / 2 > 0 && b.x + b.width / 2 < this.size[0];
		if (!seen()) {
			this.scrolls++;
			await el.evaluate((n) => n.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' }));
			await this.settle();
			b = await el.boundingBox();
		}
		const y = b.y + b.height / 2;
		if (this.phone && y < this.size[1] / 4) this.far++;
		return [b.x + b.width / 2, y, b];
	}

	async answered() {
		await this.settle();
		const { pressed, first, last } = await this.page.evaluate(() => window.__bench);
		if (pressed && first) {
			this.responses.push(first - pressed);
			this.done += last - pressed;
		}
	}

	async tap(target, options) {
		const el = target instanceof RegExp ? await this.find(target, options) : target;
		if (!el) throw new Miss(target);
		const [x, y] = await this.point(el);
		this.taps++;
		if (this.phone) await this.page.touchscreen.tap(x, y);
		else await this.page.mouse.click(x, y);
		await this.answered();
	}

	/** Types [text] in the field that has the focus, or the one called [name]. */
	async type(text, name = /search/i) {
		const focused = await this.page.evaluate(() => /INPUT|TEXTAREA/.test(document.activeElement?.tagName));
		if (!focused) await this.tap(name, { role: /textbox|searchbox|combobox/ });
		this.fields++;
		await this.page.keyboard.insertText(text);
		await this.settle();
	}

	async key(key) {
		this.taps++;
		await this.page.keyboard.press(key);
		await this.answered();
	}

	touch(type, points) {
		return this.cdp.send('Input.dispatchTouchEvent', { type, touchPoints: points.map(([x, y]) => ({ x: Math.round(x), y: Math.round(y) })) });
	}

	/** Moves a finger (or the mouse, pressed) from [from] to [to]. */
	async drag(from, to, { steps = 12, wait = 0, ms = 160 } = {}) {
		const at = (i) => [from[0] + ((to[0] - from[0]) * i) / steps, from[1] + ((to[1] - from[1]) * i) / steps];
		if (this.phone) await this.touch('touchStart', [from]);
		else (await this.page.mouse.move(...from), await this.page.mouse.down());
		if (wait) await sleep(wait);
		for (let i = 1; i <= steps; i++) {
			if (this.phone) await this.touch('touchMove', [at(i)]);
			else await this.page.mouse.move(...at(i));
			await sleep(ms / steps);
		}
		if (this.phone) await this.touch('touchEnd', []);
		else await this.page.mouse.up();
	}

	/** Swipes [el] by [dx], [dy]. [hidden]: nothing on the screen says it's possible. */
	async swipe(el, dx, dy, { hidden = true } = {}) {
		const [x, y] = await this.point(el);
		this.swipes++;
		if (hidden) this.hidden++;
		await this.drag([x, y], [x + dx, y + dy]);
		await this.answered();
	}

	/** Holds a finger on [el] (the right mouse button on a computer). */
	async hold(el) {
		const [x, y] = await this.point(el);
		this.holds++;
		this.hidden++;
		if (this.phone) {
			// A finger held still: Android says "contextmenu", and lifting it does nothing more. A
			// headless browser has no long press of its own, so the bench says it.
			await this.touch('touchStart', [[x, y]]);
			await sleep(550);
			await this.page.evaluate(([x, y]) => {
				Object.assign(window.__bench, { pressed: performance.now(), first: 0, last: 0 });
				document.elementFromPoint(x, y).dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true, composed: true, clientX: x, clientY: y }));
			}, [x, y]);
			await this.touch('touchCancel', []);
		} else await this.page.mouse.click(x, y, { button: 'right' });
		await this.answered();
	}
}

/** Something a task needs isn't on the screen: that way of doing it doesn't exist. */
export class Miss extends Error {
	constructor(what) {
		super(`not there: ${what}`);
	}
}
