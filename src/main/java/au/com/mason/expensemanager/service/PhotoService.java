package au.com.mason.expensemanager.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import au.com.mason.expensemanager.dao.DocumentDao;
import au.com.mason.expensemanager.domain.Document;
import au.com.mason.expensemanager.dto.DocumentDto;
import au.com.mason.expensemanager.dto.PhotoSearchResultsDto;
import au.com.mason.expensemanager.dto.SearchParamsDto;
import au.com.mason.expensemanager.mapper.DocumentMapper;
import au.com.mason.expensemanager.util.ImageThumbnails;
import au.com.mason.expensemanager.util.PhotoDateMetadata;
import au.com.mason.expensemanager.util.S3Keys;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

@Service
public class PhotoService {

	public static final String PHOTOS_ROOT = "/docs/expenseManager/photos";
	public static final int RECENT_UPLOAD_LIMIT = 10;
	private static final int RECENT_UPLOAD_SCAN_LIMIT = 200;

	private static final Logger LOGGER = LogManager.getLogger(PhotoService.class);

	private final Gson gson = new GsonBuilder().serializeNulls().create();

	private final DocumentDao documentDao;
	private final DocumentService documentService;
	private final DocumentMapper documentMapper;
	private final S3Service s3Service;

	public PhotoService(DocumentDao documentDao, DocumentService documentService, DocumentMapper documentMapper,
		S3Service s3Service) {
		this.documentDao = documentDao;
		this.documentService = documentService;
		this.documentMapper = documentMapper;
		this.s3Service = s3Service;
	}

	public PhotoSearchResultsDto search(SearchParamsDto searchParamsDto) throws Exception {
		ensurePhotosRoot();
		LocalDate searchFrom = PhotoDateMetadata.parseFlexible(searchParamsDto.getStartDateString()).orElse(null);
		LocalDate searchTo = PhotoDateMetadata.parseFlexible(searchParamsDto.getEndDateString()).orElse(null);
		boolean hasDateFilter = searchFrom != null || searchTo != null;
		boolean emptyQuery = StringUtils.isBlank(searchParamsDto.getKeyWords())
			&& StringUtils.isBlank(searchParamsDto.getMetaDataChunk()) && !hasDateFilter;

		if (emptyQuery) {
			return recentUploads();
		}

		List<Document> candidates = documentDao.findUnderFolderPath(PHOTOS_ROOT);
		documentService.hydrateDocuments(candidates);

		List<Document> matched = filterMatches(candidates, searchParamsDto, searchFrom, searchTo);
		List<Document> matchedFolders = matched.stream().filter(Document::isFolder).toList();
		List<String> matchedFolderPaths = matchedFolders.stream().map(PhotoService::folderFullPath).toList();

		List<DocumentDto> folderDtos = matchedFolders.stream().map(this::toDto)
			.sorted(Comparator.comparing(DocumentDto::getFileName, String.CASE_INSENSITIVE_ORDER)).toList();

		List<DocumentDto> photoDtos = matched.stream().filter(doc -> !doc.isFolder()).filter(this::isImageDocument)
			.filter(doc -> !isUnderAnyFolder(doc.getFolderPath(), matchedFolderPaths)).map(this::toDto)
			.sorted(Comparator.comparing(DocumentDto::getFileName, String.CASE_INSENSITIVE_ORDER)).toList();

		return new PhotoSearchResultsDto(new ArrayList<>(folderDtos), new ArrayList<>(photoDtos));
	}

	/**
	 * Recent uploads collapse album contents to the top-level folder under the
	 * photos root. Loose photos uploaded directly under the root still appear as
	 * photos.
	 */
	private PhotoSearchResultsDto recentUploads() {
		List<Document> recentFiles = documentDao.findRecentFilesUnderFolderPath(PHOTOS_ROOT, RECENT_UPLOAD_SCAN_LIMIT);
		List<Document> orderedFolders = new ArrayList<>();
		List<Document> orderedLoosePhotos = new ArrayList<>();
		LinkedHashMap<UUID, Boolean> seenFolders = new LinkedHashMap<>();
		int itemCount = 0;

		for (Document file : recentFiles) {
			if (!isImageDocument(file) || itemCount >= RECENT_UPLOAD_LIMIT) {
				if (itemCount >= RECENT_UPLOAD_LIMIT) {
					break;
				}
				continue;
			}
			String parent = S3Keys.toUiFolderPath(file.getFolderPath());
			if (PHOTOS_ROOT.equals(parent)) {
				orderedLoosePhotos.add(file);
				itemCount++;
				continue;
			}
			if (parent == null || !parent.startsWith(PHOTOS_ROOT + "/")) {
				continue;
			}
			String relative = parent.substring(PHOTOS_ROOT.length() + 1);
			String topFolderName = relative.split("/")[0];
			if (topFolderName.isBlank()) {
				continue;
			}
			Document folder = documentDao.getFolder(PHOTOS_ROOT, topFolderName);
			if (folder == null || folder.getId() == null || seenFolders.containsKey(folder.getId())) {
				continue;
			}
			seenFolders.put(folder.getId(), Boolean.TRUE);
			orderedFolders.add(folder);
			itemCount++;
		}

		documentService.hydrateDocuments(orderedFolders);
		documentService.hydrateDocuments(orderedLoosePhotos);
		List<DocumentDto> folderDtos = orderedFolders.stream().map(this::toDto).toList();
		List<DocumentDto> photoDtos = orderedLoosePhotos.stream().map(this::toDto).toList();
		return new PhotoSearchResultsDto(new ArrayList<>(folderDtos), new ArrayList<>(photoDtos));
	}

	public List<DocumentDto> upload(List<MultipartFile> files, List<String> relativePaths, String metaDataChunk)
		throws Exception {
		if (files == null || files.isEmpty()) {
			throw new IllegalArgumentException("At least one photo file is required");
		}
		ensurePhotosRoot();

		Map<String, Object> uploadMeta = parseMetaDataChunk(metaDataChunk);
		boolean hasFolderPaths = relativePaths != null
			&& relativePaths.stream().anyMatch(path -> path != null && path.contains("/"));

		if (hasFolderPaths && uploadMeta != null && !uploadMeta.isEmpty()) {
			for (String relativePath : relativePaths) {
				String topFolder = topLevelFolder(relativePath);
				if (topFolder != null) {
					documentService.createPhotosDirectory(PHOTOS_ROOT, topFolder, uploadMeta);
				}
			}
		}

		List<DocumentDto> uploaded = new ArrayList<>();
		for (int i = 0; i < files.size(); i++) {
			MultipartFile file = files.get(i);
			if (file == null || file.isEmpty()) {
				continue;
			}
			validateImage(file);

			String relativePath = relativePaths != null && i < relativePaths.size() ? relativePaths.get(i) : null;
			ensureIntermediateFolders(relativePath);
			String parentFolderPath = resolveParentFolderPath(relativePath);

			Map<String, Object> fileMeta = null;
			if (!hasFolderPaths && uploadMeta != null && !uploadMeta.isEmpty()) {
				fileMeta = uploadMeta;
			}

			Document saved = documentService.createPhotoInFolder(parentFolderPath, file, fileMeta);
			storeThumbnail(saved, file.getBytes());
			uploaded.add(toDto(saved));
		}

		if (uploaded.isEmpty()) {
			throw new IllegalArgumentException("At least one photo file is required");
		}
		return uploaded;
	}

	public List<DocumentDto> listPhotosInFolder(String folderPath) {
		String folder = S3Keys.toUiFolderPath(folderPath);
		if (folder == null || folder.isBlank()) {
			throw new IllegalArgumentException("Folder path is required");
		}
		if (!isUnderPhotosRoot(folder) && !PHOTOS_ROOT.equals(folder)) {
			throw new IllegalArgumentException("Folder must be under " + PHOTOS_ROOT + " (got " + folder + ")");
		}
		List<Document> candidates = documentDao.findUnderFolderPath(folder);
		documentService.hydrateDocuments(candidates);
		return candidates.stream().filter(doc -> !doc.isFolder()).filter(this::isImageDocument)
			.sorted(Comparator.comparing(Document::getFileName, String.CASE_INSENSITIVE_ORDER)).map(this::toDto)
			.toList();
	}

	public List<DocumentDto> listPhotosInFolder(UUID folderId) throws Exception {
		Document folder = documentService.getById(folderId);
		if (folder == null) {
			throw new IllegalArgumentException("Folder not found");
		}
		if (!folder.isFolder()) {
			throw new IllegalArgumentException("Document is not a folder");
		}
		String parent = S3Keys.toUiFolderPath(folder.getFolderPath());
		String fullPath = (parent == null || parent.isBlank())
			? folder.getFileName()
			: parent + "/" + folder.getFileName();
		return listPhotosInFolder(fullPath);
	}

	public DocumentDto createDirectory(DocumentDto directoryDto) throws Exception {
		ensurePhotosRoot();
		String parent = StringUtils.isBlank(directoryDto.getFolderPath())
			? PHOTOS_ROOT
			: S3Keys.toUiFolderPath(directoryDto.getFolderPath());
		if (!isUnderPhotosRoot(parent) && !PHOTOS_ROOT.equals(parent)) {
			throw new IllegalArgumentException("Photo folders must be created under " + PHOTOS_ROOT);
		}
		if (StringUtils.isBlank(directoryDto.getFileName())) {
			throw new IllegalArgumentException("Folder name is required");
		}
		Map<String, Object> metaData = parseMetaDataChunk(directoryDto.getMetaDataChunk());
		Document created = documentService.createPhotosDirectory(parent, directoryDto.getFileName().trim(), metaData);
		return toDto(created);
	}

	public byte[] getThumbnailBytes(UUID id) throws Exception {
		Document document = documentService.getById(id);
		if (document == null || document.isFolder()) {
			throw new IllegalArgumentException("Photo not found");
		}
		if (!isUnderPhotosRoot(document.getFolderPath())) {
			throw new IllegalArgumentException("Document is not a photo");
		}

		String originalKey = document.getFilePath();
		String thumbKey = ImageThumbnails.thumbnailKey(originalKey);
		if (s3Service.objectExists(thumbKey)) {
			return s3Service.getObjectAsBytes(thumbKey);
		}
		return s3Service.getObjectAsBytes(originalKey);
	}

	public String getThumbnailContentType(UUID id) throws Exception {
		Document document = documentService.getById(id);
		String thumbKey = ImageThumbnails.thumbnailKey(document.getFilePath());
		if (s3Service.objectExists(thumbKey)) {
			return ImageThumbnails.THUMB_CONTENT_TYPE;
		}
		return contentTypeForFileName(document.getFileName());
	}

	private void storeThumbnail(Document saved, byte[] imageBytes) {
		try {
			Optional<byte[]> thumb = ImageThumbnails.createJpegThumbnail(imageBytes);
			if (thumb.isEmpty()) {
				LOGGER.info("No thumbnail generated for photo {}", saved.getId());
				return;
			}
			String thumbKey = ImageThumbnails.thumbnailKey(saved.getFilePath());
			s3Service.putObject(thumbKey, thumb.get(), ImageThumbnails.THUMB_CONTENT_TYPE);
		} catch (Exception e) {
			LOGGER.warn("Failed to create thumbnail for photo " + saved.getId(), e);
		}
	}

	private void ensurePhotosRoot() {
		documentService.ensureFolderPathExists(PHOTOS_ROOT);
	}

	private void ensureIntermediateFolders(String relativePath) {
		if (StringUtils.isBlank(relativePath) || !relativePath.contains("/")) {
			return;
		}
		String normalized = relativePath.replace('\\', '/').replaceAll("^/+", "");
		int lastSlash = normalized.lastIndexOf('/');
		if (lastSlash <= 0) {
			return;
		}
		String folderPart = normalized.substring(0, lastSlash);
		String currentParent = PHOTOS_ROOT;
		for (String segment : folderPart.split("/")) {
			if (segment.isBlank() || segment.equals(".") || segment.equals("..")) {
				continue;
			}
			documentService.createPhotosDirectory(currentParent, segment, null);
			currentParent = currentParent + "/" + segment;
		}
	}

	private String resolveParentFolderPath(String relativePath) {
		if (StringUtils.isBlank(relativePath) || !relativePath.contains("/")) {
			return PHOTOS_ROOT;
		}
		String normalized = relativePath.replace('\\', '/').replaceAll("^/+", "");
		int lastSlash = normalized.lastIndexOf('/');
		String folderPart = normalized.substring(0, lastSlash);
		return PHOTOS_ROOT + "/" + folderPart;
	}

	private static String topLevelFolder(String relativePath) {
		if (StringUtils.isBlank(relativePath) || !relativePath.contains("/")) {
			return null;
		}
		String normalized = relativePath.replace('\\', '/').replaceAll("^/+", "");
		int slash = normalized.indexOf('/');
		if (slash <= 0) {
			return null;
		}
		return normalized.substring(0, slash);
	}

	private void validateImage(MultipartFile file) {
		if (!ImageThumbnails.isAllowedImage(file.getContentType(), file.getOriginalFilename())) {
			throw new IllegalArgumentException(
				"Only JPEG, PNG, and WebP photos are supported: " + file.getOriginalFilename());
		}
	}

	private List<Document> filterMatches(List<Document> candidates, SearchParamsDto searchParamsDto,
		LocalDate searchFrom, LocalDate searchTo) {
		String keywords = searchParamsDto.getKeyWords();
		Map<String, Object> metaCriteria = parseMetaDataChunk(searchParamsDto.getMetaDataChunk());
		if (metaCriteria != null) {
			metaCriteria.remove(PhotoDateMetadata.DATE_FROM_KEY);
			metaCriteria.remove(PhotoDateMetadata.DATE_TO_KEY);
		}
		boolean hasDateFilter = searchFrom != null || searchTo != null;
		List<Document> matched = new ArrayList<>();
		for (Document document : candidates) {
			if (!StringUtils.isBlank(keywords) && !nameMatches(document.getFileName(), keywords)) {
				continue;
			}
			if (metaCriteria != null && !metaCriteria.isEmpty()
				&& !metadataMatches(document.getMetaData(), metaCriteria)) {
				continue;
			}
			if (hasDateFilter && !PhotoDateMetadata.overlaps(document.getMetaData(), searchFrom, searchTo)) {
				continue;
			}
			matched.add(document);
		}
		return matched;
	}

	private boolean nameMatches(String fileName, String keywords) {
		return fileName != null && fileName.toLowerCase(Locale.ROOT).contains(keywords.toLowerCase(Locale.ROOT));
	}

	@SuppressWarnings("unchecked")
	private boolean metadataMatches(Map<String, Object> metaData, Map<String, Object> criteria) {
		if (metaData == null) {
			return false;
		}
		for (Map.Entry<String, Object> entry : criteria.entrySet()) {
			Object stored = metaData.get(entry.getKey());
			if (!valueMatches(stored, entry.getValue())) {
				return false;
			}
		}
		return true;
	}

	private boolean valueMatches(Object stored, Object criteria) {
		if (stored == null) {
			return false;
		}
		if (criteria instanceof Collection<?> criteriaList) {
			for (Object item : criteriaList) {
				if (valueEqualsIgnoreCase(stored, item)) {
					return true;
				}
			}
			return false;
		}
		return valueEqualsIgnoreCase(stored, criteria);
	}

	private boolean valueEqualsIgnoreCase(Object stored, Object criteria) {
		if (stored instanceof Collection<?> storedList) {
			return storedList.stream().anyMatch(v -> Objects.equals(toLower(v), toLower(criteria)));
		}
		return Objects.equals(toLower(stored), toLower(criteria));
	}

	private String toLower(Object val) {
		return val == null ? null : String.valueOf(val).toLowerCase(Locale.ROOT);
	}

	private Map<String, Object> parseMetaDataChunk(String metaDataChunk) {
		if (StringUtils.isBlank(metaDataChunk)) {
			return null;
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> parsed = gson.fromJson(metaDataChunk, Map.class);
		if (parsed == null || parsed.isEmpty()) {
			return null;
		}
		return new LinkedHashMap<>(parsed);
	}

	private DocumentDto toDto(Document document) {
		return documentMapper.entityToDto(document);
	}

	private boolean isImageDocument(Document document) {
		return ImageThumbnails.isAllowedImage(null, document.getFileName());
	}

	private static String folderFullPath(Document folder) {
		return S3Keys.toUiFolderPath(folder.getFolderPath() + "/" + folder.getFileName());
	}

	private static boolean isUnderAnyFolder(String photoFolderPath, List<String> matchedFolderPaths) {
		String path = S3Keys.toUiFolderPath(photoFolderPath);
		for (String folderPath : matchedFolderPaths) {
			if (path.equals(folderPath) || path.startsWith(folderPath + "/")) {
				return true;
			}
		}
		return false;
	}

	private static boolean isUnderPhotosRoot(String folderPath) {
		String path = S3Keys.toUiFolderPath(folderPath);
		return PHOTOS_ROOT.equals(path) || (path != null && path.startsWith(PHOTOS_ROOT + "/"));
	}

	private static String contentTypeForFileName(String fileName) {
		if (fileName == null) {
			return "application/octet-stream";
		}
		String lower = fileName.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".png")) {
			return "image/png";
		}
		if (lower.endsWith(".webp")) {
			return "image/webp";
		}
		if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
			return "image/jpeg";
		}
		return "application/octet-stream";
	}
}
