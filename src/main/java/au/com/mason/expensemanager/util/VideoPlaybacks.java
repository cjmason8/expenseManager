package au.com.mason.expensemanager.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Browser-friendly video playback helpers. Chromium generally will not play
 * {@code video/quicktime} (.mov); remuxing to MP4 (or labelling H.264 MOV as
 * {@code video/mp4}) fixes most cases.
 */
public final class VideoPlaybacks {

	public static final String PLAYBACK_SUFFIX = "_playback.mp4";
	public static final String PLAYBACK_CONTENT_TYPE = "video/mp4";

	private static final Logger LOGGER = LogManager.getLogger(VideoPlaybacks.class);
	private static final long FFMPEG_TIMEOUT_SECONDS = 120;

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
	 * Remuxes {@code input} into an MP4 at {@code output} (stream copy first, then
	 * H.264/AAC re-encode if copy fails). Returns true on success.
	 */
	public static boolean remuxToMp4(Path input, Path output) throws IOException, InterruptedException {
		if (input == null || output == null || !Files.isRegularFile(input)) {
			return false;
		}
		Files.createDirectories(output.getParent() != null ? output.getParent() : Path.of("."));
		if (runFfmpeg(input, output, true)) {
			return true;
		}
		LOGGER.info("ffmpeg stream-copy remux failed for {}; trying re-encode", input.getFileName());
		return runFfmpeg(input, output, false);
	}

	private static boolean runFfmpeg(Path input, Path output, boolean copyStreams)
		throws IOException, InterruptedException {
		Files.deleteIfExists(output);
		ProcessBuilder builder;
		if (copyStreams) {
			builder = new ProcessBuilder("ffmpeg", "-y", "-i", input.toAbsolutePath().toString(), "-c", "copy",
				"-movflags", "+faststart", output.toAbsolutePath().toString());
		} else {
			builder = new ProcessBuilder("ffmpeg", "-y", "-i", input.toAbsolutePath().toString(), "-c:v", "libx264",
				"-pix_fmt", "yuv420p", "-c:a", "aac", "-movflags", "+faststart", output.toAbsolutePath().toString());
		}
		builder.redirectErrorStream(true);
		Process process = builder.start();
		// Drain stdout so the process cannot block on a full pipe.
		process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
		boolean finished = process.waitFor(FFMPEG_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		if (!finished) {
			process.destroyForcibly();
			LOGGER.warn("ffmpeg timed out remuxing {}", input.getFileName());
			Files.deleteIfExists(output);
			return false;
		}
		if (process.exitValue() != 0 || !Files.isRegularFile(output) || Files.size(output) == 0) {
			Files.deleteIfExists(output);
			return false;
		}
		return true;
	}
}
