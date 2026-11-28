import { describe, expect, it } from 'vitest';
import { copied } from './offline';

describe('settings that come along to the computer’s own page', () => {
	it('copies your settings, not logins, rooms or a server’s pages', () => {
		for (const key of ['ytmp.preferences', 'ytmp.deviceSettings', 'ytmp.name', 'ytmp.equalizer', 'ytmp.volume', 'ytmp.listening']) expect(copied(key)).toBe(true);
		for (const key of ['ytmp.session', 'ytmp.identity', 'ytmp.lastRoom', 'ytmp.last.:home', 'ytmp.owner.ABCD', 'ytmp.guest.VAKJ', 'ytmp.resumeAfterAppUpdate', 'other'])
			expect(copied(key)).toBe(false);
	});
});
