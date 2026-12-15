package au.com.mason.expensemanager.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
 */
public final class VideoPlaybacks {

	/** Bumped so silent/video-only `_playback.mp4` caches are not reused. */
	public static final String PLAYBACK_SUFFIX = "_playback_a.mp4";
	public static final String PLAYBACK_CONTENT_TYPE = "video/mp4";

	private static final Logger LOGGER = LogManager.getLogger(VideoPlaybacks.class);
	private static final long FFMPEG_TIMEOUT_SECONDS = 600;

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
		try {
			Process process = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
			boolean finished = process.waitFor(5, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				return false;
			}
			return process.exitValue() == 0;
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * Encodes {@code input} to an H.264/AAC MP4 at {@code output} for browser
	 * playback. Prefers keeping audio; falls back to video-only if audio encode
	 * fails. Stream-copy is not used — HEVC still fails in Chromium.
	 */
	public static boolean encodeBrowserMp4(Path input, Path output) throws IOException, InterruptedException {
		if (input == null || output == null || !Files.isRegularFile(input)) {
			return false;
		}
		Files.createDirectories(output.getParent() != null ? output.getParent() : Path.of("."));
		if (runFfmpeg(input, output, true)) {
			return true;
		}
		LOGGER.info("ffmpeg encode with audio failed for {}; retrying video-only", input.getFileName());
		return runFfmpeg(input, output, false);
	}

	private static boolean runFfmpeg(Path input, Path output, boolean withAudio)
		throws IOException, InterruptedException {
		Files.deleteIfExists(output);
		List<String> command = new ArrayList<>();
		command.add("ffmpeg");
		command.add("-y");
		command.add("-i");
		command.add(input.toAbsolutePath().toString());
		// Default stream selection (best video + best audio) — avoid optional
		// `-map 0:a:0?` which produced silent MP4s on Alpine ffmpeg.
		command.add("-c:v");
		command.add("libx264");
		command.add("-preset");
		command.add("veryfast");
		command.add("-crf");
		command.add("23");
		command.add("-pix_fmt");
		command.add("yuv420p");
		if (withAudio) {
			command.add("-c:a");
			command.add("aac");
			command.add("-b:a");
			command.add("192k");
		} else {
			command.add("-an");
		}
		command.add("-movflags");
		command.add("+faststart");
		command.add(output.toAbsolutePath().toString());

		ProcessBuilder builder = new ProcessBuilder(command);
		builder.redirectErrorStream(true);
		Process process = builder.start();
		ByteArrayOutputStream log = new ByteArrayOutputStream();
		process.getInputStream().transferTo(log);
		boolean finished = process.waitFor(FFMPEG_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		if (!finished) {
			process.destroyForcibly();
			LOGGER.warn("ffmpeg timed out encoding {} (audio={})", input.getFileName(), withAudio);
			Files.deleteIfExists(output);
			return false;
		}
		if (process.exitValue() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0) {
			String detail = log.toString(java.nio.charset.StandardCharsets.UTF_8);
			if (detail.length() > 800) {
				detail = detail.substring(detail.length() - 800);
			}
			LOGGER.warn("ffmpeg failed encoding {} (audio={}, exit={}): {}", input.getFileName(), withAudio,
				process.exitValue(), detail);
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}
}
