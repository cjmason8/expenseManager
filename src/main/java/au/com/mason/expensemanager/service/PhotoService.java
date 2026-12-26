package au.com.mason.expensemanager.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PreDestroy;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import au.com.mason.expensemanager.dao.DocumentDao;
import au.com.mason.expensemanager.dao.PhotoUploadJobDao;
import au.com.mason.expensemanager.dao.PhotoUploadJobFileDao;
import au.com.mason.expensemanager.domain.Document;
import au.com.mason.expensemanager.domain.PhotoUploadJob;
import au.com.mason.expensemanager.domain.PhotoUploadJobFile;
import au.com.mason.expensemanager.domain.PhotoUploadJobFileStatus;
import au.com.mason.expensemanager.domain.PhotoUploadJobStatus;
import au.com.mason.expensemanager.dto.DocumentDto;
import au.com.mason.expensemanager.dto.PhotoGoogleShareImportDto;
import au.com.mason.expensemanager.dto.PhotoOneDriveShareImportDto;
import au.com.mason.expensemanager.dto.PhotoSearchResultsDto;
import au.com.mason.expensemanager.dto.PhotoUploadJobCreateDto;
import au.com.mason.expensemanager.dto.PhotoUploadJobDto;
import au.com.mason.expensemanager.dto.SearchParamsDto;
import au.com.mason.expensemanager.mapper.DocumentMapper;
import au.com.mason.expensemanager.util.GooglePhotosShareClient;
import au.com.mason.expensemanager.util.ImageCaptureDates;
import au.com.mason.expensemanager.util.ImageOrientations;
import au.com.mason.expensemanager.util.ImageThumbnails;
import au.com.mason.expensemanager.util.OneDriveShareClient;
import au.com.mason.expensemanager.util.PhotoAlbumNaming;
import au.com.mason.expensemanager.util.PhotoDateMetadata;
import au.com.mason.expensemanager.util.S3Keys;
import au.com.mason.expensemanager.util.VideoPlaybacks;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

@Service
public class PhotoService {

	public static final String PHOTOS_ROOT = "/docs/expenseManager/photos";
	/** Default (empty-query) results: newest folders/loose media, capped. */
	public static final int DEFAULT_RESULTS_LIMIT = 20;

	/** Metadata keys included in Keywords search (with fileName). */
	private static final String META_PLACE_KEY = "place";
	private static final String META_NAME_KEY = "name";
	private static final String META_PERSON_KEY = "person";
	private static final List<String> KEYWORD_META_KEYS = List.of(META_PLACE_KEY, META_NAME_KEY, META_PERSON_KEY);

	private static final Logger LOGGER = LogManager.getLogger(PhotoService.class);

	private final Gson gson = new GsonBuilder().serializeNulls().create();

	private final DocumentDao documentDao;
	private final DocumentService documentService;
	private final DocumentMapper documentMapper;
	private final S3Service s3Service;
	private final PhotoUploadJobDao photoUploadJobDao;
	private final PhotoUploadJobFileDao photoUploadJobFileDao;
	private final ExecutorService thumbnailExecutor = Executors.newFixedThreadPool(2, runnable -> {
		Thread thread = new Thread(runnable, "photo-thumbnail");
		thread.setDaemon(true);
		return thread;
	});
	private final ExecutorService shareImportExecutor = Executors.newFixedThreadPool(2, runnable -> {
		Thread thread = new Thread(runnable, "photo-share-import");
		thread.setDaemon(true);
		return thread;
	});
	/**
	 * Serialize MOV→MP4 conversion per document so concurrent opens share one
	 * encode.
	 */
	private final ConcurrentHashMap<UUID, Object> movPlaybackLocks = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, Object> videoThumbnailLocks = new ConcurrentHashMap<>();

	public PhotoService(DocumentDao documentDao, DocumentService documentService, DocumentMapper documentMapper,
		S3Service s3Service, PhotoUploadJobDao photoUploadJobDao, PhotoUploadJobFileDao photoUploadJobFileDao) {
		this.documentDao = documentDao;
		this.documentService = documentService;
		this.documentMapper = documentMapper;
		this.s3Service = s3Service;
		this.photoUploadJobDao = photoUploadJobDao;
		this.photoUploadJobFileDao = photoUploadJobFileDao;
	}

	@PreDestroy
	void shutdownThumbnailExecutor() {
		thumbnailExecutor.shutdownNow();
		shareImportExecutor.shutdownNow();
	}

	public PhotoSearchResultsDto search(SearchParamsDto searchParamsDto) throws Exception {
		ensurePhotosRoot();
		LocalDate searchFrom = PhotoDateMetadata.parseFlexible(searchParamsDto.getStartDateString()).orElse(null);
		LocalDate searchTo = PhotoDateMetadata.parseFlexible(searchParamsDto.getEndDateString()).orElse(null);
		LOGGER.info("Photo search dates from={} to={} (raw start={} end={})", searchFrom, searchTo,
			searchParamsDto.getStartDateString(), searchParamsDto.getEndDateString());
		boolean hasDateFilter = searchFrom != null || searchTo != null;
		boolean hasTypeFilter = searchParamsDto.getFileTypes() != null && !searchParamsDto.getFileTypes().isEmpty();
		boolean emptyQuery = StringUtils.isBlank(searchParamsDto.getKeyWords())
			&& StringUtils.isBlank(searchParamsDto.getMetaDataChunk()) && !hasDateFilter && !hasTypeFilter;

		if (emptyQuery) {
			return defaultResultsByDate();
		}

		ensureMissingTopLevelAlbumFolders();
		List<Document> candidates = documentDao.findUnderFolderPath(PHOTOS_ROOT);
		documentService.hydrateDocuments(candidates);
		Map<String, AlbumDateRange> albumDates = albumDateCoverage(candidates);
		Set<String> albumsMatchingKeywords = albumPathsMatchingKeywords(candidates, searchParamsDto.getKeyWords());
		Map<String, Object> metaCriteria = parseMetaDataChunk(searchParamsDto.getMetaDataChunk());
		if (metaCriteria != null) {
			metaCriteria.remove(PhotoDateMetadata.DATE_FROM_KEY);
			metaCriteria.remove(PhotoDateMetadata.DATE_TO_KEY);
		}
		Set<String> albumsMatchingMeta = albumPathsMatchingMetadata(candidates, metaCriteria);

		List<Document> matched = filterMatches(candidates, searchParamsDto, searchFrom, searchTo, albumDates,
			albumsMatchingKeywords, albumsMatchingMeta);
		List<Document> matchedFolders = matched.stream().filter(Document::isFolder).toList();
		List<String> matchedFolderPaths = matchedFolders.stream().map(PhotoService::folderFullPath).toList();

		List<DocumentDto> folderDtos = matchedFolders.stream().map(this::toDto)
			.sorted(Comparator.comparing(DocumentDto::getFileName, String.CASE_INSENSITIVE_ORDER)).toList();
		attachFolderMediaCounts(folderDtos, candidates);

		List<Document> looseMedia = matched.stream().filter(doc -> !doc.isFolder()).filter(this::isMediaDocument)
			.filter(doc -> !isUnderAnyFolder(doc.getFolderPath(), matchedFolderPaths))
			.sorted(Comparator.comparing(Document::getFileName, String.CASE_INSENSITIVE_ORDER)).toList();

		List<DocumentDto> photoDtos = looseMedia.stream().filter(this::isImageDocument).map(this::toDto).toList();
		List<DocumentDto> videoDtos = looseMedia.stream().filter(this::isVideoDocument).map(this::toDto).toList();

		return new PhotoSearchResultsDto(new ArrayList<>(folderDtos), new ArrayList<>(photoDtos),
			new ArrayList<>(videoDtos));
	}

	/**
	 * Default results: top-level folders and loose root media under the photos
	 * root, ordered by album/capture date descending (latest photo date in the
	 * album first), capped at {@link #DEFAULT_RESULTS_LIMIT}.
	 */
	private PhotoSearchResultsDto defaultResultsByDate() {
		ensureMissingTopLevelAlbumFolders();
		List<Document> rootItems = documentDao.getAll(PHOTOS_ROOT, false);
		documentService.hydrateDocuments(rootItems);
		List<Document> allUnder = documentDao.findUnderFolderPath(PHOTOS_ROOT);
		documentService.hydrateDocuments(allUnder);
		Map<String, AlbumDateRange> albumDates = albumDateCoverage(allUnder);

		List<Document> candidates = new ArrayList<>();
		for (Document document : rootItems) {
			if (document.isFolder() || isMediaDocument(document)) {
				candidates.add(document);
			}
		}

		candidates.sort(
			Comparator.comparing((Document document) -> resultSortDate(document, albumDates), Comparator.reverseOrder())
				.thenComparing(Document::getFileName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));

		// Capture/album date only — do not boost "created today" folders (imports of
		// old trips would otherwise crowd the default view ahead of recent albums).
		List<Document> top = selectDefaultResults(candidates);
		List<DocumentDto> folderDtos = top.stream().filter(Document::isFolder).map(this::toDto).toList();
		attachFolderMediaCounts(folderDtos, allUnder);
		List<DocumentDto> photoDtos = top.stream().filter(doc -> !doc.isFolder()).filter(this::isImageDocument)
			.map(this::toDto).toList();
		List<DocumentDto> videoDtos = top.stream().filter(doc -> !doc.isFolder()).filter(this::isVideoDocument)
			.map(this::toDto).toList();
		return new PhotoSearchResultsDto(new ArrayList<>(folderDtos), new ArrayList<>(photoDtos),
			new ArrayList<>(videoDtos));
	}

	/**
	 * First {@link #DEFAULT_RESULTS_LIMIT} items already sorted by capture/album
	 * date.
	 */
	private List<Document> selectDefaultResults(List<Document> sortedByCaptureDate) {
		List<Document> selected = new ArrayList<>();
		LinkedHashSet<UUID> seen = new LinkedHashSet<>();
		for (Document document : sortedByCaptureDate) {
			if (selected.size() >= DEFAULT_RESULTS_LIMIT) {
				break;
			}
			if (document == null || document.getId() == null) {
				continue;
			}
			if (seen.add(document.getId())) {
				selected.add(document);
			}
		}
		return selected;
	}

	/**
	 * Photos may exist under an album path without a folder document (failed folder
	 * create / partial upload). Materialize top-level album folders so they appear
	 * in default results and can be opened/edited.
	 */
	private void ensureMissingTopLevelAlbumFolders() {
		repairDoubleDatedAlbumFolderPaths();
		List<Document> allUnder = documentDao.findUnderFolderPath(PHOTOS_ROOT);
		Set<String> albumNames = new LinkedHashSet<>();
		for (Document document : allUnder) {
			if (document == null || document.isFolder() || !isMediaDocument(document)) {
				continue;
			}
			String parent = S3Keys.toUiFolderPath(document.getFolderPath());
			if (parent == null || !parent.startsWith(PHOTOS_ROOT + "/")) {
				continue;
			}
			String relative = parent.substring(PHOTOS_ROOT.length() + 1);
			int slash = relative.indexOf('/');
			String albumName = slash < 0 ? relative : relative.substring(0, slash);
			if (StringUtils.isNotBlank(albumName)) {
				albumNames.add(albumName);
			}
		}
		for (String albumName : albumNames) {
			if (documentDao.getFolder(PHOTOS_ROOT, albumName) != null) {
				continue;
			}
			Map<String, Object> meta = parseMetaDataChunk(findUploadMetaChunkForFolder(albumName));
			LOGGER.info("Creating missing photo album folder document for '{}'", albumName);
			documentService.createPhotosDirectory(PHOTOS_ROOT, albumName, meta == null || meta.isEmpty() ? null : meta);
			refreshAlbumFolderDates(albumName);
		}
	}

	/**
	 * Repairs media whose parent album name has two month-year suffixes (e.g.
	 * {@code Trip May 2026 Oct 2026}), caused by folder renames that matched
	 * sibling album paths as string prefixes. Moves them to {@code Trip Oct 2026}
	 * (final suffix) and removes the empty double-dated folder document when
	 * present.
	 */
	private void repairDoubleDatedAlbumFolderPaths() {
		List<Document> allUnder = documentDao.findUnderFolderPath(PHOTOS_ROOT);
		Map<String, List<Document>> byAlbum = new LinkedHashMap<>();
		for (Document document : allUnder) {
			if (document == null || document.isFolder() || !isMediaDocument(document)) {
				continue;
			}
			String parent = S3Keys.toUiFolderPath(document.getFolderPath());
			if (parent == null || !parent.startsWith(PHOTOS_ROOT + "/")) {
				continue;
			}
			String relative = parent.substring(PHOTOS_ROOT.length() + 1);
			int slash = relative.indexOf('/');
			if (slash >= 0) {
				continue;
			}
			if (!PhotoAlbumNaming.hasDoubleMonthYearSuffix(relative)) {
				continue;
			}
			byAlbum.computeIfAbsent(relative, key -> new ArrayList<>()).add(document);
		}
		if (byAlbum.isEmpty()) {
			return;
		}
		for (Map.Entry<String, List<Document>> entry : byAlbum.entrySet()) {
			String badName = entry.getKey();
			Optional<String> finalSuffix = PhotoAlbumNaming.finalMonthYearSuffix(badName);
			if (finalSuffix.isEmpty()) {
				continue;
			}
			String correctName = PhotoAlbumNaming.withMonthYearSuffix(PhotoAlbumNaming.albumBaseName(badName),
				finalSuffix.get());
			if (correctName.equals(badName)) {
				continue;
			}
			Document destAlbum = documentDao.getFolder(PHOTOS_ROOT, correctName);
			if (destAlbum == null || !destAlbum.isFolder()) {
				destAlbum = documentService.createPhotosDirectory(PHOTOS_ROOT, correctName, null);
			}
			String destParent = folderFullPath(destAlbum);
			int repaired = 0;
			for (Document media : entry.getValue()) {
				String currentParent = S3Keys.toUiFolderPath(media.getFolderPath());
				if (destParent.equals(currentParent)) {
					continue;
				}
				media.setFolderPath(destParent);
				documentService.updateDocument(media);
				repaired++;
			}
			Document badFolder = documentDao.getFolder(PHOTOS_ROOT, badName);
			if (badFolder != null && badFolder.isFolder()) {
				List<Document> remaining = documentDao.findUnderFolderPath(folderFullPath(badFolder));
				boolean empty = remaining.stream().noneMatch(doc -> doc != null && !doc.isFolder());
				if (empty) {
					try {
						documentService.deleteDocument(badFolder);
						LOGGER.info("Removed empty double-dated album folder '{}'", badName);
					} catch (Exception e) {
						LOGGER.warn("Could not delete empty double-dated album folder '{}': {}", badName,
							e.getMessage());
					}
				}
			}
			refreshAlbumFolderDates(correctName, false);
			LOGGER.info("Repaired {} media path(s) from album '{}' → '{}'", repaired, badName, correctName);
		}
	}

	private String findUploadMetaChunkForFolder(String albumName) {
		PhotoUploadJob job = photoUploadJobDao.findLatestByFolderName(albumName);
		return job == null ? null : job.getMetaDataChunk();
	}

	/**
	 * Latest capture/album date for sorting: end of the folder's date range unioned
	 * with contained media dates. Never uses {@code created} — migrated albums
	 * share a recent import stamp.
	 */
	private LocalDate resultSortDate(Document document, Map<String, AlbumDateRange> albumDates) {
		LocalDate[] ownRange = PhotoDateMetadata.readDateRange(document.getMetaData()).orElse(null);
		if (!document.isFolder()) {
			return ownRange != null ? ownRange[1] : LocalDate.MIN;
		}
		LocalDate[] mediaRange = null;
		if (albumDates != null) {
			AlbumDateRange covered = albumDates.get(folderFullPath(document));
			if (covered != null) {
				mediaRange = new LocalDate[]{covered.from(), covered.to()};
			}
		}
		Optional<LocalDate[]> effective = PhotoDateMetadata.unionRanges(ownRange, mediaRange);
		return effective.map(range -> range[1]).orElse(LocalDate.MIN);
	}

	public List<DocumentDto> upload(List<MultipartFile> files, List<String> relativePaths, String metaDataChunk)
		throws Exception {
		return upload(files, relativePaths, metaDataChunk, false);
	}

	public List<DocumentDto> upload(List<MultipartFile> files, List<String> relativePaths, String metaDataChunk,
		boolean applyFolderFromToPhotos) throws Exception {
		if (files == null || files.isEmpty()) {
			throw new IllegalArgumentException("At least one photo or video file is required");
		}
		ensurePhotosRoot();

		Map<String, Object> uploadMeta = parseMetaDataChunk(metaDataChunk);
		boolean hasFolderPaths = relativePaths != null
			&& relativePaths.stream().anyMatch(path -> path != null && path.contains("/"));

		if (hasFolderPaths) {
			ensureTopLevelFolders(files, relativePaths, uploadMeta);
		}

		List<DocumentDto> uploaded = new ArrayList<>();
		Set<String> parentFolderPaths = new LinkedHashSet<>();
		for (int i = 0; i < files.size(); i++) {
			MultipartFile file = files.get(i);
			if (file == null || file.isEmpty()) {
				continue;
			}
			validateMedia(file);

			String relativePath = relativePaths != null && i < relativePaths.size() ? relativePaths.get(i) : null;
			ensureIntermediateFolders(relativePath);
			String parentFolderPath = resolveParentFolderPath(relativePath);
			parentFolderPaths.add(parentFolderPath);
			String originalFileName = file.getOriginalFilename();

			Document existing = findExistingMedia(parentFolderPath, originalFileName);
			if (existing != null) {
				LOGGER.info("Skipping existing photo {} under {}", existing.getFileName(), parentFolderPath);
				documentService.hydrateDocument(existing);
				uploaded.add(toDto(existing));
				continue;
			}

			byte[] originalBytes = file.getBytes();
			byte[] bytes = originalBytes;
			String contentType = file.getContentType();
			String fileName = originalFileName;
			if (ImageThumbnails.isAllowedImage(contentType, fileName)) {
				ImageOrientations.NormalizedImage normalized = ImageOrientations.normalize(bytes, contentType);
				bytes = normalized.bytes();
				contentType = normalized.contentType();
				if (normalized.changed() && fileName != null && !fileName.toLowerCase(Locale.ROOT).endsWith(".jpg")
					&& !fileName.toLowerCase(Locale.ROOT).endsWith(".jpeg")) {
					int dot = fileName.lastIndexOf('.');
					fileName = (dot > 0 ? fileName.substring(0, dot) : fileName) + ".jpg";
				}
			}

			// Orientation may rename PNG/WebP → .jpg; re-check under the stored name.
			if (!Objects.equals(originalFileName, fileName)) {
				existing = findExistingMedia(parentFolderPath, fileName);
				if (existing != null) {
					LOGGER.info("Skipping existing photo {} under {}", existing.getFileName(), parentFolderPath);
					documentService.hydrateDocument(existing);
					uploaded.add(toDto(existing));
					continue;
				}
			}

			Map<String, Object> fileMeta = buildFileMeta(uploadMeta, hasFolderPaths, originalBytes, originalFileName,
				applyFolderFromToPhotos);
			Document saved = documentService.createPhotoInFolder(parentFolderPath, fileName, bytes, contentType,
				fileMeta);
			if (ImageThumbnails.isAllowedImage(contentType, fileName)) {
				queueThumbnail(saved, bytes);
			}
			queueVideoThumbnail(saved);
			queueMovPlayback(saved);
			uploaded.add(toDto(saved));
		}

		if (uploaded.isEmpty()) {
			throw new IllegalArgumentException("At least one photo or video file is required");
		}
		refreshAlbumDatesForParents(parentFolderPaths);
		return uploaded;
	}

	/**
	 * Creates a durable upload job from a file manifest. Already-present photos are
	 * marked UPLOADED so resume/skip is accurate without the browser staying
	 * online.
	 */
	/**
	 * Top-level album folders under the photos root (for upload destination
	 * picker).
	 */
	public List<DocumentDto> listAlbumFolders() {
		ensurePhotosRoot();
		ensureMissingTopLevelAlbumFolders();
		List<Document> rootItems = documentDao.getAll(PHOTOS_ROOT, false);
		documentService.hydrateDocuments(rootItems);
		return rootItems.stream().filter(Document::isFolder).map(this::toDto)
			.sorted(Comparator.comparing(DocumentDto::getFileName, String.CASE_INSENSITIVE_ORDER)).toList();
	}

	public PhotoUploadJobDto createUploadJob(PhotoUploadJobCreateDto request) throws Exception {
		if (request == null || request.getRelativePaths() == null || request.getRelativePaths().isEmpty()) {
			throw new IllegalArgumentException("At least one relative path is required");
		}
		ensurePhotosRoot();

		List<String> paths = request.getRelativePaths().stream().filter(StringUtils::isNotBlank)
			.map(path -> path.replace('\\', '/').replaceAll("^/+", "")).filter(StringUtils::isNotBlank).distinct()
			.toList();
		if (paths.isEmpty()) {
			throw new IllegalArgumentException("At least one relative path is required");
		}

		String targetFolderName = StringUtils.trimToNull(request.getTargetFolderName());
		Map<String, Object> uploadMeta = parseMetaDataChunk(request.getMetaDataChunk());
		if (targetFolderName != null) {
			Document target = findTopLevelAlbumFolder(targetFolderName);
			if (target == null || !target.isFolder()) {
				throw new IllegalArgumentException("Album folder not found: " + targetFolderName);
			}
			targetFolderName = ensurePathSafeTopLevelAlbumName(target);
			paths = remapPathsIntoFolder(paths, targetFolderName);
		} else {
			String derived = deriveJobFolderName(paths);
			if (derived != null) {
				String allocated = allocateDisambiguatedAlbumFolder(derived, uploadMeta);
				if (!allocated.equals(derived)) {
					paths = remapPathsIntoFolder(paths, allocated);
				}
			}
		}

		String folderName = deriveJobFolderName(paths);
		if (folderName == null && targetFolderName != null) {
			folderName = targetFolderName;
		}
		ensureJobFolders(paths, uploadMeta);

		PhotoUploadJob job = new PhotoUploadJob();
		job.setFolderName(folderName);
		job.setStatus(PhotoUploadJobStatus.IN_PROGRESS);
		job.setMetaDataChunk(request.getMetaDataChunk());
		job.setApplyFolderFromToPhotos(request.isApplyFolderFromToPhotos());
		job.setTotalCount(paths.size());
		job.setUploadedCount(0);
		job.setFailedCount(0);
		photoUploadJobDao.create(job);

		int uploaded = 0;
		for (String relativePath : paths) {
			PhotoUploadJobFile jobFile = new PhotoUploadJobFile();
			jobFile.setJobId(job.getId());
			jobFile.setRelativePath(relativePath);
			jobFile.setFileName(fileNameFromRelativePath(relativePath));
			Document existing = findExistingForRelativePath(relativePath);
			if (existing != null) {
				mergeStaticUploadMeta(existing, uploadMeta);
				jobFile.setStatus(PhotoUploadJobFileStatus.UPLOADED);
				uploaded++;
			} else {
				jobFile.setStatus(PhotoUploadJobFileStatus.PENDING);
			}
			photoUploadJobFileDao.create(jobFile);
		}

		job.setUploadedCount(uploaded);
		refreshJobCompletion(job);
		photoUploadJobDao.update(job);
		refreshAlbumFolderDates(folderName);
		LOGGER.info("Created photo upload job {} folder={} total={} alreadyUploaded={}", job.getId(), folderName,
			paths.size(), uploaded);
		return toJobDto(job, true);
	}

	/**
	 * Lists a link-shared Google Photos album, creates a normal upload job under
	 * {@code folderName}, then downloads photos/videos on a background worker.
	 */
	public PhotoUploadJobDto importFromGoogleShare(PhotoGoogleShareImportDto request) throws Exception {
		if (request == null || StringUtils.isBlank(request.getShareUrl())) {
			throw new IllegalArgumentException("Google Photos share URL is required");
		}
		String rawFolderName = StringUtils.trimToEmpty(request.getFolderName());
		ensurePhotosRoot();

		GooglePhotosShareClient.ShareAlbum album = GooglePhotosShareClient.listAlbum(request.getShareUrl());
		List<GooglePhotosShareClient.MediaProbe> probes = new ArrayList<>();
		Set<String> usedFileNames = new HashSet<>();
		for (GooglePhotosShareClient.ShareItem item : album.items()) {
			GooglePhotosShareClient.MediaProbe probe = GooglePhotosShareClient.probe(item);
			String uniqueName = uniqueFileName(probe.fileName(), usedFileNames);
			usedFileNames.add(uniqueName.toLowerCase(Locale.ROOT));
			if (!uniqueName.equals(probe.fileName())) {
				probe = new GooglePhotosShareClient.MediaProbe(uniqueName, probe.contentType(), probe.video(),
					probe.downloadUrl());
			}
			probes.add(probe);
		}
		if (probes.isEmpty()) {
			throw new IllegalArgumentException("No photos or videos found in the shared Google Photos album");
		}

		Map<String, Object> uploadMeta = parseMetaDataChunk(request.getMetaDataChunk());
		String folderName;
		PhotoUploadJobCreateDto create = new PhotoUploadJobCreateDto();
		create.setMetaDataChunk(request.getMetaDataChunk());
		create.setApplyFolderFromToPhotos(request.isApplyFolderFromToPhotos());
		folderName = resolveShareImportFolder(rawFolderName, request.isMergeIntoExisting(), uploadMeta);
		// Always target the resolved folder so createUploadJob does not allocate again
		// (which would desync Google download paths from the job manifest).
		create.setTargetFolderName(folderName);
		List<String> relativePaths = probes.stream().map(probe -> folderName + "/" + probe.fileName()).toList();
		create.setRelativePaths(relativePaths);

		PhotoUploadJobDto jobDto = createUploadJob(create);
		UUID jobId = jobDto.getId();
		Map<String, GooglePhotosShareClient.MediaProbe> probesByPath = new LinkedHashMap<>();
		for (int i = 0; i < relativePaths.size(); i++) {
			probesByPath.put(relativePaths.get(i), probes.get(i));
		}

		shareImportExecutor.execute(() -> runGoogleShareImport(jobId, probesByPath));
		LOGGER.info("Started Google Photos import job {} folder={} items={}", jobId, folderName, probes.size());
		return getUploadJob(jobId);
	}

	/**
	 * Lists a public OneDrive folder share, creates a normal upload job under
	 * {@code folderName}, then downloads photos/videos on a background worker.
	 * Nested OneDrive folders become relative paths under the album.
	 */
	public PhotoUploadJobDto importFromOneDriveShare(PhotoOneDriveShareImportDto request) throws Exception {
		if (request == null || StringUtils.isBlank(request.getShareUrl())) {
			throw new IllegalArgumentException("OneDrive share URL is required");
		}
		String rawFolderName = StringUtils.trimToEmpty(request.getFolderName());
		ensurePhotosRoot();

		OneDriveShareClient.ShareFolder share = OneDriveShareClient.listShare(request.getShareUrl());
		List<OneDriveShareClient.MediaProbe> probes = new ArrayList<>();
		Set<String> usedPaths = new HashSet<>();
		for (OneDriveShareClient.ShareItem item : share.items()) {
			OneDriveShareClient.MediaProbe probe = OneDriveShareClient.probe(item);
			String uniquePath = uniqueRelativePath(probe.relativePath(), usedPaths);
			usedPaths.add(uniquePath.toLowerCase(Locale.ROOT));
			if (!uniquePath.equals(probe.relativePath())) {
				String fileName = uniquePath.contains("/")
					? uniquePath.substring(uniquePath.lastIndexOf('/') + 1)
					: uniquePath;
				probe = new OneDriveShareClient.MediaProbe(uniquePath, fileName, probe.contentType(), probe.video(),
					probe.downloadUrl());
			}
			probes.add(probe);
		}
		if (probes.isEmpty()) {
			throw new IllegalArgumentException("No photos or videos found in the shared OneDrive folder");
		}

		Map<String, Object> uploadMeta = parseMetaDataChunk(request.getMetaDataChunk());
		String folderName;
		PhotoUploadJobCreateDto create = new PhotoUploadJobCreateDto();
		create.setMetaDataChunk(request.getMetaDataChunk());
		create.setApplyFolderFromToPhotos(request.isApplyFolderFromToPhotos());
		folderName = resolveShareImportFolder(rawFolderName, request.isMergeIntoExisting(), uploadMeta);
		create.setTargetFolderName(folderName);
		List<String> relativePaths = probes.stream().map(probe -> folderName + "/" + probe.relativePath()).toList();
		create.setRelativePaths(relativePaths);

		PhotoUploadJobDto jobDto = createUploadJob(create);
		UUID jobId = jobDto.getId();
		Map<String, OneDriveShareClient.MediaProbe> probesByPath = new LinkedHashMap<>();
		for (int i = 0; i < relativePaths.size(); i++) {
			probesByPath.put(relativePaths.get(i), probes.get(i));
		}

		shareImportExecutor.execute(() -> runOneDriveShareImport(jobId, probesByPath));
		LOGGER.info("Started OneDrive import job {} folder={} items={}", jobId, folderName, probes.size());
		return getUploadJob(jobId);
	}

	private void runOneDriveShareImport(UUID jobId, Map<String, OneDriveShareClient.MediaProbe> probesByPath) {
		try {
			PhotoUploadJob job = photoUploadJobDao.getById(jobId);
			if (job == null || job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
				return;
			}
			Map<String, Object> uploadMeta = parseMetaDataChunk(job.getMetaDataChunk());
			boolean applyFolderFromToPhotos = job.isApplyFolderFromToPhotos();
			boolean hasFolderPaths = true;
			int index = 0;
			int total = probesByPath.size();

			for (Map.Entry<String, OneDriveShareClient.MediaProbe> entry : probesByPath.entrySet()) {
				index++;
				if (!isJobStillInProgress(jobId)) {
					LOGGER.info("Stopping OneDrive import for job {} before file {}/{}", jobId, index, total);
					return;
				}
				String relativePath = entry.getKey();
				PhotoUploadJobFile jobFile = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, relativePath);
				if (jobFile == null || jobFile.getStatus() == PhotoUploadJobFileStatus.UPLOADED
					|| jobFile.getStatus() == PhotoUploadJobFileStatus.CANCELLED) {
					continue;
				}
				long started = System.currentTimeMillis();
				LOGGER.info("OneDrive import file {}/{} job={} path={}", index, total, jobId, relativePath);
				try {
					OneDriveShareClient.DownloadedMedia media = OneDriveShareClient.download(entry.getValue());
					LOGGER.info("OneDrive downloaded file {}/{} job={} path={} bytes={}", index, total, jobId,
						relativePath, media.bytes() == null ? 0 : media.bytes().length);
					commitJobMedia(jobFile, relativePath, media.fileName(), media.bytes(), media.contentType(),
						uploadMeta, hasFolderPaths, applyFolderFromToPhotos);
					if (!recordShareImportSuccess(jobId, jobFile, relativePath, started)) {
						return;
					}
				} catch (Exception e) {
					LOGGER.warn("Failed OneDrive import file {}/{} job={} path={} durationMs={}", index, total, jobId,
						relativePath, System.currentTimeMillis() - started, e);
					if (!recordShareImportFailure(jobId, jobFile, e.getMessage())) {
						return;
					}
				}
			}
		} catch (Exception e) {
			LOGGER.warn("OneDrive import worker failed for job " + jobId, e);
		} finally {
			finalizeShareImport(jobId, "OneDrive");
		}
	}

	private void runGoogleShareImport(UUID jobId, Map<String, GooglePhotosShareClient.MediaProbe> probesByPath) {
		try {
			PhotoUploadJob job = photoUploadJobDao.getById(jobId);
			if (job == null || job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
				return;
			}
			Map<String, Object> uploadMeta = parseMetaDataChunk(job.getMetaDataChunk());
			boolean applyFolderFromToPhotos = job.isApplyFolderFromToPhotos();
			boolean hasFolderPaths = true;
			int index = 0;
			int total = probesByPath.size();

			for (Map.Entry<String, GooglePhotosShareClient.MediaProbe> entry : probesByPath.entrySet()) {
				index++;
				if (!isJobStillInProgress(jobId)) {
					LOGGER.info("Stopping Google Photos import for job {} before file {}/{}", jobId, index, total);
					return;
				}
				String relativePath = entry.getKey();
				PhotoUploadJobFile jobFile = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, relativePath);
				if (jobFile == null || jobFile.getStatus() == PhotoUploadJobFileStatus.UPLOADED
					|| jobFile.getStatus() == PhotoUploadJobFileStatus.CANCELLED) {
					continue;
				}
				long started = System.currentTimeMillis();
				LOGGER.info("Google Photos import file {}/{} job={} path={}", index, total, jobId, relativePath);
				try {
					GooglePhotosShareClient.DownloadedMedia media = GooglePhotosShareClient.download(entry.getValue());
					LOGGER.info("Google Photos downloaded file {}/{} job={} path={} bytes={}", index, total, jobId,
						relativePath, media.bytes() == null ? 0 : media.bytes().length);
					commitJobMedia(jobFile, relativePath, media.fileName(), media.bytes(), media.contentType(),
						uploadMeta, hasFolderPaths, applyFolderFromToPhotos);
					if (!recordShareImportSuccess(jobId, jobFile, relativePath, started)) {
						return;
					}
				} catch (Exception e) {
					LOGGER.warn("Failed Google Photos import file {}/{} job={} path={} durationMs={}", index, total,
						jobId, relativePath, System.currentTimeMillis() - started, e);
					if (!recordShareImportFailure(jobId, jobFile, e.getMessage())) {
						return;
					}
				}
			}
		} catch (Exception e) {
			LOGGER.warn("Google Photos import worker failed for job " + jobId, e);
		} finally {
			finalizeShareImport(jobId, "Google Photos");
		}
	}

	private boolean isJobStillInProgress(UUID jobId) {
		PhotoUploadJob job = photoUploadJobDao.getById(jobId);
		return job != null && job.getStatus() == PhotoUploadJobStatus.IN_PROGRESS;
	}

	/**
	 * Reloads the job after a (possibly long) commit so a concurrent cancel is not
	 * overwritten by a stale in-memory {@code IN_PROGRESS} status. Returns false
	 * when the worker should stop.
	 */
	private boolean recordShareImportSuccess(UUID jobId, PhotoUploadJobFile jobFile, String relativePath,
		long startedMs) {
		PhotoUploadJob job = photoUploadJobDao.getById(jobId);
		if (job == null) {
			return false;
		}
		PhotoUploadJobFile fresh = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, jobFile.getRelativePath());
		if (fresh == null) {
			fresh = jobFile;
		}
		if (StringUtils.isNotBlank(jobFile.getFileName()) && !jobFile.getFileName().equals(fresh.getFileName())) {
			fresh.setFileName(jobFile.getFileName());
		}
		markJobFileUploaded(job, fresh);
		LOGGER.info("Committed share import file job={} path={} durationMs={} status={}", jobId, relativePath,
			System.currentTimeMillis() - startedMs, job.getStatus());
		persistShareImportJobProgress(job);
		return job.getStatus() == PhotoUploadJobStatus.IN_PROGRESS;
	}

	private boolean recordShareImportFailure(UUID jobId, PhotoUploadJobFile jobFile, String message) {
		PhotoUploadJob job = photoUploadJobDao.getById(jobId);
		if (job == null) {
			return false;
		}
		PhotoUploadJobFile fresh = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, jobFile.getRelativePath());
		if (fresh == null) {
			fresh = jobFile;
		}
		markJobFileFailed(job, fresh, message);
		persistShareImportJobProgress(job);
		return job.getStatus() == PhotoUploadJobStatus.IN_PROGRESS;
	}

	private void persistShareImportJobProgress(PhotoUploadJob job) {
		if (job.getStatus() == PhotoUploadJobStatus.IN_PROGRESS) {
			refreshJobCompletion(job);
		}
		photoUploadJobDao.update(job);
		try {
			refreshAlbumFolderDates(job.getFolderName());
		} catch (Exception e) {
			LOGGER.warn("Failed refreshing album dates during share import job " + job.getId(), e);
		}
	}

	/**
	 * Mark any leftover PENDING files failed so the job cannot sit at e.g. 88%
	 * forever.
	 */
	private void finalizeShareImport(UUID jobId, String sourceLabel) {
		try {
			PhotoUploadJob job = photoUploadJobDao.getById(jobId);
			if (job == null || job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
				return;
			}
			List<PhotoUploadJobFile> pending = photoUploadJobFileDao.findByJobIdAndStatus(jobId,
				PhotoUploadJobFileStatus.PENDING);
			for (PhotoUploadJobFile jobFile : pending) {
				markJobFileFailed(job, jobFile, sourceLabel + " import stopped before this file finished");
			}
			refreshJobCompletion(job);
			photoUploadJobDao.update(job);
			try {
				refreshAlbumFolderDates(job.getFolderName());
			} catch (Exception e) {
				LOGGER.warn("Failed refreshing album dates after " + sourceLabel + " import job " + jobId, e);
			}
		} catch (Exception e) {
			LOGGER.warn("Failed to finalize " + sourceLabel + " import job " + jobId, e);
		}
	}

	private static String uniqueFileName(String fileName, Set<String> usedLowerCase) {
		String sanitized = GooglePhotosShareClient.sanitizeFileName(fileName);
		String lower = sanitized.toLowerCase(Locale.ROOT);
		if (!usedLowerCase.contains(lower)) {
			return sanitized;
		}
		int dot = sanitized.lastIndexOf('.');
		String stem = dot > 0 ? sanitized.substring(0, dot) : sanitized;
		String ext = dot > 0 ? sanitized.substring(dot) : "";
		for (int i = 2; i < 10_000; i++) {
			String candidate = stem + "-" + i + ext;
			if (!usedLowerCase.contains(candidate.toLowerCase(Locale.ROOT))) {
				return candidate;
			}
		}
		return stem + "-" + UUID.randomUUID() + ext;
	}

	private static String uniqueRelativePath(String relativePath, Set<String> usedLowerCase) {
		String path = StringUtils.trimToEmpty(relativePath).replace('\\', '/').replaceAll("^/+", "");
		if (path.isEmpty()) {
			return uniqueFileName("media.jpg", usedLowerCase);
		}
		String lower = path.toLowerCase(Locale.ROOT);
		if (!usedLowerCase.contains(lower)) {
			return path;
		}
		int slash = path.lastIndexOf('/');
		String parent = slash >= 0 ? path.substring(0, slash + 1) : "";
		String fileName = slash >= 0 ? path.substring(slash + 1) : path;
		String uniqueName = uniqueFileName(fileName, Set.of());
		for (int i = 2; i < 10_000; i++) {
			int dot = fileName.lastIndexOf('.');
			String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
			String ext = dot > 0 ? fileName.substring(dot) : "";
			uniqueName = stem + "-" + i + ext;
			String candidate = parent + uniqueName;
			if (!usedLowerCase.contains(candidate.toLowerCase(Locale.ROOT))) {
				return candidate;
			}
		}
		return parent + uniqueFileName(fileName, usedLowerCase);
	}

	/**
	 * Accepts a batch of files for an existing job. Each file is committed
	 * independently so a client disconnect does not roll back earlier saves.
	 * Thumbnails are queued asynchronously after the original is durable.
	 */
	public PhotoUploadJobDto uploadJobFiles(UUID jobId, List<MultipartFile> files, List<String> relativePaths)
		throws Exception {
		PhotoUploadJob job = requireInProgressJob(jobId);
		if (files == null || files.isEmpty()) {
			throw new IllegalArgumentException("At least one photo or video file is required");
		}

		Map<String, Object> uploadMeta = parseMetaDataChunk(job.getMetaDataChunk());
		boolean hasFolderPaths = relativePaths != null
			&& relativePaths.stream().anyMatch(path -> path != null && path.contains("/"));
		boolean applyFolderFromToPhotos = job.isApplyFolderFromToPhotos();
		String albumFolderName = job.getFolderName();

		try {
			for (int i = 0; i < files.size(); i++) {
				job = photoUploadJobDao.getById(jobId);
				if (job == null || job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
					LOGGER.info("Stopping multipart upload for job {} (status={})", jobId,
						job == null ? "missing" : job.getStatus());
					break;
				}
				MultipartFile file = files.get(i);
				if (file == null || file.isEmpty()) {
					continue;
				}
				String relativePath = relativePaths != null && i < relativePaths.size() ? relativePaths.get(i) : null;
				if (StringUtils.isBlank(relativePath)) {
					relativePath = file.getOriginalFilename();
				}
				relativePath = relativePath.replace('\\', '/').replaceAll("^/+", "");

				PhotoUploadJobFile jobFile = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, relativePath);
				if (jobFile == null) {
					LOGGER.warn("Ignoring file not in job manifest: {} job={}", relativePath, jobId);
					continue;
				}
				if (jobFile.getStatus() == PhotoUploadJobFileStatus.UPLOADED
					|| jobFile.getStatus() == PhotoUploadJobFileStatus.CANCELLED) {
					continue;
				}

				long started = System.currentTimeMillis();
				LOGGER.info("Multipart upload file {}/{} job={} path={} bytes={}", i + 1, files.size(), jobId,
					relativePath, file.getSize());
				try {
					validateMedia(file);
					String originalFileName = file.getOriginalFilename();
					if (StringUtils.isBlank(originalFileName)) {
						originalFileName = jobFile.getFileName();
					}
					commitJobMedia(jobFile, relativePath, originalFileName, file.getBytes(), file.getContentType(),
						uploadMeta, hasFolderPaths, applyFolderFromToPhotos);
					job = photoUploadJobDao.getById(jobId);
					if (job == null) {
						break;
					}
					PhotoUploadJobFile fresh = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, relativePath);
					markJobFileUploaded(job, fresh == null ? jobFile : fresh);
					LOGGER.info("Committed multipart upload file job={} path={} durationMs={}", jobId, relativePath,
						System.currentTimeMillis() - started);
				} catch (Exception e) {
					LOGGER.warn("Failed to upload job file {} for job {} durationMs={}", relativePath, jobId,
						System.currentTimeMillis() - started, e);
					job = photoUploadJobDao.getById(jobId);
					if (job == null) {
						break;
					}
					PhotoUploadJobFile fresh = photoUploadJobFileDao.findByJobIdAndRelativePath(jobId, relativePath);
					markJobFileFailed(job, fresh == null ? jobFile : fresh, e.getMessage());
				}
			}

			job = photoUploadJobDao.getById(jobId);
			if (job == null) {
				throw new IllegalArgumentException("Upload job not found");
			}
			if (job.getStatus() == PhotoUploadJobStatus.IN_PROGRESS) {
				refreshJobCompletion(job);
			}
			photoUploadJobDao.update(job);
			albumFolderName = job.getFolderName();
			return toJobDto(job, true);
		} finally {
			refreshAlbumFolderDatesQuietly(albumFolderName, true);
		}
	}

	private void commitJobMedia(PhotoUploadJobFile jobFile, String relativePath, String originalFileName,
		byte[] sourceBytes, String sourceContentType, Map<String, Object> uploadMeta, boolean hasFolderPaths,
		boolean applyFolderFromToPhotos) throws Exception {
		ensureIntermediateFolders(relativePath);
		String parentFolderPath = resolveParentFolderPath(relativePath);
		Document existing = findExistingMedia(parentFolderPath, originalFileName);
		byte[] bytes = sourceBytes;
		String contentType = sourceContentType;
		String fileName = originalFileName;

		if (existing == null) {
			if (bytes == null || bytes.length == 0) {
				throw new IllegalArgumentException("Empty media bytes for " + relativePath);
			}
			if (ImageThumbnails.isAllowedImage(contentType, fileName)) {
				ImageOrientations.NormalizedImage normalized = ImageOrientations.normalize(bytes, contentType);
				bytes = normalized.bytes();
				contentType = normalized.contentType();
				if (normalized.changed() && fileName != null && !fileName.toLowerCase(Locale.ROOT).endsWith(".jpg")
					&& !fileName.toLowerCase(Locale.ROOT).endsWith(".jpeg")) {
					int dot = fileName.lastIndexOf('.');
					fileName = (dot > 0 ? fileName.substring(0, dot) : fileName) + ".jpg";
				}
			}
			if (!Objects.equals(originalFileName, fileName)) {
				existing = findExistingMedia(parentFolderPath, fileName);
			}
		}

		if (existing == null) {
			Map<String, Object> fileMeta = buildFileMeta(uploadMeta, hasFolderPaths, sourceBytes, originalFileName,
				applyFolderFromToPhotos);
			Document saved = documentService.createPhotoInFolder(parentFolderPath, fileName, bytes, contentType,
				fileMeta);
			if (ImageThumbnails.isAllowedImage(contentType, fileName)) {
				queueThumbnail(saved, bytes);
			}
			queueVideoThumbnail(saved);
			queueMovPlayback(saved);
		} else {
			mergeStaticUploadMeta(existing, uploadMeta);
		}

		if (jobFile != null && StringUtils.isNotBlank(fileName) && !fileName.equals(jobFile.getFileName())) {
			jobFile.setFileName(fileName);
			photoUploadJobFileDao.update(jobFile);
		}
	}

	public PhotoUploadJobDto getUploadJob(UUID jobId) {
		PhotoUploadJob job = photoUploadJobDao.getById(jobId);
		if (job == null) {
			throw new IllegalArgumentException("Upload job not found");
		}
		return toJobDto(job, true);
	}

	public PhotoUploadJobDto getActiveUploadJob() {
		PhotoUploadJob job = photoUploadJobDao.findLatestActive();
		return job == null ? null : toJobDto(job, true);
	}

	public PhotoUploadJobDto cancelUploadJob(UUID jobId) {
		PhotoUploadJob job = photoUploadJobDao.getById(jobId);
		if (job == null) {
			throw new IllegalArgumentException("Upload job not found");
		}
		if (job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
			return toJobDto(job, true);
		}
		List<PhotoUploadJobFile> pending = photoUploadJobFileDao.findByJobIdAndStatus(jobId,
			PhotoUploadJobFileStatus.PENDING);
		for (PhotoUploadJobFile jobFile : pending) {
			jobFile.setStatus(PhotoUploadJobFileStatus.CANCELLED);
			photoUploadJobFileDao.update(jobFile);
		}
		job.setFailedCount(job.getFailedCount() + pending.size());
		job.setStatus(PhotoUploadJobStatus.CANCELLED);
		photoUploadJobDao.update(job);
		refreshAlbumFolderDatesQuietly(job.getFolderName(), true);
		return toJobDto(job, true);
	}

	private PhotoUploadJob requireInProgressJob(UUID jobId) {
		PhotoUploadJob job = photoUploadJobDao.getById(jobId);
		if (job == null) {
			throw new IllegalArgumentException("Upload job not found");
		}
		if (job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
			throw new IllegalArgumentException("Upload job is not in progress (" + job.getStatus() + ")");
		}
		return job;
	}

	private void markJobFileUploaded(PhotoUploadJob job, PhotoUploadJobFile jobFile) {
		if (jobFile.getStatus() == PhotoUploadJobFileStatus.UPLOADED) {
			return;
		}
		// Cancel moves PENDING → CANCELLED and bumps failedCount; if the in-flight
		// put later succeeds, treat that as uploaded and unwind the failed count.
		boolean unwindFailedCount = jobFile.getStatus() == PhotoUploadJobFileStatus.FAILED
			|| jobFile.getStatus() == PhotoUploadJobFileStatus.CANCELLED;
		jobFile.setStatus(PhotoUploadJobFileStatus.UPLOADED);
		jobFile.setErrorMessage(null);
		photoUploadJobFileDao.update(jobFile);
		job.setUploadedCount(job.getUploadedCount() + 1);
		if (unwindFailedCount) {
			job.setFailedCount(Math.max(0, job.getFailedCount() - 1));
		}
	}

	private void markJobFileFailed(PhotoUploadJob job, PhotoUploadJobFile jobFile, String message) {
		if (jobFile.getStatus() == PhotoUploadJobFileStatus.UPLOADED) {
			return;
		}
		boolean wasPending = jobFile.getStatus() == PhotoUploadJobFileStatus.PENDING;
		jobFile.setStatus(PhotoUploadJobFileStatus.FAILED);
		jobFile.setErrorMessage(StringUtils.abbreviate(message, 1000));
		photoUploadJobFileDao.update(jobFile);
		if (wasPending) {
			job.setFailedCount(job.getFailedCount() + 1);
		}
	}

	/**
	 * A skipped file was already in the album, so its photo was created before this
	 * upload job. Those files are included in uploadedCount.
	 */
	private int countSkippedJobFiles(PhotoUploadJob job) {
		if (job == null || job.getId() == null || job.getCreated() == null) {
			return 0;
		}
		int skipped = 0;
		for (PhotoUploadJobFile jobFile : photoUploadJobFileDao.findByJobId(job.getId())) {
			if (jobFile.getStatus() != PhotoUploadJobFileStatus.UPLOADED) {
				continue;
			}
			Document existing = findExistingForRelativePath(jobFile.getRelativePath());
			if (existing != null && existing.getCreated() != null && existing.getCreated().isBefore(job.getCreated())) {
				skipped++;
			}
		}
		return skipped;
	}

	private void refreshJobCompletion(PhotoUploadJob job) {
		if (job.getStatus() != PhotoUploadJobStatus.IN_PROGRESS) {
			return;
		}
		if (job.getUploadedCount() + job.getFailedCount() >= job.getTotalCount()) {
			job.setStatus(job.getFailedCount() > 0 && job.getUploadedCount() == 0
				? PhotoUploadJobStatus.FAILED
				: PhotoUploadJobStatus.COMPLETED);
		}
	}

	private PhotoUploadJobDto toJobDto(PhotoUploadJob job, boolean includePendingPaths) {
		PhotoUploadJobDto dto = new PhotoUploadJobDto();
		dto.setId(job.getId());
		dto.setFolderName(job.getFolderName());
		dto.setStatus(job.getStatus().name());
		dto.setMetaDataChunk(job.getMetaDataChunk());
		dto.setApplyFolderFromToPhotos(job.isApplyFolderFromToPhotos());
		dto.setTotalCount(job.getTotalCount());
		dto.setUploadedCount(job.getUploadedCount());
		dto.setFailedCount(job.getFailedCount());
		dto.setSkippedCount(countSkippedJobFiles(job));
		dto.setPendingCount(job.getPendingCount());
		int settled = job.getUploadedCount() + job.getFailedCount();
		dto.setPercentComplete(
			job.getTotalCount() <= 0 ? 100 : Math.min(100, (int) Math.round(100.0 * settled / job.getTotalCount())));
		dto.setCreated(job.getCreated());
		dto.setUpdated(job.getUpdated());
		if (includePendingPaths && job.getStatus() == PhotoUploadJobStatus.IN_PROGRESS) {
			List<String> pending = photoUploadJobFileDao
				.findByJobIdAndStatus(job.getId(), PhotoUploadJobFileStatus.PENDING).stream()
				.map(PhotoUploadJobFile::getRelativePath).toList();
			dto.setPendingRelativePaths(new ArrayList<>(pending));
		}
		return dto;
	}

	private void ensureJobFolders(List<String> relativePaths, Map<String, Object> uploadMeta) {
		Set<String> topFolders = new LinkedHashSet<>();
		for (String relativePath : relativePaths) {
			String topFolder = topLevelFolder(relativePath);
			if (topFolder != null) {
				topFolders.add(topFolder);
			}
		}
		Map<String, Object> folderMeta = uploadMeta == null || uploadMeta.isEmpty() ? null : uploadMeta;
		for (String topFolder : topFolders) {
			// Always call create — existing folders merge upload metadata
			// (person/place/name)
			// so a re-upload with tags still becomes searchable.
			documentService.createPhotosDirectory(PHOTOS_ROOT, topFolder, folderMeta);
		}
	}

	/**
	 * Picks a top-level album folder name for a new upload.
	 * <p>
	 * Camping albums: existing plain folder gets a month-year suffix and the new
	 * album gets a month-year suffix from {@code incomingMeta}.
	 * <p>
	 * Other albums ({@code Asia 2025}, {@code Thailand}, {@code Tonga Fiji}): on
	 * collision, rename the plain album to {@code - Part 1} and allocate
	 * {@code - Part 2}, {@code - Part 3}, …
	 */
	String allocateDisambiguatedAlbumFolder(String requested, Map<String, Object> incomingMeta) {
		String requestedName = StringUtils.trimToEmpty(requested);
		if (requestedName.isEmpty()) {
			throw new IllegalArgumentException("Album folder name is required");
		}
		String base = PhotoAlbumNaming.normalizeAlbumKey(requestedName);
		if (PhotoAlbumNaming.isCampingAlbum(base)) {
			return allocateMonthYearAlbumFolder(requestedName, base, incomingMeta);
		}
		return allocateTripYearAlbumFolder(base);
	}

	/**
	 * Part-number disambiguation: first album keeps the plain name; further uploads
	 * promote the plain folder to Part 1 and take the next free Part N. Slash and
	 * space title variants are one family; new Part names are always path-safe.
	 */
	private String allocateTripYearAlbumFolder(String tripYearBase) {
		String base = PhotoAlbumNaming.normalizeAlbumKey(tripYearBase);
		List<Document> family = listAlbumFamily(base);
		Document plain = family.stream().filter(doc -> isPlainAlbumMember(doc.getFileName(), base)).findFirst()
			.orElse(null);

		if (family.isEmpty()) {
			return uniqueTopLevelAlbumName(base);
		}

		if (plain != null) {
			String renamed = uniqueTripPartAlbumName(base, 1, plain.getId());
			if (!renamed.equals(plain.getFileName())) {
				LOGGER.info("Renaming trip album '{}' → '{}' before new upload", plain.getFileName(), renamed);
				plain.setOriginalFileName(plain.getFileName());
				plain.setFileName(renamed);
				documentService.updateDocument(plain);
			}
		}

		int nextPart = 1;
		for (Document doc : listAlbumFamily(base)) {
			Optional<Integer> part = PhotoAlbumNaming.partNumber(doc.getFileName());
			if (part.isPresent()) {
				nextPart = Math.max(nextPart, part.get() + 1);
			}
		}
		return uniqueTripPartAlbumName(base, nextPart, null);
	}

	private static boolean isPlainAlbumMember(String folderName, String normalizedBase) {
		if (StringUtils.isBlank(folderName) || PhotoAlbumNaming.hasPartSuffix(folderName)
			|| PhotoAlbumNaming.hasMonthYearSuffix(folderName)) {
			return false;
		}
		return PhotoAlbumNaming.normalizeAlbumKey(folderName).equalsIgnoreCase(normalizedBase);
	}

	/**
	 * Picks the destination album for a Google/OneDrive share import.
	 * <p>
	 * Slash-named albums (e.g. {@code Japan/Singapore/Hong Kong 2025}) always fold
	 * into their path-safe form when that exact folder exists — otherwise sanitize
	 * + Part allocation creates a second lookalike album.
	 */
	private String resolveShareImportFolder(String rawFolderName, boolean mergeIntoExisting,
		Map<String, Object> uploadMeta) {
		String raw = StringUtils.trimToEmpty(rawFolderName);
		Document exact = documentDao.getFolder(PHOTOS_ROOT, raw);
		boolean slashNamed = raw.contains("/") || raw.contains("\\");
		if (mergeIntoExisting || (exact != null && exact.isFolder() && slashNamed)) {
			if (exact != null && exact.isFolder() && slashNamed && !mergeIntoExisting) {
				LOGGER.info("Merging share import into slash-named album '{}' (path-safe fold)", raw);
			}
			return requireExistingAlbumFolder(raw);
		}
		String requestedFolder = GooglePhotosShareClient.sanitizeFolderName(raw);
		String folderName = allocateDisambiguatedAlbumFolder(requestedFolder, uploadMeta);
		documentService.createPhotosDirectory(PHOTOS_ROOT, folderName, uploadMeta);
		return folderName;
	}

	/**
	 * Resolves an existing top-level album by exact name or slash/space variant,
	 * renaming to a path-safe fileName when needed so relative paths stay flat.
	 */
	private String requireExistingAlbumFolder(String requested) {
		Document existingAlbum = findTopLevelAlbumFolder(requested);
		if (existingAlbum == null || !existingAlbum.isFolder()) {
			throw new IllegalArgumentException("Album folder not found: " + requested);
		}
		return ensurePathSafeTopLevelAlbumName(existingAlbum);
	}

	private Document findTopLevelAlbumFolder(String requested) {
		String raw = StringUtils.trimToEmpty(requested);
		if (raw.isEmpty()) {
			return null;
		}
		Document exact = documentDao.getFolder(PHOTOS_ROOT, raw);
		if (exact != null && exact.isFolder()) {
			return exact;
		}
		String pathSafe = PhotoAlbumNaming.pathSafeAlbumName(raw);
		if (!pathSafe.equals(raw)) {
			Document sanitized = documentDao.getFolder(PHOTOS_ROOT, pathSafe);
			if (sanitized != null && sanitized.isFolder()) {
				return sanitized;
			}
		}
		String key = PhotoAlbumNaming.normalizeAlbumKey(raw);
		for (Document doc : listAlbumFamily(key)) {
			if (doc.getFileName() != null
				&& PhotoAlbumNaming.pathSafeAlbumName(doc.getFileName()).equalsIgnoreCase(pathSafe)) {
				return doc;
			}
		}
		return null;
	}

	/**
	 * Album fileNames may contain {@code /} (Google titles). Those break
	 * relative-path splitting, so rename to the space form before upload. If the
	 * path-safe name already belongs to another album, import into that album
	 * instead of creating a second copy.
	 */
	private String ensurePathSafeTopLevelAlbumName(Document album) {
		String name = album.getFileName();
		if (StringUtils.isBlank(name) || (!name.contains("/") && !name.contains("\\"))) {
			return name;
		}
		String safe = PhotoAlbumNaming.pathSafeAlbumName(name);
		Document conflict = documentDao.getFolder(PHOTOS_ROOT, safe);
		if (conflict != null && conflict.isFolder() && !conflict.getId().equals(album.getId())) {
			LOGGER.info("Path-safe album '{}' already exists; using it instead of renaming '{}'", safe, name);
			return safe;
		}
		String unique = uniqueTopLevelAlbumName(safe, album.getId());
		if (!unique.equals(name)) {
			LOGGER.info("Renaming album '{}' → '{}' for path-safe upload", name, unique);
			album.setOriginalFileName(name);
			album.setFileName(unique);
			documentService.updateDocument(album);
		}
		return unique;
	}

	private String allocateMonthYearAlbumFolder(String requestedName, String base, Map<String, Object> incomingMeta) {
		String normalizedBase = PhotoAlbumNaming.normalizeAlbumKey(base);
		List<Document> family = listAlbumFamily(normalizedBase);
		Document plain = family.stream().filter(doc -> isPlainAlbumMember(doc.getFileName(), normalizedBase))
			.findFirst().orElse(null);
		boolean familyHasDatedSibling = family.stream()
			.anyMatch(doc -> !isPlainAlbumMember(doc.getFileName(), normalizedBase));

		if (plain == null && !familyHasDatedSibling && !PhotoAlbumNaming.hasMonthYearSuffix(requestedName)
			&& !PhotoAlbumNaming.hasPartSuffix(requestedName)) {
			return uniqueTopLevelAlbumName(PhotoAlbumNaming.pathSafeAlbumName(requestedName));
		}

		if (plain != null) {
			documentService.hydrateDocument(plain);
			String existingSuffix = PhotoAlbumNaming.monthYearSuffix(plain.getMetaData()).orElse("Undated");
			String renamed = uniqueTopLevelAlbumName(
				PhotoAlbumNaming.withMonthYearSuffix(normalizedBase, existingSuffix), plain.getId());
			if (!renamed.equals(plain.getFileName())) {
				LOGGER.info("Renaming album folder '{}' → '{}' before new upload", plain.getFileName(), renamed);
				plain.setOriginalFileName(plain.getFileName());
				plain.setFileName(renamed);
				documentService.updateDocument(plain);
			}
		}

		if (PhotoAlbumNaming.hasMonthYearSuffix(requestedName)) {
			return uniqueTopLevelAlbumName(PhotoAlbumNaming.pathSafeAlbumName(requestedName));
		}
		Optional<String> newSuffix = PhotoAlbumNaming.monthYearSuffix(incomingMeta);
		if (newSuffix.isEmpty()) {
			// Plain name is free after rename; keep it until media dates are stamped.
			return uniqueTopLevelAlbumName(normalizedBase);
		}
		return uniqueTopLevelAlbumName(PhotoAlbumNaming.withMonthYearSuffix(normalizedBase, newSuffix.get()));
	}

	/**
	 * After album dates are known, rename a plain Camping album so it carries a
	 * month-year suffix when related dated albums already exist. Other albums use
	 * Part numbers instead and are left alone here.
	 */
	void refineAlbumFolderNameAfterDates(String folderName) {
		if (StringUtils.isBlank(folderName) || !PhotoAlbumNaming.isCampingAlbum(folderName)
			|| PhotoAlbumNaming.hasMonthYearSuffix(folderName) || PhotoAlbumNaming.hasPartSuffix(folderName)) {
			return;
		}
		Document folder = documentDao.getFolder(PHOTOS_ROOT, folderName);
		if (folder == null || !folder.isFolder()) {
			return;
		}
		documentService.hydrateDocument(folder);
		String base = PhotoAlbumNaming.albumBaseName(folder.getFileName());
		boolean hasDatedSibling = listAlbumFamily(base).stream()
			.anyMatch(doc -> !doc.getId().equals(folder.getId()) && !base.equalsIgnoreCase(doc.getFileName()));
		if (!hasDatedSibling) {
			return;
		}
		Optional<String> suffix = PhotoAlbumNaming.monthYearSuffix(folder.getMetaData());
		if (suffix.isEmpty()) {
			return;
		}
		String renamed = uniqueTopLevelAlbumName(PhotoAlbumNaming.withMonthYearSuffix(base, suffix.get()),
			folder.getId());
		if (renamed.equals(folder.getFileName())) {
			return;
		}
		LOGGER.info("Refining album folder '{}' → '{}' after dates", folder.getFileName(), renamed);
		folder.setOriginalFileName(folder.getFileName());
		folder.setFileName(renamed);
		documentService.updateDocument(folder);
		PhotoUploadJob job = photoUploadJobDao.findLatestByFolderName(folderName);
		if (job != null && folderName.equals(job.getFolderName())) {
			job.setFolderName(renamed);
			photoUploadJobDao.update(job);
		}
	}

	private String uniqueTripPartAlbumName(String tripYearBase, int startPart, UUID ignoreId) {
		String base = PhotoAlbumNaming.normalizeAlbumKey(tripYearBase);
		int part = Math.max(1, startPart);
		for (int i = 0; i < 10_000; i++) {
			String candidate = PhotoAlbumNaming.withPartSuffix(base, part + i);
			if (!albumNameTaken(candidate, ignoreId)) {
				return candidate;
			}
		}
		return PhotoAlbumNaming.withPartSuffix(base, part) + " (" + UUID.randomUUID() + ")";
	}

	private List<Document> listAlbumFamily(String baseName) {
		String base = PhotoAlbumNaming.normalizeAlbumKey(baseName);
		List<Document> rootItems = documentDao.getAll(PHOTOS_ROOT, false);
		List<Document> family = new ArrayList<>();
		for (Document doc : rootItems) {
			if (doc != null && doc.isFolder() && PhotoAlbumNaming.sameAlbumFamily(doc.getFileName(), base)) {
				family.add(doc);
			}
		}
		return family;
	}

	private String uniqueTopLevelAlbumName(String candidate) {
		return uniqueTopLevelAlbumName(candidate, null);
	}

	private String uniqueTopLevelAlbumName(String candidate, UUID ignoreId) {
		String name = StringUtils.trimToEmpty(candidate);
		if (name.isEmpty()) {
			name = "Album";
		}
		if (!albumNameTaken(name, ignoreId)) {
			return name;
		}
		for (int i = 2; i < 10_000; i++) {
			String numbered = name + " (" + i + ")";
			if (!albumNameTaken(numbered, ignoreId)) {
				return numbered;
			}
		}
		return name + " (" + UUID.randomUUID() + ")";
	}

	private boolean albumNameTaken(String name, UUID ignoreId) {
		Document existing = documentDao.getFolder(PHOTOS_ROOT, name);
		if (existing == null || !existing.isFolder()) {
			return false;
		}
		return ignoreId == null || !ignoreId.equals(existing.getId());
	}

	/**
	 * Places every path under {@code targetFolder}. When all paths share a common
	 * top-level directory (folder upload), that segment is stripped so
	 * {@code Photos-1-001/a.jpg} → {@code Spike/a.jpg}.
	 */
	static List<String> remapPathsIntoFolder(List<String> relativePaths, String targetFolder) {
		String target = targetFolder.trim();
		String sharedTop = commonTopLevelFolder(relativePaths);
		List<String> remapped = new ArrayList<>();
		for (String relativePath : relativePaths) {
			if (StringUtils.isBlank(relativePath)) {
				continue;
			}
			String normalized = relativePath.replace('\\', '/').replaceAll("^/+", "");
			if (normalized.equals(target) || normalized.startsWith(target + "/")) {
				remapped.add(normalized);
				continue;
			}
			String rest = normalized;
			if (sharedTop != null && normalized.startsWith(sharedTop + "/")) {
				rest = normalized.substring(sharedTop.length() + 1);
			}
			if (StringUtils.isBlank(rest)) {
				continue;
			}
			remapped.add(target + "/" + rest);
		}
		return remapped.stream().distinct().toList();
	}

	private static String commonTopLevelFolder(List<String> relativePaths) {
		String shared = null;
		for (String relativePath : relativePaths) {
			String top = topLevelFolder(relativePath);
			if (top == null) {
				return null;
			}
			if (shared == null) {
				shared = top;
			} else if (!shared.equals(top)) {
				return null;
			}
		}
		return shared;
	}

	private static String deriveJobFolderName(List<String> relativePaths) {
		for (String relativePath : relativePaths) {
			String top = topLevelFolder(relativePath);
			if (top != null) {
				return top;
			}
		}
		return "photos";
	}

	private static String fileNameFromRelativePath(String relativePath) {
		if (StringUtils.isBlank(relativePath)) {
			return "file";
		}
		String normalized = relativePath.replace('\\', '/');
		int slash = normalized.lastIndexOf('/');
		return slash >= 0 ? normalized.substring(slash + 1) : normalized;
	}

	private Document findExistingForRelativePath(String relativePath) {
		String parentFolderPath = resolveParentFolderPath(relativePath);
		String fileName = fileNameFromRelativePath(relativePath);
		return findExistingMedia(parentFolderPath, fileName);
	}

	/**
	 * Create album folders once. Skip EXIF scanning when the folder already exists
	 * so re-upload batches stay under proxy idle timeouts.
	 */
	private void ensureTopLevelFolders(List<MultipartFile> files, List<String> relativePaths,
		Map<String, Object> uploadMeta) throws Exception {
		Set<String> topFolders = new LinkedHashSet<>();
		for (String relativePath : relativePaths) {
			String topFolder = topLevelFolder(relativePath);
			if (topFolder != null) {
				topFolders.add(topFolder);
			}
		}
		Map<String, Object> folderMeta = buildFolderMeta(uploadMeta, files);
		for (String topFolder : topFolders) {
			documentService.createPhotosDirectory(PHOTOS_ROOT, topFolder,
				folderMeta == null || folderMeta.isEmpty() ? null : folderMeta);
		}
	}

	private Document findExistingMedia(String parentFolderPath, String fileName) {
		if (StringUtils.isBlank(fileName)) {
			return null;
		}
		Document existing = documentDao.getFolder(parentFolderPath, fileName);
		if (existing != null && !existing.isFolder()) {
			return existing;
		}
		return null;
	}

	public PhotoSearchResultsDto listMediaInFolder(String folderPath) {
		String folder = S3Keys.toUiFolderPath(folderPath);
		if (folder == null || folder.isBlank()) {
			throw new IllegalArgumentException("Folder path is required");
		}
		if (!isUnderPhotosRoot(folder) && !PHOTOS_ROOT.equals(folder)) {
			throw new IllegalArgumentException("Folder must be under " + PHOTOS_ROOT + " (got " + folder + ")");
		}
		List<Document> candidates = documentDao.findUnderFolderPath(folder);
		documentService.hydrateDocuments(candidates);
		List<Document> media = candidates.stream().filter(doc -> !doc.isFolder()).filter(this::isMediaDocument)
			.sorted(Comparator.comparing(Document::getFileName, String.CASE_INSENSITIVE_ORDER)).toList();
		List<DocumentDto> photos = media.stream().filter(this::isImageDocument).map(this::toDto).toList();
		List<DocumentDto> videos = media.stream().filter(this::isVideoDocument).map(this::toDto).toList();
		return new PhotoSearchResultsDto(new ArrayList<>(), new ArrayList<>(photos), new ArrayList<>(videos));
	}

	public PhotoSearchResultsDto listMediaInFolder(UUID folderId) throws Exception {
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
		return listMediaInFolder(fullPath);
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

	/**
	 * Updates folder metadata (place/name/people/dates/other). Optionally stamps
	 * every photo/video in the folder with the folder From date (same rule as
	 * upload).
	 */
	public DocumentDto updateFolder(UUID folderId, String metaDataChunk, boolean applyFolderFromToPhotos)
		throws Exception {
		Document folder = requirePhotosFolder(folderId);
		Map<String, Object> metaData = parseMetaDataChunk(metaDataChunk);
		folder.setMetaData(metaData == null ? new LinkedHashMap<>() : metaData);
		Document saved = documentService.updateDocument(folder);

		if (applyFolderFromToPhotos) {
			Optional<LocalDate> folderFrom = PhotoDateMetadata.readDate(saved.getMetaData(),
				PhotoDateMetadata.DATE_FROM_KEY);
			Optional<LocalDate> folderTo = PhotoDateMetadata.readDate(saved.getMetaData(),
				PhotoDateMetadata.DATE_TO_KEY);
			Optional<LocalDate> applied = folderFrom.isPresent() ? folderFrom : folderTo;
			if (applied.isPresent()) {
				stampMediaDatesInFolder(saved, applied.get());
			}
		}

		return toDto(saved);
	}

	/**
	 * Updates place/name/people/dates/other metadata on a single photo or video.
	 */
	public DocumentDto updateMedia(UUID mediaId, String metaDataChunk) throws Exception {
		Document document = requirePhotosMedia(mediaId);
		Map<String, Object> metaData = parseMetaDataChunk(metaDataChunk);
		document.setMetaData(metaData == null ? new LinkedHashMap<>() : metaData);
		Document saved = documentService.updateDocument(document);
		refreshAlbumDatesForParent(saved.getFolderPath());
		return toDto(saved);
	}

	/**
	 * Deletes a single photo or video under the photos root, including its
	 * generated thumbnail when present.
	 */
	public void deleteMedia(UUID id) throws Exception {
		String parentFolderPath = deleteMediaRecord(id);
		refreshAlbumDatesForParent(parentFolderPath);
	}

	/**
	 * Deletes multiple photos/videos. Continues after individual failures and
	 * returns how many were removed.
	 */
	public int deleteMediaBulk(List<UUID> ids) throws Exception {
		if (ids == null || ids.isEmpty()) {
			return 0;
		}
		int deleted = 0;
		Set<String> parentFolderPaths = new LinkedHashSet<>();
		for (UUID id : ids) {
			if (id == null) {
				continue;
			}
			try {
				parentFolderPaths.add(deleteMediaRecord(id));
				deleted++;
			} catch (IllegalArgumentException e) {
				LOGGER.warn("Skipping bulk delete for {}: {}", id, e.getMessage());
			}
		}
		refreshAlbumDatesForParents(parentFolderPaths);
		return deleted;
	}

	/**
	 * Deletes one photo/video and returns its parent folder path so callers can
	 * refresh album dates after a single delete or a batch.
	 */
	private String deleteMediaRecord(UUID id) throws Exception {
		Document document = documentService.getById(id);
		if (document == null || document.isFolder()) {
			throw new IllegalArgumentException("Photo not found");
		}
		if (!isUnderPhotosRoot(document.getFolderPath())) {
			throw new IllegalArgumentException("Document is not a photo");
		}
		String parentFolderPath = document.getFolderPath();
		deleteImageDerivativesIfPresent(document);
		documentService.deleteDocument(document);
		LOGGER.info("Deleted photo media {}", id);
		return parentFolderPath;
	}

	/**
	 * Moves photos/videos into an existing top-level album, or creates the album
	 * when {@code targetFolderName} does not exist yet.
	 */
	public int moveMediaBulk(List<UUID> ids, String targetFolderName) throws Exception {
		if (ids == null || ids.isEmpty()) {
			return 0;
		}
		String requested = StringUtils.trimToNull(targetFolderName);
		if (requested == null) {
			throw new IllegalArgumentException("targetFolderName is required");
		}
		if (requested.contains("/") || requested.contains("\\")) {
			throw new IllegalArgumentException("targetFolderName must be a top-level album name");
		}
		ensurePhotosRoot();

		Document destAlbum = documentDao.getFolder(PHOTOS_ROOT, requested);
		if (destAlbum == null || !destAlbum.isFolder()) {
			destAlbum = documentService.createPhotosDirectory(PHOTOS_ROOT, requested, null);
		}
		String destParent = folderFullPath(destAlbum);
		documentService.hydrateDocument(destAlbum);
		Set<String> sourceAlbumNames = new LinkedHashSet<>();
		int moved = 0;
		for (UUID id : ids) {
			if (id == null) {
				continue;
			}
			try {
				Document document = requirePhotosMedia(id);
				String sourceParent = S3Keys.toUiFolderPath(document.getFolderPath());
				String sourceTop = topLevelAlbumNameFromParent(sourceParent);
				if (sourceTop != null) {
					sourceAlbumNames.add(sourceTop);
				}
				if (destParent.equals(sourceParent)) {
					continue;
				}
				String fileName = uniqueMediaFileNameInFolder(destParent, document.getFileName(), document.getId());
				moveMediaToFolder(document, destParent, fileName);
				renameMovedPhoto(document, destAlbum);
				moved++;
			} catch (IllegalArgumentException | IllegalStateException e) {
				LOGGER.warn("Skipping bulk move for {}: {}", id, e.getMessage());
			}
		}
		// Dates only — do not auto-rename albums during move (rename can collide with
		// sibling dated names and historically corrupted their folderPath values).
		refreshAlbumFolderDates(destAlbum.getFileName(), false);
		for (String sourceAlbum : sourceAlbumNames) {
			if (!sourceAlbum.equalsIgnoreCase(destAlbum.getFileName())) {
				refreshAlbumFolderDates(sourceAlbum, false);
			}
		}
		LOGGER.info("Moved {} photo media item(s) into album {}", moved, destAlbum.getFileName());
		return moved;
	}

	/**
	 * Keyword search matches the photo name, so a moved photo takes the destination
	 * album name and drops the name it had in the album it left.
	 */
	private void renameMovedPhoto(Document document, Document destAlbum) {
		String albumName = destAlbum.getFileName();
		if (destAlbum.getMetaData() != null && destAlbum.getMetaData().get(META_NAME_KEY) != null
			&& StringUtils.isNotBlank(String.valueOf(destAlbum.getMetaData().get(META_NAME_KEY)))) {
			albumName = String.valueOf(destAlbum.getMetaData().get(META_NAME_KEY)).trim();
		} else {
			Map<String, Object> folderMeta = destAlbum.getMetaData() == null
				? new LinkedHashMap<>()
				: new LinkedHashMap<>(destAlbum.getMetaData());
			folderMeta.put(META_NAME_KEY, albumName);
			destAlbum.setMetaData(folderMeta);
			documentService.updateDocument(destAlbum);
		}
		documentService.hydrateDocument(document);
		Map<String, Object> metaData = document.getMetaData() == null
			? new LinkedHashMap<>()
			: new LinkedHashMap<>(document.getMetaData());
		metaData.put(META_NAME_KEY, albumName);
		document.setMetaData(metaData);
		documentService.updateDocument(document);
	}

	private void refreshAlbumDatesForParent(String parentFolderPath) {
		refreshAlbumDatesForParents(parentFolderPath == null ? List.of() : List.of(parentFolderPath));
	}

	private void refreshAlbumDatesForParents(Collection<String> parentFolderPaths) {
		if (parentFolderPaths == null || parentFolderPaths.isEmpty()) {
			return;
		}
		Set<String> albums = new LinkedHashSet<>();
		for (String parentFolderPath : parentFolderPaths) {
			String album = topLevelAlbumNameFromParent(parentFolderPath);
			if (StringUtils.isNotBlank(album)) {
				albums.add(album);
			}
		}
		for (String album : albums) {
			refreshAlbumFolderDatesQuietly(album, false);
		}
	}

	private void refreshAlbumFolderDatesQuietly(String folderName, boolean refineName) {
		if (StringUtils.isBlank(folderName)) {
			return;
		}
		try {
			refreshAlbumFolderDates(folderName, refineName);
		} catch (Exception e) {
			LOGGER.warn("Failed refreshing album dates for " + folderName, e);
		}
	}

	private void clearAlbumFolderDatesIfPresent(Document folder) {
		if (folder == null) {
			return;
		}
		Map<String, Object> meta = folder.getMetaData();
		if (meta == null || meta.isEmpty()) {
			return;
		}
		if (!meta.containsKey(PhotoDateMetadata.DATE_FROM_KEY) && !meta.containsKey(PhotoDateMetadata.DATE_TO_KEY)) {
			return;
		}
		Map<String, Object> updated = new LinkedHashMap<>(meta);
		updated.remove(PhotoDateMetadata.DATE_FROM_KEY);
		updated.remove(PhotoDateMetadata.DATE_TO_KEY);
		folder.setMetaData(updated);
		documentService.updateDocument(folder);
		LOGGER.info("Cleared album dates on folder {} because no dated media remain", folder.getFileName());
	}

	private static String topLevelAlbumNameFromParent(String parentFolderPath) {
		String parent = S3Keys.toUiFolderPath(parentFolderPath);
		if (parent == null || !parent.startsWith(PHOTOS_ROOT + "/")) {
			return null;
		}
		String rest = parent.substring(PHOTOS_ROOT.length() + 1);
		int slash = rest.indexOf('/');
		return slash < 0 ? rest : rest.substring(0, slash);
	}

	private String uniqueMediaFileNameInFolder(String parentFolderPath, String fileName, UUID ignoreId) {
		String baseName = GooglePhotosShareClient.sanitizeFileName(fileName);
		if (!mediaFileNameTaken(parentFolderPath, baseName, ignoreId)) {
			return baseName;
		}
		int dot = baseName.lastIndexOf('.');
		String stem = dot > 0 ? baseName.substring(0, dot) : baseName;
		String ext = dot > 0 ? baseName.substring(dot) : "";
		for (int i = 2; i < 10_000; i++) {
			String candidate = stem + " (" + i + ")" + ext;
			if (!mediaFileNameTaken(parentFolderPath, candidate, ignoreId)) {
				return candidate;
			}
		}
		return stem + "-" + UUID.randomUUID() + ext;
	}

	private boolean mediaFileNameTaken(String parentFolderPath, String fileName, UUID ignoreId) {
		Document existing = findExistingMedia(parentFolderPath, fileName);
		if (existing == null) {
			return false;
		}
		return ignoreId == null || !ignoreId.equals(existing.getId());
	}

	private void moveMediaToFolder(Document document, String destParent, String fileName) {
		String oldKey = resolveMediaSourceKey(document);
		String oldLogicalKey = document.getFilePath();
		String oldThumb = ImageThumbnails.thumbnailKey(oldLogicalKey);
		String oldPreview = ImageThumbnails.previewKey(oldLogicalKey);
		String oldPlayback = VideoPlaybacks.isMovFileName(document.getFileName())
			? VideoPlaybacks.playbackKey(oldLogicalKey)
			: null;

		document.setFileName(fileName);
		document.setFolderPath(destParent);
		String newKey = document.getFilePath();
		s3Service.moveObject(oldKey, newKey);
		moveObjectIfPresent(oldThumb, ImageThumbnails.thumbnailKey(newKey));
		moveObjectIfPresent(oldPreview, ImageThumbnails.previewKey(newKey));
		if (oldPlayback != null) {
			moveObjectIfPresent(oldPlayback, VideoPlaybacks.playbackKey(newKey));
		}
		documentService.updateDocument(document);
	}

	private String resolveMediaSourceKey(Document document) {
		String idKey = document.getFilePath();
		if (s3Service.objectExists(idKey)) {
			return idKey;
		}
		String legacyKey = S3Keys.join(S3Keys.toBucketPrefix(document.getFolderPath()), document.getFileName());
		if (s3Service.objectExists(legacyKey)) {
			return legacyKey;
		}
		throw new IllegalStateException(
			"S3 object not found for document " + document.getId() + " (tried " + idKey + " and " + legacyKey + ")");
	}

	private void moveObjectIfPresent(String sourceKey, String destinationKey) {
		if (StringUtils.isBlank(sourceKey) || StringUtils.isBlank(destinationKey) || sourceKey.equals(destinationKey)) {
			return;
		}
		if (!s3Service.objectExists(sourceKey)) {
			return;
		}
		s3Service.moveObject(sourceKey, destinationKey);
	}

	/**
	 * Deletes a photos folder, every document under it, S3 objects (including
	 * thumbnails), and the folder itself.
	 */
	public void deleteFolder(UUID folderId) throws Exception {
		Document folder = requirePhotosFolder(folderId);
		String fullPath = folderFullPath(folder);
		List<Document> children = new ArrayList<>(documentDao.findUnderFolderPath(fullPath));
		documentService.hydrateDocuments(children);

		// Files first, then nested folders deepest-first so parents are empty when
		// removed.
		children.sort((a, b) -> {
			if (a.isFolder() != b.isFolder()) {
				return a.isFolder() ? 1 : -1;
			}
			if (a.isFolder()) {
				return Integer.compare(folderFullPath(b).length(), folderFullPath(a).length());
			}
			return 0;
		});

		s3Service.deleteAllUnderPrefix(folder.getFilePath());

		for (Document child : children) {
			if (!child.isFolder()) {
				deleteImageDerivativesIfPresent(child);
			}
			documentService.deleteDocument(child);
		}

		documentService.deleteDocument(folder);
		LOGGER.info("Deleted photo folder {} ({}) with {} children", folderId, fullPath, children.size());
	}

	private void deleteImageDerivativesIfPresent(Document document) {
		if (document == null || document.isFolder()) {
			return;
		}
		if (isImageDocument(document)) {
			deleteObjectIfPresent(ImageThumbnails.thumbnailKey(document.getFilePath()));
			deleteObjectIfPresent(ImageThumbnails.previewKey(document.getFilePath()));
		}
		if (VideoPlaybacks.isMovFileName(document.getFileName())) {
			deleteObjectIfPresent(VideoPlaybacks.playbackKey(document.getFilePath()));
		}
	}

	private void deleteObjectIfPresent(String key) {
		if (StringUtils.isBlank(key)) {
			return;
		}
		if (s3Service.objectExists(key)) {
			s3Service.deleteObject(key);
		}
	}

	private Document requirePhotosFolder(UUID folderId) throws Exception {
		Document folder = documentService.getById(folderId);
		if (folder == null) {
			throw new IllegalArgumentException("Folder not found");
		}
		if (!folder.isFolder()) {
			throw new IllegalArgumentException("Document is not a folder");
		}
		String parent = S3Keys.toUiFolderPath(folder.getFolderPath());
		if (!isUnderPhotosRoot(parent) && !PHOTOS_ROOT.equals(parent)) {
			throw new IllegalArgumentException("Folder must be under " + PHOTOS_ROOT);
		}
		return folder;
	}

	private void stampMediaDatesInFolder(Document folder, LocalDate date) {
		String fullPath = folderFullPath(folder);
		List<Document> candidates = documentDao.findUnderFolderPath(fullPath);
		documentService.hydrateDocuments(candidates);
		String iso = date.toString();
		int stamped = 0;
		for (Document document : candidates) {
			if (document.isFolder() || !isMediaDocument(document)) {
				continue;
			}
			Map<String, Object> meta = document.getMetaData() == null
				? new LinkedHashMap<>()
				: new LinkedHashMap<>(document.getMetaData());
			meta.put(PhotoDateMetadata.DATE_FROM_KEY, iso);
			meta.put(PhotoDateMetadata.DATE_TO_KEY, iso);
			document.setMetaData(meta);
			documentService.updateDocument(document);
			stamped++;
		}
		LOGGER.info("Stamped folder From date onto {} media items under {}", stamped, fullPath);
	}

	/**
	 * Opens the original photo/video bytes as an S3 stream for progressive download
	 * (avoids buffering the full object in the app JVM).
	 */
	public ResponseInputStream<GetObjectResponse> openMediaStream(Document document) {
		return s3Service.getObjectStream(document.getFilePath());
	}

	/**
	 * Stream browser playback bytes. MOV is converted to H.264 MP4 (ffmpeg) before
	 * streaming — serving the original HEVC/QuickTime file fails in Chromium.
	 */
	public ResponseInputStream<GetObjectResponse> openPlaybackStream(Document document) {
		if (!VideoPlaybacks.isMovFileName(document.getFileName())) {
			return s3Service.getObjectStream(document.getFilePath());
		}
		ensureMovPlaybackDerivative(document);
		String playbackKey = VideoPlaybacks.playbackKey(document.getFilePath());
		if (!s3Service.objectExists(playbackKey)) {
			if (!VideoPlaybacks.isFfmpegAvailable()) {
				throw new IllegalStateException(
					"MOV playback requires ffmpeg on the server (apt install ffmpeg). Original can still be downloaded.");
			}
			throw new IllegalStateException(
				"Could not convert this MOV for browser playback. Try Download, or open in Safari.");
		}
		return s3Service.getObjectStream(playbackKey);
	}

	public String getPlaybackContentType(Document document) {
		return VideoPlaybacks.PLAYBACK_CONTENT_TYPE;
	}

	private void ensureMovPlaybackDerivative(Document document) {
		if (document == null || document.getId() == null || !VideoPlaybacks.isMovFileName(document.getFileName())) {
			return;
		}
		UUID movId = document.getId();
		Object lock = movPlaybackLocks.computeIfAbsent(movId, id -> new Object());
		synchronized (lock) {
			try {
				try {
					document = documentService.getById(movId);
				} catch (Exception e) {
					LOGGER.warn("Could not reload MOV path for " + movId, e);
					return;
				}
				if (document == null) {
					return;
				}
				String playbackKey = VideoPlaybacks.playbackKey(document.getFilePath());
				if (s3Service.objectExists(playbackKey)) {
					return;
				}
				if (!VideoPlaybacks.isFfmpegAvailable()) {
					LOGGER.warn("ffmpeg not available; cannot convert MOV {} for browser playback", document.getId());
					return;
				}
				Path tempDir = null;
				try {
					tempDir = Files.createTempDirectory("mov-playback-");
					Path input = tempDir.resolve("source.mov");
					Path output = tempDir.resolve("playback.mp4");
					Files.write(input, s3Service.getObjectAsBytes(document.getFilePath()));
					if (!VideoPlaybacks.encodeBrowserMp4(input, output)) {
						LOGGER.warn("Failed to encode MOV to H.264 MP4 for playback {}", document.getId());
						return;
					}
					s3Service.putObject(playbackKey, Files.readAllBytes(output), VideoPlaybacks.PLAYBACK_CONTENT_TYPE);
					LOGGER.info("Cached MOV H.264 playback MP4 for {}", document.getId());
				} catch (Exception e) {
					LOGGER.warn("Failed to create MOV playback derivative for " + document.getId(), e);
				} finally {
					cleanupTempDir(tempDir);
				}
			} finally {
				movPlaybackLocks.remove(movId, lock);
			}
		}
	}

	private static void cleanupTempDir(Path tempDir) {
		if (tempDir == null) {
			return;
		}
		try {
			Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (Exception ignored) {
					// best-effort cleanup
				}
			});
		} catch (Exception ignored) {
			// best-effort cleanup
		}
	}

	public Document requirePhotosMedia(UUID id) throws Exception {
		Document document = documentService.getById(id);
		if (document == null || document.isFolder()) {
			throw new IllegalArgumentException("Photo not found");
		}
		if (!isUnderPhotosRoot(document.getFolderPath())) {
			throw new IllegalArgumentException("Document is not a photo");
		}
		if (!isMediaDocument(document)) {
			throw new IllegalArgumentException("Document is not a photo or video");
		}
		return document;
	}

	public String getMediaContentType(Document document) {
		return contentTypeForFileName(document.getFileName());
	}

	public byte[] getThumbnailBytes(UUID id) throws Exception {
		Document document = requirePhotosMedia(id);
		String originalKey = document.getFilePath();
		String thumbKey = ImageThumbnails.thumbnailKey(originalKey);
		if (s3Service.objectExists(thumbKey)) {
			return s3Service.getObjectAsBytes(thumbKey);
		}
		if (isVideoDocument(document)) {
			ensureVideoThumbnailDerivative(document);
			if (s3Service.objectExists(thumbKey)) {
				return s3Service.getObjectAsBytes(thumbKey);
			}
			throw new IllegalArgumentException("Video thumbnail not available yet");
		}
		byte[] original = s3Service.getObjectAsBytes(originalKey);
		cacheMissingDerivatives(id, originalKey, original);
		if (s3Service.objectExists(thumbKey)) {
			return s3Service.getObjectAsBytes(thumbKey);
		}
		Optional<byte[]> generated = ImageThumbnails.createJpegThumbnail(original);
		return generated.orElse(original);
	}

	/**
	 * Rotate the stored photo and rebuild its thumbnail and preview. The saved
	 * photo replaces the current one, so a JPEG is written at the same high quality
	 * used when straightening uploads.
	 */
	public DocumentDto rotateMedia(UUID mediaId, int degrees) throws Exception {
		if (Math.floorMod(degrees, 90) != 0 || degrees == 0 || Math.floorMod(degrees, 360) == 0) {
			throw new IllegalArgumentException("Degrees must be 90, -90 or 180");
		}
		Document document = requirePhotosImage(mediaId);
		String sourceKey = resolveMediaSourceKey(document);
		byte[] rotated = ImageOrientations.rotate(s3Service.getObjectAsBytes(sourceKey),
			Math.floorMod(degrees, 360) / 90);
		s3Service.putObject(document.getFilePath(), rotated, ImageThumbnails.THUMB_CONTENT_TYPE);
		deleteImageDerivativesIfPresent(document);
		storeImageDerivatives(mediaId, document.getFilePath(), rotated);
		if (!sourceKey.equals(document.getFilePath())) {
			deleteObjectIfPresent(sourceKey);
		}
		LOGGER.info("Rotated photo {} by {} degrees", mediaId, degrees);
		return toDto(document);
	}

	/**
	 * Screen-sized JPEG for viewing. Avoids downloading multi‑MB camera originals
	 * just to display a photo.
	 */
	public byte[] getPreviewBytes(UUID id) throws Exception {
		Document document = requirePhotosImage(id);
		String originalKey = document.getFilePath();
		String previewKey = ImageThumbnails.previewKey(originalKey);
		if (s3Service.objectExists(previewKey)) {
			return s3Service.getObjectAsBytes(previewKey);
		}
		byte[] original = s3Service.getObjectAsBytes(originalKey);
		cacheMissingDerivatives(id, originalKey, original);
		if (s3Service.objectExists(previewKey)) {
			return s3Service.getObjectAsBytes(previewKey);
		}
		Optional<byte[]> generated = ImageThumbnails.createJpegPreview(original);
		return generated.orElse(original);
	}

	public String getThumbnailContentType(UUID id) throws Exception {
		requirePhotosMedia(id);
		return ImageThumbnails.THUMB_CONTENT_TYPE;
	}

	public String getPreviewContentType(UUID id) throws Exception {
		requirePhotosImage(id);
		return ImageThumbnails.PREVIEW_CONTENT_TYPE;
	}

	private Document requirePhotosImage(UUID id) throws Exception {
		Document document = requirePhotosMedia(id);
		if (isVideoDocument(document)) {
			throw new IllegalArgumentException("Videos do not have image previews");
		}
		if (!isImageDocument(document)) {
			throw new IllegalArgumentException("Document is not a photo");
		}
		return document;
	}

	private void cacheMissingDerivatives(UUID id, String originalKey, byte[] original) {
		try {
			String thumbKey = ImageThumbnails.thumbnailKey(originalKey);
			if (!s3Service.objectExists(thumbKey)) {
				Optional<byte[]> thumb = ImageThumbnails.createJpegThumbnail(original);
				if (thumb.isPresent()) {
					s3Service.putObject(thumbKey, thumb.get(), ImageThumbnails.THUMB_CONTENT_TYPE);
				}
			}
			String previewKey = ImageThumbnails.previewKey(originalKey);
			if (!s3Service.objectExists(previewKey)) {
				Optional<byte[]> preview = ImageThumbnails.createJpegPreview(original);
				if (preview.isPresent()) {
					s3Service.putObject(previewKey, preview.get(), ImageThumbnails.PREVIEW_CONTENT_TYPE);
				}
			}
		} catch (Exception e) {
			LOGGER.warn("Failed to cache image derivatives for photo " + id, e);
		}
	}

	private void queueThumbnail(Document saved, byte[] imageBytes) {
		if (saved == null || saved.getId() == null || imageBytes == null || imageBytes.length == 0) {
			return;
		}
		String filePath = saved.getFilePath();
		UUID id = saved.getId();
		thumbnailExecutor.execute(() -> storeImageDerivatives(id, filePath, imageBytes));
	}

	private void queueVideoThumbnail(Document saved) {
		if (saved == null || saved.getId() == null || !isVideoDocument(saved)) {
			return;
		}
		thumbnailExecutor.execute(() -> ensureVideoThumbnailDerivative(saved));
	}

	private void queueMovPlayback(Document saved) {
		if (saved == null || saved.getId() == null || !VideoPlaybacks.isMovFileName(saved.getFileName())) {
			return;
		}
		thumbnailExecutor.execute(() -> ensureMovPlaybackDerivative(saved));
	}

	private void ensureVideoThumbnailDerivative(Document document) {
		if (document == null || document.getId() == null || !isVideoDocument(document)) {
			return;
		}
		UUID videoId = document.getId();
		Object lock = videoThumbnailLocks.computeIfAbsent(videoId, id -> new Object());
		synchronized (lock) {
			try {
				try {
					document = documentService.getById(videoId);
				} catch (Exception e) {
					LOGGER.warn("Could not reload video path for " + videoId, e);
					return;
				}
				if (document == null) {
					return;
				}
				String thumbKey = ImageThumbnails.thumbnailKey(document.getFilePath());
				if (s3Service.objectExists(thumbKey)) {
					return;
				}
				if (!VideoPlaybacks.isFfmpegAvailable()) {
					LOGGER.warn("ffmpeg not available; cannot extract thumbnail for video {}", document.getId());
					return;
				}
				Path tempDir = null;
				try {
					tempDir = Files.createTempDirectory("video-thumb-");
					String extension = extensionOfFileName(document.getFileName());
					Path input = tempDir.resolve("source." + (extension != null ? extension : "mp4"));
					Path output = tempDir.resolve("thumb.jpg");
					Files.write(input, s3Service.getObjectAsBytes(document.getFilePath()));
					if (!VideoPlaybacks.extractJpegThumbnail(input, output, ImageThumbnails.MAX_EDGE_PX)) {
						LOGGER.warn("Failed to extract JPEG thumbnail for video {}", document.getId());
						return;
					}
					s3Service.putObject(thumbKey, Files.readAllBytes(output), ImageThumbnails.THUMB_CONTENT_TYPE);
					LOGGER.info("Cached video thumbnail for {}", document.getId());
				} catch (Exception e) {
					LOGGER.warn("Failed to create video thumbnail for " + document.getId(), e);
				} finally {
					cleanupTempDir(tempDir);
				}
			} finally {
				videoThumbnailLocks.remove(videoId, lock);
			}
		}
	}

	private static String extensionOfFileName(String fileName) {
		if (fileName == null) {
			return null;
		}
		int dot = fileName.lastIndexOf('.');
		if (dot < 0 || dot == fileName.length() - 1) {
			return null;
		}
		return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
	}

	private void storeImageDerivatives(UUID id, String filePath, byte[] imageBytes) {
		try {
			String currentPath = currentMediaFilePath(id, filePath);
			Optional<byte[]> thumb = ImageThumbnails.createJpegThumbnail(imageBytes);
			if (thumb.isPresent()) {
				s3Service.putObject(ImageThumbnails.thumbnailKey(currentPath), thumb.get(),
					ImageThumbnails.THUMB_CONTENT_TYPE);
			} else {
				LOGGER.info("No thumbnail generated for photo {}", id);
			}
			Optional<byte[]> preview = ImageThumbnails.createJpegPreview(imageBytes);
			if (preview.isPresent()) {
				s3Service.putObject(ImageThumbnails.previewKey(currentPath), preview.get(),
					ImageThumbnails.PREVIEW_CONTENT_TYPE);
			} else {
				LOGGER.info("No preview generated for photo {}", id);
			}
		} catch (Exception e) {
			LOGGER.warn("Failed to create image derivatives for photo " + id, e);
		}
	}

	/**
	 * Album folders can be renamed while thumbnail jobs are still queued. Always
	 * write derivatives beside the photo's current path.
	 */
	private String currentMediaFilePath(UUID id, String fallbackPath) {
		if (id == null) {
			return fallbackPath;
		}
		try {
			Document current = documentService.getById(id);
			if (current != null && StringUtils.isNotBlank(current.getFilePath())) {
				return current.getFilePath();
			}
		} catch (Exception e) {
			LOGGER.warn("Could not reload photo path for " + id, e);
		}
		return fallbackPath;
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

	private void validateMedia(MultipartFile file) {
		if (!ImageThumbnails.isAllowedMedia(file.getContentType(), file.getOriginalFilename())) {
			throw new IllegalArgumentException(
				"Only JPEG, PNG, WebP photos and MP4/MOV videos are supported: " + file.getOriginalFilename());
		}
	}

	/**
	 * Folder metadata from the upload form, with From/To filled from EXIF capture
	 * dates when the form omitted them. Reads raw upload bytes only — no
	 * orientation normalize — so first-batch folder creation stays cheap.
	 */
	private Map<String, Object> buildFolderMeta(Map<String, Object> uploadMeta, List<MultipartFile> files)
		throws Exception {
		Map<String, Object> folderMeta = new LinkedHashMap<>();
		if (uploadMeta != null) {
			folderMeta.putAll(uploadMeta);
		}
		boolean formHasDates = folderMeta.containsKey(PhotoDateMetadata.DATE_FROM_KEY)
			|| folderMeta.containsKey(PhotoDateMetadata.DATE_TO_KEY);
		if (!formHasDates && files != null) {
			LocalDate earliest = null;
			LocalDate latest = null;
			for (MultipartFile file : files) {
				if (file == null || file.isEmpty()) {
					continue;
				}
				Optional<LocalDate> capture = ImageCaptureDates.readCaptureDate(file.getBytes());
				if (capture.isEmpty()) {
					continue;
				}
				LocalDate date = capture.get();
				if (earliest == null || date.isBefore(earliest)) {
					earliest = date;
				}
				if (latest == null || date.isAfter(latest)) {
					latest = date;
				}
			}
			if (earliest != null) {
				folderMeta.put(PhotoDateMetadata.DATE_FROM_KEY, earliest.toString());
				folderMeta.put(PhotoDateMetadata.DATE_TO_KEY, latest.toString());
			}
		}
		return folderMeta.isEmpty() ? null : folderMeta;
	}

	/**
	 * Merges place/name/people (and other non-date upload fields) onto an existing
	 * photo/folder document so re-uploads with tags become searchable.
	 */
	private void mergeStaticUploadMeta(Document document, Map<String, Object> uploadMeta) {
		if (document == null || uploadMeta == null || uploadMeta.isEmpty()) {
			return;
		}
		documentService.hydrateDocument(document);
		Map<String, Object> merged = document.getMetaData() == null
			? new LinkedHashMap<>()
			: new LinkedHashMap<>(document.getMetaData());
		boolean changed = false;
		for (Map.Entry<String, Object> entry : uploadMeta.entrySet()) {
			String key = entry.getKey();
			if (PhotoDateMetadata.DATE_FROM_KEY.equals(key) || PhotoDateMetadata.DATE_TO_KEY.equals(key)) {
				continue;
			}
			Object value = entry.getValue();
			if (value == null) {
				continue;
			}
			Object previous = merged.put(key, value);
			if (!Objects.equals(previous, value)) {
				changed = true;
			}
		}
		if (!changed) {
			return;
		}
		document.setMetaData(merged);
		documentService.updateDocument(document);
	}

	/**
	 * Photos get place/name/people (and other non-date form fields) from the
	 * upload. Folder uploads also keep those on the folder. When the user changes
	 * folder From/To, each photo is stamped with that From day; otherwise each
	 * photo keeps its own capture date from EXIF or a camera-style file name.
	 */
	private Map<String, Object> buildFileMeta(Map<String, Object> uploadMeta, boolean hasFolderPaths, byte[] bytes,
		String fileName, boolean applyFolderFromToPhotos) {
		Map<String, Object> fileMeta = new LinkedHashMap<>();
		if (uploadMeta != null && !uploadMeta.isEmpty()) {
			if (!hasFolderPaths) {
				fileMeta.putAll(uploadMeta);
			} else {
				for (Map.Entry<String, Object> entry : uploadMeta.entrySet()) {
					String key = entry.getKey();
					if (PhotoDateMetadata.DATE_FROM_KEY.equals(key) || PhotoDateMetadata.DATE_TO_KEY.equals(key)) {
						continue;
					}
					fileMeta.put(key, entry.getValue());
				}
			}
		}

		if (hasFolderPaths && applyFolderFromToPhotos) {
			Optional<LocalDate> folderFrom = PhotoDateMetadata.readDate(uploadMeta, PhotoDateMetadata.DATE_FROM_KEY);
			Optional<LocalDate> folderTo = PhotoDateMetadata.readDate(uploadMeta, PhotoDateMetadata.DATE_TO_KEY);
			Optional<LocalDate> applied = folderFrom.isPresent() ? folderFrom : folderTo;
			if (applied.isPresent()) {
				String iso = applied.get().toString();
				fileMeta.put(PhotoDateMetadata.DATE_FROM_KEY, iso);
				fileMeta.put(PhotoDateMetadata.DATE_TO_KEY, iso);
				return fileMeta;
			}
		}

		boolean formHasDates = fileMeta.containsKey(PhotoDateMetadata.DATE_FROM_KEY)
			|| fileMeta.containsKey(PhotoDateMetadata.DATE_TO_KEY);
		Optional<LocalDate> capture = ImageCaptureDates.readCaptureDate(bytes, fileName);
		if (capture.isPresent() && (hasFolderPaths || !formHasDates)) {
			String iso = capture.get().toString();
			fileMeta.put(PhotoDateMetadata.DATE_FROM_KEY, iso);
			fileMeta.put(PhotoDateMetadata.DATE_TO_KEY, iso);
		} else if (hasFolderPaths) {
			// Folder uploads must never keep an album From–To range on the photo.
			fileMeta.remove(PhotoDateMetadata.DATE_FROM_KEY);
			fileMeta.remove(PhotoDateMetadata.DATE_TO_KEY);
		}

		return fileMeta.isEmpty() ? null : fileMeta;
	}

	private List<Document> filterMatches(List<Document> candidates, SearchParamsDto searchParamsDto,
		LocalDate searchFrom, LocalDate searchTo, Map<String, AlbumDateRange> albumDates,
		Set<String> albumsMatchingKeywords, Set<String> albumsMatchingMeta) {
		String keywords = searchParamsDto.getKeyWords();
		Map<String, Object> metaCriteria = parseMetaDataChunk(searchParamsDto.getMetaDataChunk());
		if (metaCriteria != null) {
			metaCriteria.remove(PhotoDateMetadata.DATE_FROM_KEY);
			metaCriteria.remove(PhotoDateMetadata.DATE_TO_KEY);
		}
		boolean hasDateFilter = searchFrom != null || searchTo != null;
		Set<String> fileTypes = normalizeFileTypes(searchParamsDto.getFileTypes());
		boolean hasTypeFilter = !fileTypes.isEmpty();
		List<Document> matched = new ArrayList<>();
		for (Document document : candidates) {
			if (!StringUtils.isBlank(keywords)
				&& !documentMatchesKeywords(document, keywords, albumsMatchingKeywords)) {
				continue;
			}
			if (metaCriteria != null && !metaCriteria.isEmpty()
				&& !documentMatchesMetadata(document, metaCriteria, albumsMatchingMeta)) {
				continue;
			}
			if (hasDateFilter && !documentMatchesDate(document, searchFrom, searchTo, albumDates)) {
				continue;
			}
			if (hasTypeFilter && (document.isFolder() || !fileTypeMatches(document.getFileName(), fileTypes))) {
				continue;
			}
			matched.add(document);
		}
		return matched;
	}

	/**
	 * Album folder paths where at least one contained media item matches keywords
	 * (so searching "Spike" finds the album even when only photos are tagged).
	 */
	private Set<String> albumPathsMatchingKeywords(List<Document> documents, String keywords) {
		Set<String> paths = new HashSet<>();
		if (documents == null || StringUtils.isBlank(keywords)) {
			return paths;
		}
		for (Document document : documents) {
			if (document == null || document.isFolder() || !isMediaDocument(document)) {
				continue;
			}
			if (!keywordsMatch(document, keywords)) {
				continue;
			}
			String parent = S3Keys.toUiFolderPath(document.getFolderPath());
			if (parent == null || !isUnderPhotosRoot(parent) || PHOTOS_ROOT.equals(parent)) {
				continue;
			}
			paths.addAll(albumAncestors(parent));
		}
		return paths;
	}

	/**
	 * Album folder paths where at least one contained media item matches place /
	 * name / person criteria.
	 */
	private Set<String> albumPathsMatchingMetadata(List<Document> documents, Map<String, Object> criteria) {
		Set<String> paths = new HashSet<>();
		if (documents == null || criteria == null || criteria.isEmpty()) {
			return paths;
		}
		for (Document document : documents) {
			if (document == null || document.isFolder() || !isMediaDocument(document)) {
				continue;
			}
			if (!metadataMatches(document.getMetaData(), criteria)) {
				continue;
			}
			String parent = S3Keys.toUiFolderPath(document.getFolderPath());
			if (parent == null || !isUnderPhotosRoot(parent) || PHOTOS_ROOT.equals(parent)) {
				continue;
			}
			paths.addAll(albumAncestors(parent));
		}
		return paths;
	}

	private boolean documentMatchesKeywords(Document document, String keywords, Set<String> albumsMatchingKeywords) {
		if (keywordsMatch(document, keywords)) {
			return true;
		}
		return document.isFolder() && albumsMatchingKeywords != null
			&& albumsMatchingKeywords.contains(folderFullPath(document));
	}

	private boolean documentMatchesMetadata(Document document, Map<String, Object> criteria,
		Set<String> albumsMatchingMeta) {
		if (metadataMatches(document.getMetaData(), criteria)) {
			return true;
		}
		return document.isFolder() && albumsMatchingMeta != null
			&& albumsMatchingMeta.contains(folderFullPath(document));
	}

	private boolean documentMatchesDate(Document document, LocalDate searchFrom, LocalDate searchTo,
		Map<String, AlbumDateRange> albumDates) {
		// Effective album span = folder dateFrom/dateTo unioned with contained media
		// dates. Never use document.created — migrated albums share a recent created
		// stamp and would match every modern date search.
		LocalDate[] folderRange = PhotoDateMetadata.readDateRange(document.getMetaData()).orElse(null);
		LocalDate[] mediaRange = null;
		if (document.isFolder() && albumDates != null) {
			AlbumDateRange covered = albumDates.get(folderFullPath(document));
			if (covered != null) {
				mediaRange = new LocalDate[]{covered.from(), covered.to()};
			}
		}
		Optional<LocalDate[]> effective = PhotoDateMetadata.unionRanges(folderRange, mediaRange);
		if (effective.isEmpty()) {
			return false;
		}
		return PhotoDateMetadata.rangeOverlaps(effective.get()[0], effective.get()[1], searchFrom, searchTo);
	}

	/**
	 * Min/max capture dates of media under each album folder path (UI path). Used
	 * so folders without their own dateFrom/dateTo still sort and match date search
	 * based on the photos inside.
	 */
	private Map<String, AlbumDateRange> albumDateCoverage(List<Document> documents) {
		Map<String, LocalDate> mins = new HashMap<>();
		Map<String, LocalDate> maxs = new HashMap<>();
		if (documents == null) {
			return Map.of();
		}
		for (Document document : documents) {
			if (document == null || document.isFolder() || !isMediaDocument(document)) {
				continue;
			}
			Optional<LocalDate[]> range = PhotoDateMetadata.readDateRange(document.getMetaData());
			if (range.isEmpty()) {
				continue;
			}
			LocalDate start = range.get()[0];
			LocalDate end = range.get()[1];
			String parent = S3Keys.toUiFolderPath(document.getFolderPath());
			if (parent == null || !isUnderPhotosRoot(parent) || PHOTOS_ROOT.equals(parent)) {
				continue;
			}
			for (String ancestor : albumAncestors(parent)) {
				mins.merge(ancestor, start, (a, b) -> a.isBefore(b) ? a : b);
				maxs.merge(ancestor, end, (a, b) -> a.isAfter(b) ? a : b);
			}
		}
		Map<String, AlbumDateRange> coverage = new HashMap<>();
		for (String path : mins.keySet()) {
			coverage.put(path, new AlbumDateRange(mins.get(path), maxs.get(path)));
		}
		return coverage;
	}

	/**
	 * Album folder path and each parent down to (but not including) the photos
	 * root.
	 */
	private static List<String> albumAncestors(String folderPath) {
		List<String> ancestors = new ArrayList<>();
		String current = S3Keys.toUiFolderPath(folderPath);
		while (current != null && isUnderPhotosRoot(current) && !PHOTOS_ROOT.equals(current)) {
			ancestors.add(current);
			int slash = current.lastIndexOf('/');
			if (slash <= 0) {
				break;
			}
			current = current.substring(0, slash);
		}
		return ancestors;
	}

	/**
	 * Set the top-level album folder's dateFrom/dateTo from contained media so the
	 * folder timeline matches photos inside (including after move/delete shrinks
	 * the range).
	 */
	private void refreshAlbumFolderDates(String topFolderName) {
		refreshAlbumFolderDates(topFolderName, true);
	}

	private void refreshAlbumFolderDates(String topFolderName, boolean refineName) {
		if (StringUtils.isBlank(topFolderName) || "photos".equals(topFolderName)) {
			return;
		}
		Document folder = documentDao.getFolder(PHOTOS_ROOT, topFolderName);
		if (folder == null || !folder.isFolder()) {
			return;
		}
		documentService.hydrateDocument(folder);
		List<Document> under = documentDao.findUnderFolderPath(folderFullPath(folder));
		documentService.hydrateDocuments(under);
		AlbumDateRange covered = albumDateCoverage(under).get(folderFullPath(folder));
		if (covered == null || (covered.from() == null && covered.to() == null)) {
			clearAlbumFolderDatesIfPresent(folder);
			if (refineName) {
				refineAlbumFolderNameAfterDatesIfIdle(topFolderName);
			}
			return;
		}
		LocalDate from = covered.from();
		LocalDate to = covered.to();
		LocalDate[] existing = PhotoDateMetadata.readDateRange(folder.getMetaData()).orElse(null);
		if (existing == null || !from.equals(existing[0]) || !to.equals(existing[1])) {
			Map<String, Object> meta = folder.getMetaData() == null
				? new LinkedHashMap<>()
				: new LinkedHashMap<>(folder.getMetaData());
			meta.put(PhotoDateMetadata.DATE_FROM_KEY, from.toString());
			meta.put(PhotoDateMetadata.DATE_TO_KEY, to.toString());
			folder.setMetaData(meta);
			documentService.updateDocument(folder);
			LOGGER.info("Stamped album dates on folder {} from {} to {}", topFolderName, from, to);
		}
		if (refineName) {
			refineAlbumFolderNameAfterDatesIfIdle(topFolderName);
		}
	}

	/**
	 * Month-year rename must wait until the upload job finishes. Renaming
	 * mid-import leaves later files writing to the old path and recreates a plain
	 * folder.
	 */
	private void refineAlbumFolderNameAfterDatesIfIdle(String folderName) {
		if (photoUploadJobDao.hasInProgressForFolder(folderName)) {
			LOGGER.info("Deferring album rename for '{}' until the upload job finishes", folderName);
			return;
		}
		refineAlbumFolderNameAfterDates(folderName);
	}

	private record AlbumDateRange(LocalDate from, LocalDate to) {
	}

	private static Set<String> normalizeFileTypes(List<String> rawTypes) {
		Set<String> types = new HashSet<>();
		if (rawTypes == null) {
			return types;
		}
		for (String raw : rawTypes) {
			if (StringUtils.isBlank(raw)) {
				continue;
			}
			String type = raw.trim().toLowerCase(Locale.ROOT);
			if (type.startsWith(".")) {
				type = type.substring(1);
			}
			if ("jpg".equals(type) || "jpeg".equals(type)) {
				types.add("jpg");
				types.add("jpeg");
			} else {
				types.add(type);
			}
		}
		return types;
	}

	private static boolean fileTypeMatches(String fileName, Set<String> fileTypes) {
		if (fileName == null || fileTypes.isEmpty()) {
			return false;
		}
		int dot = fileName.lastIndexOf('.');
		if (dot < 0 || dot == fileName.length() - 1) {
			return false;
		}
		String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
		return fileTypes.contains(extension);
	}

	/**
	 * Keywords match fileName, display name ({@code name}), places, or people —
	 * case-insensitive substring on any of those.
	 */
	private boolean keywordsMatch(Document document, String keywords) {
		String needle = keywords.toLowerCase(Locale.ROOT);
		if (document.getFileName() != null && document.getFileName().toLowerCase(Locale.ROOT).contains(needle)) {
			return true;
		}
		Map<String, Object> metaData = document.getMetaData();
		if (metaData == null || metaData.isEmpty()) {
			return false;
		}
		for (String key : KEYWORD_META_KEYS) {
			if (metaValueContains(metaData.get(key), needle)) {
				return true;
			}
		}
		return false;
	}

	private boolean metaValueContains(Object value, String needle) {
		if (value == null) {
			return false;
		}
		if (value instanceof Collection<?> list) {
			for (Object item : list) {
				if (item != null && String.valueOf(item).toLowerCase(Locale.ROOT).contains(needle)) {
					return true;
				}
			}
			return false;
		}
		return String.valueOf(value).toLowerCase(Locale.ROOT).contains(needle);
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

	/**
	 * Sets {@code photoCount}/{@code videoCount} on folder DTOs from media under
	 * each folder path (including nested subfolders).
	 */
	private void attachFolderMediaCounts(List<DocumentDto> folderDtos, List<Document> documents) {
		if (folderDtos == null || folderDtos.isEmpty() || documents == null || documents.isEmpty()) {
			return;
		}
		for (DocumentDto folder : folderDtos) {
			if (folder == null || !folder.getIsFolder()) {
				continue;
			}
			String fullPath = S3Keys.toUiFolderPath(folder.getFolderPath() + "/" + folder.getFileName());
			if (StringUtils.isBlank(fullPath)) {
				folder.setPhotoCount(0);
				folder.setVideoCount(0);
				continue;
			}
			int photos = 0;
			int videos = 0;
			for (Document document : documents) {
				if (document == null || document.isFolder() || !isMediaDocument(document)) {
					continue;
				}
				String parent = S3Keys.toUiFolderPath(document.getFolderPath());
				if (parent == null) {
					continue;
				}
				if (!parent.equals(fullPath) && !parent.startsWith(fullPath + "/")) {
					continue;
				}
				if (isImageDocument(document)) {
					photos++;
				} else if (isVideoDocument(document)) {
					videos++;
				}
			}
			folder.setPhotoCount(photos);
			folder.setVideoCount(videos);
		}
	}

	private boolean isImageDocument(Document document) {
		return ImageThumbnails.isAllowedImage(null, document.getFileName());
	}

	private boolean isVideoDocument(Document document) {
		return ImageThumbnails.isAllowedVideo(null, document.getFileName());
	}

	private boolean isMediaDocument(Document document) {
		return isImageDocument(document) || isVideoDocument(document);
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
		if (lower.endsWith(".mp4") || lower.endsWith(".mov")) {
			// Serve MOV as video/mp4 — Chromium rejects video/quicktime even when the
			// bitstream is H.264 that it can otherwise play.
			return "video/mp4";
		}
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
