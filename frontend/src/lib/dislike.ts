// Dislike: what holding thumbs up (in the player, the player bar or the ⋮ menu) and holding the
// ⋮ menu's Dislike offer. The same everywhere.
import type { Song } from './protocol.gen';
import type { RoomConnection } from './room.svelte';
import { likes } from './likes.svelte';
import { blockArtist, blockSong, isBlockedArtist, isBlockedSong } from './radio.svelte';
import { quoted, type Toast } from './songActions';
import type { IconName } from './components/Icon.svelte';

export interface DislikeChoice {
	id: 'dislike' | 'artist' | 'never';
	icon: IconName;
	label: string;
	run: () => Promise<void>;
}

/**
 * Thumbs down for [song] (or takes it back). Like YouTube Music, a disliked song that's playing
 * ([playing]) is skipped in a solo room, if you may (not in a party: it's everyone's music).
 */
export async function toggleDislike(room: RoomConnection, song: Song, playing: boolean, onToast: Toast): Promise<void> {
	const rating = likes.rating(song.id);
	if (rating === null) return;
	const disliking = rating !== 'dislike';
	const solo = room.state?.room.visibility === 'private';
	if ((await likes.rate(song.id, disliking ? 'dislike' : 'none', onToast)) && disliking && playing && solo && room.can('skip')) {
		await room.run({ kind: 'Skip', play: false });
	}
}

/** Dislike (or take it back), and dislike while leaving the artist or the song out of radios (or allow them again). */
export function dislikeChoices(room: RoomConnection, song: Song, playing: boolean, onToast: Toast): DislikeChoice[] {
	const disliked = likes.rating(song.id) === 'dislike';
	const dislike = async () => {
		if (!disliked) await toggleDislike(room, song, playing, onToast);
	};
	const artist = song.artists[0]?.name;
	return [
		{ id: 'dislike', icon: disliked ? 'disliked' : 'dislike', label: disliked ? 'Remove dislike' : 'Dislike', run: () => toggleDislike(room, song, playing, onToast) },
		...(artist
			? [
					isBlockedArtist(artist)
						? { id: 'artist' as const, icon: 'radio' as IconName, label: `Play ${artist} in radios again`, run: async () => (blockArtist(artist, false), onToast(`${artist} can be in radios again`)) }
						: { id: 'artist' as const, icon: 'dislike' as IconName, label: `Dislike, and don't play ${artist} in radios`, run: async () => (blockArtist(artist), onToast(`Radios leave out ${artist}`), await dislike()) }
				]
			: []),
		isBlockedSong(song.id)
			? { id: 'never', icon: 'radio', label: 'Allow this song in radios again', run: async () => (blockSong(song.id, false), onToast(`${quoted(song)} can be in radios again`)) }
			: { id: 'never', icon: 'dislike', label: 'Dislike, and never put it in radios', run: async () => (blockSong(song.id), onToast(`Radios leave out ${quoted(song)}`), await dislike()) }
	];
}
