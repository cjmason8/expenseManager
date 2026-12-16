package au.com.mason.expensemanager.util;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

/**
 * Fetches media from a <em>link-shared</em> Google Photos album
 * ({@code photos.app.goo.gl/…} or {@code photos.google.com/share/…?key=…}).
 * Uses the same unofficial {@code batchexecute} RPC the web UI uses — fragile
 * if Google changes it, but the official Library API no longer lists
 * shared-album media for third-party apps.
 */
public final class GooglePhotosShareClient {

	public static final String RPC_ID = "snAcKc";
	public static final String BATCHEXECUTE_URL = "https://photos.google.com/_/PhotosUi/data/batchexecute";

	private static final Logger LOGGER = LogManager.getLogger(GooglePhotosShareClient.class);
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(20);
	private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);
	private static final int MAX_PAGES = 100;
	private static final Pattern CANONICAL_HREF = Pattern.compile("<link\\s+rel=\"canonical\"\\s+href=\"([^\"]+)\"",
		Pattern.CASE_INSENSITIVE);
	private static final Pattern KEY_IN_TEXT = Pattern.compile("key=([^\"&\\s]+)");
	private static final Pattern CONTENT_DISPOSITION_FILENAME = Pattern.compile("filename\\*?=(?:UTF-8''|\"?)([^\";]+)",
		Pattern.CASE_INSENSITIVE);

	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
		.followRedirects(HttpClient.Redirect.NORMAL).build();

	private GooglePhotosShareClient() {
	}

	public record ShareItem(String id, String baseUrl, Integer width, Integer height) {
	}

	public record ShareAlbum(String albumId, String key, String title, List<ShareItem> items) {
	}

	public record DownloadedMedia(String fileName, String contentType, byte[] bytes, boolean video) {
	}

	public record MediaProbe(String fileName, String contentType, boolean video, String downloadUrl) {
	}

	public static ShareAlbum listAlbum(String shareUrl) throws IOException, InterruptedException {
		ResolvedShare resolved = resolveShare(shareUrl);
		List<ShareItem> items = new ArrayList<>();
		String title = null;
		String pageToken = null;
		int page = 0;
		do {
			if (page++ >= MAX_PAGES) {
				LOGGER.warn("Stopped Google Photos pagination after {} pages for album {}", MAX_PAGES,
					resolved.albumId());
				break;
			}
			PageResult pageResult = fetchPage(resolved.albumId(), resolved.key(), pageToken);
			if (title == null && StringUtils.isNotBlank(pageResult.title())) {
				title = pageResult.title().trim();
			}
			items.addAll(pageResult.items());
			pageToken = pageResult.nextPageToken();
		} while (StringUtils.isNotBlank(pageToken));

		Map<String, ShareItem> unique = new LinkedHashMap<>();
		for (ShareItem item : items) {
			if (item != null && StringUtils.isNotBlank(item.id()) && StringUtils.isNotBlank(item.baseUrl())) {
				unique.putIfAbsent(item.id(), item);
			}
		}
		if (unique.isEmpty()) {
			throw new IllegalArgumentException("No photos or videos found in the shared Google Photos album");
		}
		return new ShareAlbum(resolved.albumId(), resolved.key(), title, List.copyOf(unique.values()));
	}

	/**
	 * Resolves download URL, content type, and filename via HEAD (no body) so a job
	 * manifest can be built before the heavy GET.
	 */
	public static MediaProbe probe(ShareItem item) throws IOException, InterruptedException {
		if (item == null || StringUtils.isBlank(item.baseUrl())) {
			throw new IllegalArgumentException("Missing Google Photos media URL");
		}
		String base = stripSizeSuffix(item.baseUrl().trim());
		boolean video = looksLikeVideo(base);
		String downloadUrl = base + (video ? "=dv" : "=d");
		HttpResponse<Void> head = send(HttpRequest.newBuilder(URI.create(downloadUrl)).timeout(CONNECT_TIMEOUT)
			.header("User-Agent", userAgent()).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
			HttpResponse.BodyHandlers.discarding());
		if (head.statusCode() >= 400 && video) {
			video = false;
			downloadUrl = base + "=d";
			head = send(
				HttpRequest.newBuilder(URI.create(downloadUrl)).timeout(CONNECT_TIMEOUT)
					.header("User-Agent", userAgent()).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
				HttpResponse.BodyHandlers.discarding());
		}
		if (head.statusCode() >= 400) {
			throw new IOException(
				"Google Photos media probe failed HTTP " + head.statusCode() + " for item " + item.id());
		}
		String contentType = normalizeContentType(firstHeader(head, "Content-Type"));
		if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("video/")) {
			video = true;
		}
		String fileName = fileNameFromContentDisposition(firstHeader(head, "Content-Disposition"));
		if (StringUtils.isBlank(fileName)) {
			fileName = defaultFileName(item.id(), contentType, video);
		}
		fileName = sanitizeFileName(fileName);
		if (!ImageThumbnails.isAllowedMedia(contentType, fileName)) {
			throw new IllegalArgumentException(
				"Unsupported Google Photos media type " + contentType + " (" + fileName + ")");
		}
		return new MediaProbe(fileName, contentType, video, downloadUrl);
	}

	public static DownloadedMedia download(MediaProbe probe) throws IOException, InterruptedException {
		if (probe == null || StringUtils.isBlank(probe.downloadUrl())) {
			throw new IllegalArgumentException("Missing Google Photos download URL");
		}
		HttpResponse<byte[]> response = send(HttpRequest.newBuilder(URI.create(probe.downloadUrl()))
			.timeout(REQUEST_TIMEOUT).header("User-Agent", userAgent()).GET().build(),
			HttpResponse.BodyHandlers.ofByteArray());
		if (response.statusCode() >= 400) {
			throw new IOException(
				"Google Photos download failed HTTP " + response.statusCode() + " for " + probe.fileName());
		}
		byte[] bytes = response.body();
		if (bytes == null || bytes.length == 0) {
			throw new IOException("Google Photos download returned empty body for " + probe.fileName());
		}
		String contentType = normalizeContentType(firstHeader(response, "Content-Type"));
		if (contentType == null) {
			contentType = probe.contentType();
		}
		boolean video = probe.video()
			|| (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("video/"));
		String fileName = fileNameFromContentDisposition(firstHeader(response, "Content-Disposition"));
		if (StringUtils.isBlank(fileName)) {
			fileName = probe.fileName();
		}
		fileName = sanitizeFileName(fileName);
		if (!ImageThumbnails.isAllowedMedia(contentType, fileName)) {
			throw new IllegalArgumentException(
				"Unsupported Google Photos media type " + contentType + " (" + fileName + ")");
		}
		return new DownloadedMedia(fileName, contentType, bytes, video);
	}

	private static String normalizeContentType(String contentType) {
		if (contentType == null) {
			return null;
		}
		int semi = contentType.indexOf(';');
		return semi >= 0 ? contentType.substring(0, semi).trim() : contentType.trim();
	}

	static ResolvedShare resolveShare(String shareUrl) throws IOException, InterruptedException {
		if (StringUtils.isBlank(shareUrl)) {
			throw new IllegalArgumentException("Google Photos share URL is required");
		}
		URI start;
		try {
			start = URI.create(shareUrl.trim());
		} catch (Exception e) {
			throw new IllegalArgumentException("Invalid Google Photos share URL");
		}
		String host = start.getHost() == null ? "" : start.getHost().toLowerCase(Locale.ROOT);
		if (!host.contains("google.com") && !host.contains("goo.gl")) {
			throw new IllegalArgumentException("URL must be a Google Photos share link");
		}

		try {
			HttpResponse<Void> head = send(
				HttpRequest.newBuilder(start).timeout(CONNECT_TIMEOUT).header("User-Agent", userAgent())
					.method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
				HttpResponse.BodyHandlers.discarding());
			ResolvedShare fromHead = tryParseShareUri(head.uri());
			if (fromHead != null) {
				return fromHead;
			}
		} catch (IOException e) {
			LOGGER.debug("HEAD resolve failed for Google Photos share URL, falling back to GET", e);
		}

		HttpResponse<String> page = send(
			HttpRequest.newBuilder(start).timeout(REQUEST_TIMEOUT).header("User-Agent", userAgent()).GET().build(),
			HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		URI resolved = page.uri();
		ResolvedShare fromUri = tryParseShareUri(resolved);
		if (fromUri != null) {
			return fromUri;
		}
		String body = page.body() == null ? "" : page.body();
		Matcher canonical = CANONICAL_HREF.matcher(body);
		if (canonical.find()) {
			fromUri = tryParseShareUri(URI.create(canonical.group(1)));
			if (fromUri != null) {
				return fromUri;
			}
		}
		Matcher keyMatch = KEY_IN_TEXT.matcher(body);
		String key = keyMatch.find() ? URLDecoder.decode(keyMatch.group(1), StandardCharsets.UTF_8) : null;
		String albumId = albumIdFromPath(resolved.getPath());
		if (StringUtils.isBlank(albumId) || StringUtils.isBlank(key)) {
			throw new IllegalArgumentException(
				"Could not resolve Google Photos album id/key from share URL (is the album shared via link?)");
		}
		return new ResolvedShare(albumId, key);
	}

	static ResolvedShare tryParseShareUri(URI uri) {
		if (uri == null) {
			return null;
		}
		String albumId = albumIdFromPath(uri.getPath());
		String key = queryParam(uri, "key");
		if (StringUtils.isBlank(albumId) || StringUtils.isBlank(key)) {
			return null;
		}
		return new ResolvedShare(albumId, key);
	}

	static String albumIdFromPath(String path) {
		if (StringUtils.isBlank(path)) {
			return null;
		}
		String[] parts = path.split("/");
		for (int i = 0; i < parts.length; i++) {
			if ("share".equalsIgnoreCase(parts[i]) && i + 1 < parts.length && StringUtils.isNotBlank(parts[i + 1])) {
				return parts[i + 1];
			}
		}
		return null;
	}

	private static PageResult fetchPage(String albumId, String key, String pageToken)
		throws IOException, InterruptedException {
		// RPC args: [albumId, pageToken|null, null, key]
		JsonArray args = new JsonArray();
		args.add(albumId);
		if (StringUtils.isBlank(pageToken)) {
			args.add(com.google.gson.JsonNull.INSTANCE);
		} else {
			args.add(pageToken);
		}
		args.add(com.google.gson.JsonNull.INSTANCE);
		args.add(key);

		JsonArray rpcCall = new JsonArray();
		rpcCall.add(RPC_ID);
		rpcCall.add(args.toString());

		JsonArray envelope = new JsonArray();
		JsonArray wrapper = new JsonArray();
		wrapper.add(rpcCall);
		envelope.add(wrapper);

		String form = "f.req=" + URLEncoder.encode(envelope.toString(), StandardCharsets.UTF_8);
		HttpRequest request = HttpRequest.newBuilder(URI.create(BATCHEXECUTE_URL)).timeout(REQUEST_TIMEOUT)
			.header("User-Agent", userAgent()).header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
			.POST(HttpRequest.BodyPublishers.ofString(form)).build();
		HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		if (response.statusCode() >= 400) {
			throw new IOException("Google Photos album listing failed HTTP " + response.statusCode());
		}
		return parseBatchExecute(response.body());
	}

	static PageResult parseBatchExecute(String rawBody) {
		if (StringUtils.isBlank(rawBody)) {
			throw new IllegalArgumentException("Empty Google Photos album response");
		}
		String body = rawBody;
		if (body.startsWith(")]}'")) {
			body = body.substring(4).stripLeading();
		}
		JsonArray outer = JsonParser.parseString(body).getAsJsonArray();
		String payloadJson = null;
		for (JsonElement element : outer) {
			if (!element.isJsonArray()) {
				continue;
			}
			JsonArray row = element.getAsJsonArray();
			if (row.size() > 2 && row.get(1).isJsonPrimitive() && RPC_ID.equals(row.get(1).getAsString())
				&& row.get(2).isJsonPrimitive()) {
				payloadJson = row.get(2).getAsString();
				break;
			}
		}
		if (payloadJson == null) {
			throw new IllegalArgumentException("Could not parse Google Photos album listing");
		}
		JsonArray payload = JsonParser.parseString(payloadJson).getAsJsonArray();
		List<ShareItem> items = new ArrayList<>();
		if (payload.size() > 1 && payload.get(1).isJsonArray()) {
			for (JsonElement entry : payload.get(1).getAsJsonArray()) {
				ShareItem item = parseItem(entry);
				if (item != null) {
					items.add(item);
				}
			}
		}
		String next = null;
		if (payload.size() > 2 && payload.get(2).isJsonPrimitive() && !payload.get(2).isJsonNull()) {
			next = payload.get(2).getAsString();
			if (StringUtils.isBlank(next)) {
				next = null;
			}
		}
		String title = null;
		if (payload.size() > 3 && payload.get(3).isJsonArray()) {
			JsonArray album = payload.get(3).getAsJsonArray();
			if (album.size() > 1 && album.get(1).isJsonPrimitive()) {
				title = album.get(1).getAsString();
			}
		}
		return new PageResult(title, items, next);
	}

	private static ShareItem parseItem(JsonElement entry) {
		if (entry == null || !entry.isJsonArray()) {
			return null;
		}
		JsonArray row = entry.getAsJsonArray();
		if (row.size() < 2 || !row.get(0).isJsonPrimitive() || !row.get(1).isJsonArray()) {
			return null;
		}
		String id = row.get(0).getAsString();
		JsonArray data = row.get(1).getAsJsonArray();
		if (data.isEmpty() || !data.get(0).isJsonPrimitive()) {
			return null;
		}
		String url = data.get(0).getAsString();
		if (StringUtils.isBlank(id) || StringUtils.isBlank(url) || !url.contains("googleusercontent.com")) {
			return null;
		}
		Integer width = data.size() > 1 && data.get(1).isJsonPrimitive() && data.get(1).getAsJsonPrimitive().isNumber()
			? data.get(1).getAsInt()
			: null;
		Integer height = data.size() > 2 && data.get(2).isJsonPrimitive() && data.get(2).getAsJsonPrimitive().isNumber()
			? data.get(2).getAsInt()
			: null;
		return new ShareItem(id, url, width, height);
	}

	private static boolean looksLikeVideo(String baseUrl) throws IOException, InterruptedException {
		HttpRequest head = HttpRequest.newBuilder(URI.create(baseUrl + "=dv")).timeout(CONNECT_TIMEOUT)
			.header("User-Agent", userAgent()).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
		try {
			HttpResponse<Void> response = send(head, HttpResponse.BodyHandlers.discarding());
			if (response.statusCode() >= 400) {
				return false;
			}
			String contentType = firstHeader(response, "Content-Type");
			if (contentType != null) {
				String ct = contentType.toLowerCase(Locale.ROOT);
				if (ct.startsWith("video/")) {
					return true;
				}
				if (ct.startsWith("image/")) {
					return false;
				}
			}
			// Photos return 404 for =dv; a 200 without image content-type is treated as
			// video.
			return response.statusCode() == 200;
		} catch (IOException e) {
			return false;
		}
	}

	private static String stripSizeSuffix(String url) {
		int eq = url.indexOf('=');
		return eq > 0 ? url.substring(0, eq) : url;
	}

	public static String fileNameFromContentDisposition(String header) {
		if (StringUtils.isBlank(header)) {
			return null;
		}
		Matcher matcher = CONTENT_DISPOSITION_FILENAME.matcher(header);
		if (!matcher.find()) {
			return null;
		}
		String raw = matcher.group(1).trim();
		if (raw.endsWith("\"")) {
			raw = raw.substring(0, raw.length() - 1);
		}
		try {
			return URLDecoder.decode(raw, StandardCharsets.UTF_8);
		} catch (Exception e) {
			return raw;
		}
	}

	public static String sanitizeFileName(String fileName) {
		String name = StringUtils.trimToEmpty(fileName);
		name = name.replace('\\', '_').replace('/', '_');
		name = name.replaceAll("[\\x00-\\x1f]", "");
		if (StringUtils.isBlank(name) || ".".equals(name) || "..".equals(name)) {
			return "media.jpg";
		}
		return name;
	}

	public static String sanitizeFolderName(String folderName) {
		String name = StringUtils.trimToEmpty(folderName);
		name = name.replace('\\', ' ').replace('/', ' ').replaceAll("\\s+", " ").trim();
		if (StringUtils.isBlank(name) || name.contains("..")) {
			throw new IllegalArgumentException("Album folder name is required");
		}
		return name;
	}

	private static String defaultFileName(String itemId, String contentType, boolean video) {
		String base = StringUtils.isNotBlank(itemId) ? itemId.replaceAll("[^A-Za-z0-9._-]", "_") : "media";
		if (base.length() > 40) {
			base = base.substring(base.length() - 40);
		}
		String ext = extensionFor(contentType, video);
		return base + "." + ext;
	}

	private static String extensionFor(String contentType, boolean video) {
		if (contentType != null) {
			String ct = contentType.toLowerCase(Locale.ROOT);
			if (ct.contains("png")) {
				return "png";
			}
			if (ct.contains("webp")) {
				return "webp";
			}
			if (ct.contains("quicktime")) {
				return "mov";
			}
			if (ct.contains("mp4") || ct.contains("video/")) {
				return "mp4";
			}
		}
		return video ? "mp4" : "jpg";
	}

	private static String queryParam(URI uri, String name) {
		String query = uri.getRawQuery();
		if (StringUtils.isBlank(query)) {
			return null;
		}
		for (String part : query.split("&")) {
			int eq = part.indexOf('=');
			String key = eq >= 0 ? part.substring(0, eq) : part;
			if (!name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
				continue;
			}
			String value = eq >= 0 ? part.substring(eq + 1) : "";
			return URLDecoder.decode(value, StandardCharsets.UTF_8);
		}
		return null;
	}

	private static String firstHeader(HttpResponse<?> response, String name) {
		return response.headers().firstValue(name).orElse(null);
	}

	private static String userAgent() {
		return "Mozilla/5.0 (compatible; ExpenseManager/1.0; +local)";
	}

	private static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
		throws IOException, InterruptedException {
		return HTTP.send(request, handler);
	}

	record ResolvedShare(String albumId, String key) {
		ResolvedShare {
			Objects.requireNonNull(albumId);
			Objects.requireNonNull(key);
		}
	}

	record PageResult(String title, List<ShareItem> items, String nextPageToken) {
	}
}
