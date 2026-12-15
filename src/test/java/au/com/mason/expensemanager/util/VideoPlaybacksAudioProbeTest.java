package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalInt;

import org.junit.jupiter.api.Test;

class VideoPlaybacksAudioProbeTest {

	@Test
	void playbackKey_usesCurrentSuffix() {
		assertTrue(VideoPlaybacks.playbackKey("expenseManager/photos/abc").endsWith("_playback_b.mp4"));
	}

	@Test
	void prefersAacOverApacWhenParsingProbeCsv() {
		String csv = """
			1,aac,audio
			2,apac,audio
			""";
		OptionalInt chosen = VideoPlaybacks.pickDecodableAudioIndex(csv);
		assertEquals(1, chosen.getAsInt());
	}

	@Test
	void skipsEmptyAndNoneCodecs() {
		String csv = """
			1,,audio
			2,none,audio
			3,aac,audio
			""";
		OptionalInt chosen = VideoPlaybacks.pickDecodableAudioIndex(csv);
		assertEquals(3, chosen.getAsInt());
	}
}
