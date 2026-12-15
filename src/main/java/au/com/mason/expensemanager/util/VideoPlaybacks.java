package au.com.mason.expensemanager.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Browser-friendly video playback helpers. Chromium will not play many iPhone
 * {@code .mov} files (HEVC / {@code video/quicktime}). Convert to H.264/AAC MP4
 * for reliable HTML5 playback with audio.
 * <p>
 * iPhone spatial recordings often include an undecodable APAC audio track
 * beside usable AAC. Default ffmpeg mapping can pick APAC, fail, and (with a
 * naive fallback) produce a silent video-only MP4 — so we probe and map AAC
 * explicitly.
 */
public final class VideoPlaybacks {

	/** Bumped whenever playback encode semantics change (invalidate bad caches). */
	public static final String PLAYBACK_SUFFIX = "_playback_c.mp4";
	public static final String PLAYBACK_CONTENT_TYPE = "video/mp4";

	/**
	 * Older derivative suffixes that may be silent / wrong; deleted after a good
	 * encode.
	 */
	public static final List<String> LEGACY_PLAYBACK_SUFFIXES = List.of("_playback.mp4", "_playback_a.mp4",
		"_playback_b.mp4");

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
	 * playback. Maps a decodable audio stream (prefer AAC) when present.
	 */
	public static boolean encodeBrowserMp4(Path input, Path output) throws IOException, InterruptedException {
		if (input == null || output == null || !Files.isRegularFile(input)) {
			return false;
		}
		Files.createDirectories(output.getParent() != null ? output.getParent() : Path.of("."));

		OptionalInt audioIndex = findDecodableAudioStreamIndex(input);
		if (audioIndex.isPresent()) {
			if (runFfmpeg(input, output, OptionalInt.of(audioIndex.getAsInt()))) {
				if (outputHasAudio(output)) {
					return true;
				}
				LOGGER.warn("ffmpeg produced MP4 without audio for {} despite source audio index {}",
					input.getFileName(), audioIndex.getAsInt());
				Files.deleteIfExists(output);
			}
			// Retry first audio stream index 0 relative map as a second attempt.
			if (runFfmpeg(input, output, OptionalInt.of(-1))) {
				if (outputHasAudio(output)) {
					return true;
				}
				Files.deleteIfExists(output);
			}
			LOGGER.warn("Could not encode usable audio from {}; refusing silent fallback", input.getFileName());
			return false;
		}

		LOGGER.info("No decodable audio in {}; encoding video-only", input.getFileName());
		return runFfmpeg(input, output, OptionalInt.empty());
	}

	/**
	 * @param audioStreamIndex
	 *            absolute stream index from ffprobe, {@code -1} for {@code 0:a:0},
	 *            empty for video-only ({@code -an})
	 */
	private static boolean runFfmpeg(Path input, Path output, OptionalInt audioStreamIndex)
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
		if (audioStreamIndex.isPresent()) {
			int idx = audioStreamIndex.getAsInt();
			command.add("-map");
			command.add(idx < 0 ? "0:a:0" : "0:" + idx);
			command.add("-c:v");
			command.add("libx264");
			command.add("-preset");
			command.add("veryfast");
			command.add("-crf");
			command.add("23");
			command.add("-pix_fmt");
			command.add("yuv420p");
			command.add("-c:a");
			command.add("aac");
			command.add("-b:a");
			command.add("192k");
			command.add("-ac");
			command.add("2");
			command.add("-ar");
			command.add("44100");
		} else {
			command.add("-c:v");
			command.add("libx264");
			command.add("-preset");
			command.add("veryfast");
			command.add("-crf");
			command.add("23");
			command.add("-pix_fmt");
			command.add("yuv420p");
			command.add("-an");
		}
		command.add("-movflags");
		command.add("+faststart");
		command.add(output.toAbsolutePath().toString());

		CommandResult result = runCommand(command, FFMPEG_TIMEOUT_SECONDS);
		if (!result.finished()) {
			LOGGER.warn("ffmpeg timed out encoding {}", input.getFileName());
			Files.deleteIfExists(output);
			return false;
		}
		if (result.exitCode() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0) {
			LOGGER.warn("ffmpeg failed encoding {} (exit={}): {}", input.getFileName(), result.exitCode(),
				trimTail(result.output(), 800));
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}

	/**
	 * Prefers AAC, then any named/decodable audio codec; skips empty/none/apac.
	 */
	static OptionalInt findDecodableAudioStreamIndex(Path input) throws IOException, InterruptedException {
		CommandResult result = runCommand(
			List.of("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries",
				"stream=index,codec_name,codec_type", "-of", "csv=p=0", input.toAbsolutePath().toString()),
			FFPROBE_TIMEOUT_SECONDS);
		if (!result.finished() || result.exitCode() != 0) {
			LOGGER.warn("ffprobe audio listing failed for {}: {}", input.getFileName(), trimTail(result.output(), 400));
			return OptionalInt.empty();
		}

		return pickDecodableAudioIndex(result.output());
	}

	/** Package-visible for unit tests — prefers AAC, skips APAC/none. */
	static OptionalInt pickDecodableAudioIndex(String ffprobeCsv) {
		OptionalInt aac = OptionalInt.empty();
		OptionalInt other = OptionalInt.empty();
		if (ffprobeCsv == null || ffprobeCsv.isBlank()) {
			return OptionalInt.empty();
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
			if (codec.isEmpty() || "none".equals(codec) || "apac".equals(codec)) {
				continue;
			}
			if ("aac".equals(codec)) {
				if (aac.isEmpty()) {
					aac = OptionalInt.of(index);
				}
			} else if (other.isEmpty()) {
				other = OptionalInt.of(index);
			}
		}
		if (aac.isPresent()) {
			return aac;
		}
		return other;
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

	private static boolean outputHasAudio(Path output) throws IOException, InterruptedException {
		return fileHasAudio(output);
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
}
