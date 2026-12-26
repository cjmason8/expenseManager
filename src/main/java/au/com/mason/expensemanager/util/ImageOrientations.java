package au.com.mason.expensemanager.util;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Optional;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;

/**
 * Applies EXIF Orientation so stored pixels match how the photo should be
 * displayed (phones often store sideways pixels + an orientation tag).
 */
public final class ImageOrientations {

	public record NormalizedImage(byte[] bytes, String contentType, boolean changed) {
	}

	private static final float UPRIGHT_JPEG_QUALITY = 0.95f;

	private ImageOrientations() {
	}

	public static NormalizedImage normalize(byte[] imageBytes, String preferredContentType) throws IOException {
		if (imageBytes == null || imageBytes.length == 0) {
			return new NormalizedImage(imageBytes, preferredContentType, false);
		}
		int orientation = readOrientation(imageBytes);
		if (orientation <= 1 || orientation > 8) {
			return new NormalizedImage(imageBytes, preferredContentType, false);
		}

		BufferedImage source = readImage(imageBytes);
		if (source == null) {
			return new NormalizedImage(imageBytes, preferredContentType, false);
		}

		BufferedImage upright = applyOrientation(source, orientation);
		byte[] encoded = writeHighQualityJpeg(upright);
		if (encoded == null) {
			return new NormalizedImage(imageBytes, preferredContentType, false);
		}
		return new NormalizedImage(encoded, "image/jpeg", true);
	}

	/**
	 * Clockwise quarter turns for a manual rotate: 1 = 90, 2 = 180, 3 = 270.
	 * Applies any remaining EXIF orientation first so the result matches what is
	 * displayed.
	 */
	public static byte[] rotate(byte[] imageBytes, int clockwiseQuarterTurns) throws IOException {
		BufferedImage source = readImage(imageBytes);
		if (source == null) {
			throw new IOException("Image could not be decoded");
		}
		BufferedImage upright = applyOrientation(source, readOrientation(imageBytes));
		BufferedImage rotated = upright;
		for (int i = 0; i < Math.floorMod(clockwiseQuarterTurns, 4); i++) {
			rotated = applyOrientation(rotated, 6);
		}
		byte[] encoded = writeHighQualityJpeg(rotated);
		if (encoded == null) {
			throw new IOException("Image could not be saved as JPEG");
		}
		return encoded;
	}

	/** The upright copy replaces the original, so avoid ImageIO's 0.75 default. */
	private static byte[] writeHighQualityJpeg(BufferedImage image) throws IOException {
		Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
		if (!writers.hasNext()) {
			return null;
		}
		ImageWriter writer = writers.next();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ImageOutputStream output = ImageIO.createImageOutputStream(out)) {
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(UPRIGHT_JPEG_QUALITY);
			writer.setOutput(output);
			writer.write(null, new IIOImage(image, null, null), param);
		} finally {
			writer.dispose();
		}
		return out.toByteArray();
	}

	/**
	 * Apply EXIF orientation when building thumbnails from originals that still
	 * carry the tag.
	 */
	public static BufferedImage applyOrientation(BufferedImage source, int orientation) {
		if (source == null || orientation <= 1 || orientation > 8) {
			return source;
		}

		int width = source.getWidth();
		int height = source.getHeight();
		BufferedImage target;
		switch (orientation) {
			case 2 -> { // mirror horizontal
				target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(width - 1 - x, y, source.getRGB(x, y));
					}
				}
			}
			case 3 -> { // 180
				target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(width - 1 - x, height - 1 - y, source.getRGB(x, y));
					}
				}
			}
			case 4 -> { // mirror vertical
				target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(x, height - 1 - y, source.getRGB(x, y));
					}
				}
			}
			case 5 -> { // transpose: mirror horizontal + rotate 270 CW
				target = new BufferedImage(height, width, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(y, x, source.getRGB(x, y));
					}
				}
			}
			case 6 -> { // rotate 90 CW
				target = new BufferedImage(height, width, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(height - 1 - y, x, source.getRGB(x, y));
					}
				}
			}
			case 7 -> { // transverse: mirror horizontal + rotate 90 CW
				target = new BufferedImage(height, width, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(height - 1 - y, width - 1 - x, source.getRGB(x, y));
					}
				}
			}
			case 8 -> { // rotate 270 CW
				target = new BufferedImage(height, width, BufferedImage.TYPE_INT_RGB);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						target.setRGB(y, width - 1 - x, source.getRGB(x, y));
					}
				}
			}
			default -> {
				return source;
			}
		}
		return target;
	}

	public static int readOrientation(byte[] imageBytes) {
		try {
			Metadata metadata = ImageMetadataReader.readMetadata(new ByteArrayInputStream(imageBytes));
			ExifIFD0Directory directory = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
			if (directory != null && directory.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) {
				return directory.getInt(ExifIFD0Directory.TAG_ORIENTATION);
			}
		} catch (Exception ignored) {
			return 1;
		}
		return 1;
	}

	static BufferedImage readImage(byte[] imageBytes) throws IOException {
		try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(imageBytes))) {
			if (input == null) {
				return null;
			}
			Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
			if (!readers.hasNext()) {
				return ImageIO.read(new ByteArrayInputStream(imageBytes));
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(input, true, true);
				return reader.read(0);
			} finally {
				reader.dispose();
			}
		}
	}

	public static Optional<Integer> orientationOptional(byte[] imageBytes) {
		int orientation = readOrientation(imageBytes);
		return orientation <= 1 ? Optional.empty() : Optional.of(orientation);
	}
}
