// What a computer can see wrong on a screen, and how much of everything there is on it.

/** Runs in the page. */
function look() {
	const W = innerWidth;
	const H = innerHeight;
	const problems = [];
	const say = (kind, what) => problems.push([kind, what.replace(/\s+/g, ' ').trim().slice(0, 70)]);
	const top = (x, y) => document.elementFromPoint(Math.min(W - 1, Math.max(0, x)), Math.min(H - 1, Math.max(0, y)));
	/** [el] gets a press at that point (or the label around it does). */
	const on = (el, x, y) => {
		const at = top(x, y);
		return !!at && (el.contains(at) || (!!el.closest('label') && at.closest('label') === el.closest('label')));
	};
	const opacityOf = (el) => {
		let o = 1;
		for (let a = el; a; a = a.parentElement) o *= +getComputedStyle(a).opacity;
		return o;
	};

	if (document.documentElement.scrollWidth > W + 1) say('sideways', `page is ${document.documentElement.scrollWidth} px wide`);

	// Every line of text that can be seen.
	const lines = [];
	const sizes = {};
	const spaces = {};
	const corners = {};
	const greys = {};
	const count = (set, key) => (set[key] = (set[key] ?? 0) + 1);
	const walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
	for (let n; (n = walk.nextNode()); ) {
		if (!n.data.trim()) continue;
		const el = n.parentElement;
		const style = getComputedStyle(el);
		if (style.visibility === 'hidden' || /SCRIPT|STYLE/.test(el.tagName)) continue;
		const range = document.createRange();
		range.selectNodeContents(n);
		let cut = false;
		let told = false;
		for (const r of range.getClientRects()) {
			if (r.width < 3 || r.height < 5 || r.bottom < 0 || r.top > H || r.right < 0 || r.left > W) continue;
			let [x0, y0, x1, y1] = [r.left, r.top, r.right, r.bottom];
			let scrolls = false;
			let dots = false;
			for (let a = el; a && a !== document.body; a = a.parentElement) {
				const s = getComputedStyle(a);
				if (s.overflowX === 'visible' && s.overflowY === 'visible') continue;
				if (s.textOverflow === 'ellipsis' || s.webkitLineClamp !== 'none') dots = true;
				const b = a.getBoundingClientRect();
				if (/auto|scroll/.test(s.overflowX + s.overflowY)) scrolls = true;
				if (!scrolls && !cut) {
					const high = (Math.min(y1, b.bottom) - Math.max(y0, b.top)) / r.height;
					const wide = !dots && (r.right > b.right + 3 || r.left < b.left - 3);
					if ((high > 0.2 && high < 0.8) || (high >= 0.8 && wide)) {
						cut = true;
					}
				}
				x0 = Math.max(x0, b.left);
				y0 = Math.max(y0, b.top);
				x1 = Math.min(x1, b.right);
				y1 = Math.min(y1, b.bottom);
			}
			if (x1 - x0 < 3 || y1 - y0 < 2) continue;
			const at = top((x0 + x1) / 2, (y0 + y1) / 2);
			if (!at || !(at.contains(el) || el.contains(at))) continue;
			if (cut && !told) {
				say('clipped', n.data);
				told = true;
			}
			if (y1 - y0 < r.height * 0.8) continue;
			lines.push({
				el,
				text: n.data.trim().slice(0, 50),
				x: x0,
				y: Math.max(0, y0),
				w: x1 - x0,
				h: Math.min(H, y1) - Math.max(0, y0),
				color: style.color,
				opacity: opacityOf(el),
				size: parseFloat(style.fontSize),
				bold: +style.fontWeight >= 700,
				off: !!el.closest(':disabled, [aria-disabled=true]')
			});
			count(sizes, style.fontSize);
		}
	}
	for (let i = 0; i < lines.length; i++) {
		for (let j = i + 1; j < lines.length; j++) {
			const [a, b] = [lines[i], lines[j]];
			if (a.el === b.el || a.el.contains(b.el) || b.el.contains(a.el)) continue;
			const across = Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x);
			const down = Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y);
			if (across > 4 && down > Math.min(a.h, b.h) * 0.45) say('overlap', `${a.text} / ${b.text}`);
		}
	}

	// Controls: big enough, named, and how many there are.
	const coarse = matchMedia('(pointer: coarse)').matches;
	let controls = 0;
	const icons = [];
	for (const el of document.querySelectorAll('button, a[href], input, select, textarea, [role=button], [role=tab], [role=slider], [role=menuitem], [role=checkbox], [role=switch]')) {
		const b = el.getBoundingClientRect();
		const [x, y] = [b.x + b.width / 2, b.y + b.height / 2];
		if (b.width < 2 || b.height < 2 || x < 0 || y < 0 || x >= W || y >= H || getComputedStyle(el).visibility === 'hidden' || !on(el, x, y)) continue;
		controls++;
		const label = (el.getAttribute('aria-labelledby') ?? '').split(' ').map((id) => document.getElementById(id)?.textContent ?? '').join(' ');
		const name = el.getAttribute('aria-label') || label.trim() || el.textContent.trim() || el.labels?.[0]?.textContent.trim() || el.title || el.placeholder || el.querySelector('img[alt]')?.alt;
		if (!name) say('unnamed', el.outerHTML.slice(0, 70));
		if (coarse && !el.disabled) {
			// A finger's width (48 px) around the middle belongs to it, or to the label around it.
			const reach = (dx, dy) => x + dx < 0 || x + dx >= W || y + dy < 0 || y + dy >= H || on(el, x + dx, y + dy);
			const wide = b.width >= 47.5 || (reach(-23, 0) && reach(23, 0));
			const high = b.height >= 47.5 || (reach(0, -23) && reach(0, 23));
			if (!wide || !high) say('small', `${name} ${Math.round(b.width)}×${Math.round(b.height)}`);
		}
		const svg = el.querySelector('svg');
		if (svg && !el.textContent.trim()) {
			const s = svg.getBoundingClientRect();
			if (s.width) icons.push({ text: `icon: ${name}`, x: s.x, y: s.y, w: s.width, h: s.height, color: getComputedStyle(svg).color, opacity: opacityOf(svg), icon: true, off: !!el.disabled });
		}
	}

	// How many different sizes of everything.
	const grey = (c) => {
		const m = /rgba?\((\d+), (\d+), (\d+)(?:, ([\d.]+))?\)/.exec(c);
		if (!m || +m[4] === 0) return;
		const [r, g, b] = [+m[1], +m[2], +m[3]];
		if (Math.max(r, g, b) - Math.min(r, g, b) <= 12) count(greys, c);
	};
	for (const el of document.body.querySelectorAll('*')) {
		const b = el.getBoundingClientRect();
		if (b.width < 2 || b.height < 2 || b.bottom < 0 || b.top > H || b.right < 0 || b.left > W || el.closest('svg')) continue;
		const s = getComputedStyle(el);
		if (s.visibility === 'hidden') continue;
		for (const k of ['paddingTop', 'paddingRight', 'paddingBottom', 'paddingLeft', 'rowGap', 'columnGap']) {
			if (parseFloat(s[k]) > 0) count(spaces, `${Math.round(parseFloat(s[k]) * 2) / 2}px`);
		}
		const corner = s.borderTopLeftRadius;
		if (corner !== '0px') count(corners, /%/.test(corner) || parseFloat(corner) >= Math.min(b.width, b.height) / 2 - 1 ? 'round' : corner);
		if ([...el.childNodes].some((n) => n.nodeType === 3 && n.data.trim())) grey(s.color);
		grey(s.backgroundColor);
	}
	return { problems, controls, sizes, spaces, corners, greys, marks: [...lines.map(({ el, ...line }) => line), ...icons] };
}

/** Runs in the page: how long things on it take to move or change colour. */
export function durations() {
	const times = {};
	for (const el of document.body.querySelectorAll('*')) {
		const s = getComputedStyle(el);
		for (const t of [...(s.transitionProperty !== 'none' ? s.transitionDuration.split(', ') : []), ...(s.animationName !== 'none' ? [s.animationDuration] : [])]) {
			if (parseFloat(t) > 0) times[t] = (times[t] ?? 0) + 1;
		}
	}
	return times;
}

/** In an empty page: the contrast of every mark against the picture without them. */
async function contrasts({ png, marks }) {
	const img = new Image();
	img.src = `data:image/png;base64,${png}`;
	await img.decode();
	const g = new OffscreenCanvas(img.width, img.height).getContext('2d', { willReadFrequently: true });
	g.drawImage(img, 0, 0);
	const part = (v) => ((v /= 255) <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
	const light = (r, gr, b) => 0.2126 * part(r) + 0.7152 * part(gr) + 0.0722 * part(b);
	const probe = new OffscreenCanvas(1, 1).getContext('2d', { willReadFrequently: true });
	const low = [];
	for (const m of marks) {
		if (m.off || m.w < 1 || m.h < 1) continue;
		probe.clearRect(0, 0, 1, 1);
		probe.fillStyle = m.color;
		probe.fillRect(0, 0, 1, 1);
		const [r, gr, b, a] = probe.getImageData(0, 0, 1, 1).data;
		const alpha = (a / 255) * m.opacity;
		if (alpha < 0.05) continue;
		const d = g.getImageData(Math.max(0, Math.round(m.x)), Math.max(0, Math.round(m.y)), Math.max(1, Math.round(m.w)), Math.max(1, Math.round(m.h))).data;
		const all = [];
		for (let i = 0; i < d.length; i += 4 * 7) {
			const back = light(d[i], d[i + 1], d[i + 2]);
			const front = light(r * alpha + d[i] * (1 - alpha), gr * alpha + d[i + 1] * (1 - alpha), b * alpha + d[i + 2] * (1 - alpha));
			all.push((Math.max(back, front) + 0.05) / (Math.min(back, front) + 0.05));
		}
		all.sort((x, y) => x - y);
		// The worst tenth left out: a few pixels of a picture's edge don't make a word unreadable.
		const ratio = all[Math.floor(all.length * 0.1)];
		const need = m.icon || m.size >= 24 || (m.bold && m.size >= 18.6) ? 3 : 4.5;
		if (ratio < need - 0.05) low.push(['contrast', `${m.text} ${ratio.toFixed(1)}`]);
	}
	return low;
}

/** Everything wrong on the screen [h] shows, and its numbers. [empty]: a page of the bench's own. */
export async function check(h, empty) {
	const { marks, ...seen } = await h.page.evaluate(look);
	const hide = await h.page.addStyleTag({
		content: '*, *::placeholder { color: transparent !important; caret-color: transparent !important; text-shadow: none !important; transition: none !important } button svg, a svg, [role=tab] svg { visibility: hidden !important }'
	});
	const png = (await h.page.screenshot()).toString('base64');
	await hide.evaluate((n) => n.remove());
	seen.problems.push(...(await empty.evaluate(contrasts, { png, marks })));
	for (const e of h.errors) seen.problems.push(['console', e.slice(0, 90)]);
	const moving = await h.page.evaluate(
		() => document.getAnimations().filter((a) => a.playState === 'running' && a.effect.getKeyframes().some((k) => k.transform || k.translate || k.scale || k.height || k.top)).length
	);
	if (moving) seen.problems.push(['motion', `${moving} moving with reduced motion`]);
	return seen;
}

/** Tabs through the first [n] controls: each must show it has the focus. */
export async function focus(h, n = 15) {
	const problems = [];
	for (let i = 0; i < n; i++) {
		await h.page.keyboard.press('Tab');
		const bad = await h.page.evaluate(() => {
			const el = document.activeElement;
			if (!el || el === document.body) return null;
			for (let a = el, i = 0; a && i < 3; a = a.parentElement, i++) {
				const s = getComputedStyle(a);
				if ((s.outlineStyle !== 'none' && parseFloat(s.outlineWidth) > 0) || /0px 0px 0px [1-9]/.test(s.boxShadow)) return null;
			}
			return el.getAttribute('aria-label') || el.textContent.trim().slice(0, 40) || el.tagName;
		});
		if (bad) problems.push(['focus', bad]);
	}
	return problems;
}
