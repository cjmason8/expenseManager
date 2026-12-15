package au.com.mason.expensemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalInt;

import org.junit.jupiter.api.Test;

class VideoPlaybacksAudioProbeTest {

	@Test
	void playbackKey_usesCurrentSuffix() {
		assertTrue(VideoPlaybacks.playbackKey("expenseManager/photos/abc").endsWith("_playback_d.mp4"));
	}

	@Test
	void prefersAacOverApacWhenParsingProbeCsv() {
		String csv = """
			1,aac,mp4a,audio
			2,apac,apac,audio
			""";
		OptionalInt chosen = VideoPlaybacks.pickDecodableAudioIndex(csv);
		assertEquals(1, chosen.getAsInt());
	}

	@Test
	void skipsEmptyAndNoneCodecs() {
		String csv = """
			1,,unknown,audio
			2,none,none,audio
			3,aac,mp4a,audio
			""";
		OptionalInt chosen = VideoPlaybacks.pickDecodableAudioIndex(csv);
		assertEquals(3, chosen.getAsInt());
	}

	@Test
	void acceptsMp4aTagAsAacFamily() {
		String csv = "2,,mp4a,audio\n";
		OptionalInt chosen = VideoPlaybacks.pickDecodableAudioIndex(csv);
		assertEquals(2, chosen.getAsInt());
	}
}
