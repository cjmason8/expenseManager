package au.com.mason.expensemanager.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Browser-friendly video playback helpers. Chromium will not play many
 * {@code .mov} files (HEVC / {@code video/quicktime} / MJPEG). Convert to H.264
 * MP4 for reliable HTML5 playback. Audio is included when present
 * ({@code 0:a:0?}); silent sources encode as video-only.
 */
public final class VideoPlaybacks {

	public static final String PLAYBACK_SUFFIX = "_playback.mp4";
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

	public static boolean isVideoFileName(String fileName) {
		if (fileName == null) {
			return false;
		}
		String lower = fileName.toLowerCase(Locale.ROOT);
		return lower.endsWith(".mov") || lower.endsWith(".mp4");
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
	 * Grabs a single JPEG frame from {@code input} for grid thumbnails. Tries ~1s
	 * in, then the start, so short clips still get a frame.
	 */
	public static boolean extractJpegThumbnail(Path input, Path output, int maxEdgePx)
		throws IOException, InterruptedException {
		if (input == null || output == null || !Files.isRegularFile(input) || maxEdgePx <= 0) {
			return false;
		}
		if (extractJpegThumbnailAt(input, output, maxEdgePx, "1")) {
			return true;
		}
		return extractJpegThumbnailAt(input, output, maxEdgePx, "0");
	}

	private static boolean extractJpegThumbnailAt(Path input, Path output, int maxEdgePx, String seekSeconds)
		throws IOException, InterruptedException {
		Files.createDirectories(output.getParent() != null ? output.getParent() : Path.of("."));
		Files.deleteIfExists(output);
		ProcessBuilder builder = new ProcessBuilder("ffmpeg", "-y", "-ss", seekSeconds, "-i",
			input.toAbsolutePath().toString(), "-frames:v", "1", "-vf", "scale=" + maxEdgePx + ":-2", "-q:v", "3",
			output.toAbsolutePath().toString());
		builder.redirectErrorStream(true);
		Process process = builder.start();
		process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
		boolean finished = process.waitFor(60, TimeUnit.SECONDS);
		if (!finished) {
			process.destroyForcibly();
			LOGGER.warn("ffmpeg timed out extracting thumbnail from {}", input.getFileName());
			Files.deleteIfExists(output);
			return false;
		}
		if (process.exitValue() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0) {
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}

	/**
	 * Encodes {@code input} to an H.264 MP4 at {@code output} for browser playback.
	 * Stream-copy is intentionally not used — HEVC-in-MP4 still fails in Chromium.
	 */
	public static boolean encodeBrowserMp4(Path input, Path output) throws IOException, InterruptedException {
		if (input == null || output == null || !Files.isRegularFile(input)) {
			return false;
		}
		Files.createDirectories(output.getParent() != null ? output.getParent() : Path.of("."));
		Files.deleteIfExists(output);

		ProcessBuilder builder = new ProcessBuilder("ffmpeg", "-y", "-i", input.toAbsolutePath().toString(), "-map",
			"0:v:0", "-map", "0:a:0?", "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p",
			"-c:a", "aac", "-ac", "2", "-movflags", "+faststart", output.toAbsolutePath().toString());
		builder.redirectErrorStream(true);
		Process process = builder.start();
		process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
		boolean finished = process.waitFor(FFMPEG_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		if (!finished) {
			process.destroyForcibly();
			LOGGER.warn("ffmpeg timed out encoding {}", input.getFileName());
			Files.deleteIfExists(output);
			return false;
		}
		if (process.exitValue() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0) {
			LOGGER.warn("ffmpeg failed encoding {} (exit={})", input.getFileName(), process.exitValue());
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}
}
