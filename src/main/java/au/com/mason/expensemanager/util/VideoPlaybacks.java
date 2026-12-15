package au.com.mason.expensemanager.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Browser-friendly video playback helpers. Chromium will not play many iPhone
 * {@code .mov} files (HEVC / {@code video/quicktime}). Convert to H.264/AAC MP4
 * for reliable HTML5 playback with audio.
 * <p>
 * iPhone spatial recordings often include an undecodable APAC track beside AAC.
 * We try {@code 0:a:0}, {@code 0:a:1}, … explicitly (AAC is usually first)
 * rather than trusting default stream selection or a single probe parse.
 */
public final class VideoPlaybacks {

	/** Bumped whenever playback encode semantics change (invalidate bad caches). */
	public static final String PLAYBACK_SUFFIX = "_playback_d.mp4";
	public static final String PLAYBACK_CONTENT_TYPE = "video/mp4";

	public static final List<String> LEGACY_PLAYBACK_SUFFIXES = List.of("_playback.mp4", "_playback_a.mp4",
		"_playback_b.mp4", "_playback_c.mp4");

	private static final Logger LOGGER = LogManager.getLogger(VideoPlaybacks.class);
	private static final long FFMPEG_TIMEOUT_SECONDS = 600;
	private static final long FFPROBE_TIMEOUT_SECONDS = 30;

	private VideoPlaybacks() {
	}

	public static boolean isMovFileName(String fileName) {
		if (fileName == null) {
			return false;
		}
		return fileName.toLowerCase(Locale.ROOT).endsWith(".mov");
	}

	public static String playbackKey(String originalObjectKey) {
		String key = S3Keys.normalize(originalObjectKey);
		int slash = key.lastIndexOf('/');
		if (slash < 0) {
			return key + PLAYBACK_SUFFIX;
		}
		return key.substring(0, slash + 1) + key.substring(slash + 1) + PLAYBACK_SUFFIX;
	}

	public static boolean isFfmpegAvailable() {
		return commandSucceeds(List.of("ffmpeg", "-version"), 5);
	}

	/**
	 * Encodes {@code input} to an H.264/AAC MP4 at {@code output} for browser
	 * playback.
	 */
	public static boolean encodeBrowserMp4(Path input, Path output) throws IOException, InterruptedException {
		if (input == null || output == null || !Files.isRegularFile(input)) {
			return false;
		}
		Files.createDirectories(output.getParent() != null ? output.getParent() : Path.of("."));

		String probeCsv = probeAudioCsv(input);
		int audioCount = countAudioLines(probeCsv);
		LOGGER.info("Audio probe for {}: count={} raw=[{}]", input.getFileName(), audioCount,
			probeCsv == null ? "" : probeCsv.replace('\n', ';').trim());

		// iPhone: AAC is usually 0:a:0; APAC (undecodable) is often 0:a:1.
		int relativeTries = Math.max(audioCount, 3);
		for (int i = 0; i < relativeTries; i++) {
			if (encodeAndVerifyAudio(input, output, AudioMap.relative(i))) {
				LOGGER.info("Encoded {} with audio map 0:a:{}", input.getFileName(), i);
				return true;
			}
		}

		for (int absoluteIndex : listPreferredAbsoluteIndices(probeCsv)) {
			if (encodeAndVerifyAudio(input, output, AudioMap.absolute(absoluteIndex))) {
				LOGGER.info("Encoded {} with absolute audio map 0:{}", input.getFileName(), absoluteIndex);
				return true;
			}
		}

		if (audioCount > 0) {
			LOGGER.warn(
				"Source {} has {} audio stream(s) but none could be encoded (Apple APAC-only is a common cause)",
				input.getFileName(), audioCount);
			return false;
		}

		LOGGER.info("No audio streams in {}; encoding video-only", input.getFileName());
		return runFfmpeg(input, output, AudioMap.none()) && Files.isRegularFile(output);
	}

	private static boolean encodeAndVerifyAudio(Path input, Path output, AudioMap map)
		throws IOException, InterruptedException {
		if (!runFfmpeg(input, output, map)) {
			return false;
		}
		if (!fileHasAudio(output)) {
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}

	private static boolean runFfmpeg(Path input, Path output, AudioMap audioMap)
		throws IOException, InterruptedException {
		Files.deleteIfExists(output);
		List<String> command = new ArrayList<>();
		command.add("ffmpeg");
		command.add("-hide_banner");
		command.add("-y");
		command.add("-i");
		command.add(input.toAbsolutePath().toString());
		command.add("-map");
		command.add("0:v:0");
		if (audioMap.mode() == AudioMap.Mode.NONE) {
			command.add("-an");
		} else {
			command.add("-map");
			command.add(audioMap.ffmpegMap());
			command.add("-c:a");
			command.add("aac");
			command.add("-b:a");
			command.add("192k");
			command.add("-ac");
			command.add("2");
			command.add("-ar");
			command.add("44100");
		}
		command.add("-c:v");
		command.add("libx264");
		command.add("-preset");
		command.add("veryfast");
		command.add("-crf");
		command.add("23");
		command.add("-pix_fmt");
		command.add("yuv420p");
		command.add("-movflags");
		command.add("+faststart");
		command.add(output.toAbsolutePath().toString());

		CommandResult result = runCommand(command, FFMPEG_TIMEOUT_SECONDS);
		if (!result.finished()) {
			LOGGER.warn("ffmpeg timed out encoding {} map={}", input.getFileName(), audioMap.ffmpegMap());
			Files.deleteIfExists(output);
			return false;
		}
		if (result.exitCode() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0) {
			LOGGER.info("ffmpeg encode attempt failed for {} map={} exit={}: {}", input.getFileName(),
				audioMap.ffmpegMap(), result.exitCode(), trimTail(result.output(), 500));
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}

	private static String probeAudioCsv(Path input) throws IOException, InterruptedException {
		CommandResult result = runCommand(List.of("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries",
			"stream=index,codec_name,codec_tag_string,codec_type", "-of", "csv=p=0", input.toAbsolutePath().toString()),
			FFPROBE_TIMEOUT_SECONDS);
		if (!result.finished() || result.exitCode() != 0) {
			LOGGER.warn("ffprobe audio listing failed for {}: {}", input.getFileName(), trimTail(result.output(), 400));
			return "";
		}
		return result.output() == null ? "" : result.output();
	}

	static int countAudioLines(String ffprobeCsv) {
		if (ffprobeCsv == null || ffprobeCsv.isBlank()) {
			return 0;
		}
		int count = 0;
		for (String line : ffprobeCsv.split("\\R")) {
			if (!line.trim().isEmpty()) {
				count++;
			}
		}
		return count;
	}

	/** Absolute stream indices to try, AAC/mp4a first, skipping APAC/none. */
	static List<Integer> listPreferredAbsoluteIndices(String ffprobeCsv) {
		List<Integer> aac = new ArrayList<>();
		List<Integer> other = new ArrayList<>();
		if (ffprobeCsv == null || ffprobeCsv.isBlank()) {
			return List.of();
		}
		for (String line : ffprobeCsv.split("\\R")) {
			String trimmed = line.trim();
			if (trimmed.isEmpty()) {
				continue;
			}
			String[] parts = trimmed.split(",");
			if (parts.length < 2) {
				continue;
			}
			int index;
			try {
				index = Integer.parseInt(parts[0].trim());
			} catch (NumberFormatException e) {
				continue;
			}
			String codec = parts[1].trim().toLowerCase(Locale.ROOT);
			String tag = parts.length > 2 ? parts[2].trim().toLowerCase(Locale.ROOT) : "";
			if (isUndecodableAudio(codec, tag)) {
				continue;
			}
			if (isAacFamily(codec, tag)) {
				aac.add(index);
			} else {
				other.add(index);
			}
		}
		List<Integer> ordered = new ArrayList<>(aac);
		ordered.addAll(other);
		return ordered;
	}

	/** Package-visible for unit tests — prefers AAC, skips APAC/none. */
	static java.util.OptionalInt pickDecodableAudioIndex(String ffprobeCsv) {
		List<Integer> preferred = listPreferredAbsoluteIndices(ffprobeCsv);
		if (preferred.isEmpty()) {
			return java.util.OptionalInt.empty();
		}
		return java.util.OptionalInt.of(preferred.get(0));
	}

	private static boolean isUndecodableAudio(String codec, String tag) {
		if ("apac".equals(codec) || "apac".equals(tag) || "none".equals(codec)) {
			return true;
		}
		// Empty codec_name is fine when the container tag still identifies AAC (mp4a).
		if (codec.isEmpty()) {
			return !isAacFamily(codec, tag);
		}
		return false;
	}

	private static boolean isAacFamily(String codec, String tag) {
		return "aac".equals(codec) || codec.contains("aac") || "mp4a".equals(codec) || "mp4a".equals(tag)
			|| tag.startsWith("mp4a");
	}

	public static boolean fileHasAudio(Path mediaFile) throws IOException, InterruptedException {
		if (mediaFile == null || !Files.isRegularFile(mediaFile)) {
			return false;
		}
		CommandResult result = runCommand(List.of("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries",
			"stream=codec_type", "-of", "csv=p=0", mediaFile.toAbsolutePath().toString()), FFPROBE_TIMEOUT_SECONDS);
		if (!result.finished() || result.exitCode() != 0) {
			return false;
		}
		return result.output().toLowerCase(Locale.ROOT).contains("audio");
	}

	private static boolean commandSucceeds(List<String> command, long timeoutSeconds) {
		try {
			CommandResult result = runCommand(command, timeoutSeconds);
			return result.finished() && result.exitCode() == 0;
		} catch (Exception e) {
			return false;
		}
	}

	private static CommandResult runCommand(List<String> command, long timeoutSeconds)
		throws IOException, InterruptedException {
		ProcessBuilder builder = new ProcessBuilder(command);
		builder.redirectErrorStream(true);
		Process process = builder.start();
		ByteArrayOutputStream log = new ByteArrayOutputStream();
		process.getInputStream().transferTo(log);
		boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
		if (!finished) {
			process.destroyForcibly();
			return new CommandResult(false, -1, log.toString(StandardCharsets.UTF_8));
		}
		return new CommandResult(true, process.exitValue(), log.toString(StandardCharsets.UTF_8));
	}

	private static String trimTail(String text, int max) {
		if (text == null) {
			return "";
		}
		String t = text.trim();
		if (t.length() <= max) {
			return t;
		}
		return t.substring(t.length() - max);
	}

	private record CommandResult(boolean finished, int exitCode, String output) {
	}

	private record AudioMap(Mode mode, int index) {
		enum Mode {
			NONE, RELATIVE, ABSOLUTE
		}

		static AudioMap none() {
			return new AudioMap(Mode.NONE, -1);
		}

		static AudioMap relative(int audioStreamOrdinal) {
			return new AudioMap(Mode.RELATIVE, audioStreamOrdinal);
		}

		static AudioMap absolute(int streamIndex) {
			return new AudioMap(Mode.ABSOLUTE, streamIndex);
		}

		String ffmpegMap() {
			return switch (mode) {
				case NONE -> "none";
				case RELATIVE -> "0:a:" + index;
				case ABSOLUTE -> "0:" + index;
			};
		}
	}
}
