package au.com.mason.expensemanager.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.annotation.PostConstruct;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import au.com.mason.expensemanager.dao.DocumentDao;
import au.com.mason.expensemanager.domain.Document;
import au.com.mason.expensemanager.domain.EntityMetadataType;
import au.com.mason.expensemanager.dto.MaintenanceTotalBackfillDto;
import au.com.mason.expensemanager.dto.MaintenanceTotalBackfillDto.Status;
import au.com.mason.expensemanager.pdf.invoice.MaintenanceInvoiceTotalExtractor;
import au.com.mason.expensemanager.util.PhotoDateMetadata;
import au.com.mason.expensemanager.util.S3Keys;

@Component
public class DocumentService {

	/**
	 * Root S3 key prefix for all documents (within the configured bucket).
	 */
	@Value("${docs.location}")
	private String docsRoot;

	public static final String IP_FOLDER_PATH = "expenseManager/filofax/IPs";

	private static final Pattern MAINTENANCE_FOLDER = Pattern
		.compile("(?:^|/)IPs/[^/]+/\\d{4}-\\d{4}/(?i:Maintenance)$");

	private static final Logger LOGGER = LogManager.getLogger(DocumentService.class);

	@PostConstruct
	void normalizeDocsRoot() {
		docsRoot = S3Keys.normalize(docsRoot);
	}

	@Autowired
	private DocumentDao documentDao;

	@Autowired
	private S3Service s3Service;

	@Autowired
	private EntityMetadataService entityMetadataService;

	@Autowired
	private MaintenanceInvoiceTotalExtractor maintenanceInvoiceTotalExtractor;

	public Document updateDocument(Document document) {
		if (document.isFolder() && document.getId() != null) {
			Document existing = documentDao.getById(document.getId());
			String oldName = document.getOriginalFileName();
			if (oldName == null || oldName.isBlank()) {
				oldName = existing.getFileName();
			}
			String newName = document.getFileName();
			if (oldName != null && newName != null && !oldName.equals(newName)) {
				String parentFolderPath = existing.getFolderPath();
				String oldBucketKey = S3Keys.join(S3Keys.toBucketPrefix(parentFolderPath), oldName);
				String newBucketKey = S3Keys.join(S3Keys.toBucketPrefix(parentFolderPath), newName);
				s3Service.renamePrefix(oldBucketKey, newBucketKey);
				renameFolderPathsInDatabase(parentFolderPath, oldName, newName);
				// Avoid re-triggering rename on a later metadata-only update.
				document.setOriginalFileName(null);
			}
		}

		documentDao.update(document);
		persistMetadata(document);
		hydrateDocument(document);
		return document;
	}

	public Document createDocument(String path, String type, MultipartFile file) throws Exception {
		byte[] bytes = file.getBytes();
		String uploadType = normalizeUploadType(type);
		String parentFolderPath = resolveFolderPath(path, uploadType);

		Document document = new Document();
		String originalName = file.getOriginalFilename();
		document.setFileName(originalName);
		document.setOriginalFileName(originalName);
		document.setFolderPath(parentFolderPath);
		if (uploadType.equals("documents") || uploadType.equals("photos")) {
			setMetadata(path, document);
			if (uploadType.equals("photos")) {
				stripInheritedPhotoDates(document);
			}
		}
		if (isMaintenanceFolder(parentFolderPath)) {
			Map<String, Object> metaData = document.getMetaData() == null
				? new LinkedHashMap<>()
				: new LinkedHashMap<>(document.getMetaData());
			metaData.put(MaintenanceInvoiceTotalExtractor.TOTAL_KEY,
				maintenanceInvoiceTotalExtractor.extractTotal(bytes));
			document.setMetaData(metaData);
		}

		Document saved = documentDao.create(document);
		persistMetadata(saved);
		try {
			s3Service.putObjectWithFolders(S3Keys.toBucketPrefix(parentFolderPath), saved.getId(), bytes,
				file.getContentType());
		} catch (RuntimeException e) {
			rollbackCreatedDocument(saved);
			throw e;
		}
		saved.setOriginalFileName(originalName);
		hydrateDocument(saved);
		return saved;
	}

	private static String normalizeUploadType(String type) {
		if (type == null || type.isBlank() || "undefined".equalsIgnoreCase(type) || "null".equalsIgnoreCase(type)) {
			throw new IllegalArgumentException(
				"Document upload requires a type (expenses, incomes, donations, documents, or photos)");
		}
		return type.trim();
	}

	public Document createPhotoInFolder(String parentFolderPath, MultipartFile file, Map<String, Object> extraMetaData)
		throws Exception {
		return createPhotoInFolder(parentFolderPath, file.getOriginalFilename(), file.getBytes(), file.getContentType(),
			extraMetaData);
	}

	public Document createPhotoInFolder(String parentFolderPath, String originalFileName, byte[] bytes,
		String contentType, Map<String, Object> extraMetaData) throws Exception {
		String parent = S3Keys.toUiFolderPath(parentFolderPath);
		ensureFolderPathExists(parent);

		Document document = new Document();
		String originalName = basename(originalFileName);
		document.setFileName(originalName);
		document.setOriginalFileName(originalName);
		document.setFolderPath(parent);
		setMetadata(parent, document);
		stripInheritedPhotoDates(document);
		if (extraMetaData != null && !extraMetaData.isEmpty()) {
			Map<String, Object> metaData = document.getMetaData() == null
				? new LinkedHashMap<>()
				: new LinkedHashMap<>(document.getMetaData());
			metaData.putAll(extraMetaData);
			document.setMetaData(metaData);
		}

		Document saved = documentDao.create(document);
		persistMetadata(saved);
		try {
			s3Service.putObjectWithFolders(S3Keys.toBucketPrefix(parent), saved.getId(), bytes, contentType);
		} catch (RuntimeException e) {
			rollbackCreatedDocument(saved);
			throw e;
		}
		saved.setOriginalFileName(originalName);
		hydrateDocument(saved);
		return saved;
	}

	/**
	 * Removes a DB row (+ metadata) created before an S3 put that failed or timed
	 * out, so imports do not leave orphan documents without object bytes.
	 */
	private void rollbackCreatedDocument(Document saved) {
		if (saved == null || saved.getId() == null) {
			return;
		}
		try {
			entityMetadataService.deleteForEntity(EntityMetadataType.DOCUMENT, saved.getId().toString());
		} catch (Exception e) {
			LOGGER.warn("Failed deleting metadata while rolling back document {}", saved.getId(), e);
		}
		try {
			documentDao.deleteById(saved.getId());
		} catch (Exception e) {
			LOGGER.warn("Failed deleting document {} after S3 put failure — orphan row may remain", saved.getId(), e);
		}
	}

	public Document createPhotosDirectory(String parentFolderPath, String folderName, Map<String, Object> metaData) {
		String parent = S3Keys.toUiFolderPath(parentFolderPath);
		ensureFolderPathExists(parent);

		Document existing = documentDao.getFolder(parent, folderName);
		if (existing != null) {
			hydrateDocument(existing);
			if (metaData != null && !metaData.isEmpty()) {
				Map<String, Object> merged = existing.getMetaData() == null
					? new LinkedHashMap<>()
					: new LinkedHashMap<>(existing.getMetaData());
				mergeIncomingPhotoFolderMeta(merged, metaData);
				existing.setMetaData(merged);
				persistMetadata(existing);
				hydrateDocument(existing);
			}
			return existing;
		}

		Document directory = new Document();
		directory.setFileName(folderName);
		directory.setFolderPath(parent);
		directory.setMetaData(metaData);
		return createDirectory(directory);
	}

	/**
	 * Merge upload tags onto an existing album folder without clobbering its
	 * identity or shrinking its timeline. Dates are unioned (min from / max to); an
	 * existing {@code name} is kept; other keys are overwritten from the upload.
	 */
	private static void mergeIncomingPhotoFolderMeta(Map<String, Object> existing, Map<String, Object> incoming) {
		if (existing == null || incoming == null || incoming.isEmpty()) {
			return;
		}
		Object existingName = existing.get("name");
		for (Map.Entry<String, Object> entry : incoming.entrySet()) {
			String key = entry.getKey();
			if (key == null || entry.getValue() == null) {
				continue;
			}
			if (PhotoDateMetadata.DATE_FROM_KEY.equals(key) || PhotoDateMetadata.DATE_TO_KEY.equals(key)) {
				continue;
			}
			if ("name".equals(key) && existingName != null && !String.valueOf(existingName).isBlank()) {
				continue;
			}
			existing.put(key, entry.getValue());
		}
		unionPhotoFolderDates(existing, incoming);
	}

	private static void unionPhotoFolderDates(Map<String, Object> existing, Map<String, Object> incoming) {
		Optional<LocalDate[]> existingRange = PhotoDateMetadata.readDateRange(existing);
		Optional<LocalDate[]> incomingRange = PhotoDateMetadata.readDateRange(incoming);
		Optional<LocalDate[]> united = PhotoDateMetadata.unionRanges(existingRange.orElse(null),
			incomingRange.orElse(null));
		if (united.isEmpty()) {
			return;
		}
		existing.put(PhotoDateMetadata.DATE_FROM_KEY, united.get()[0].toString());
		existing.put(PhotoDateMetadata.DATE_TO_KEY, united.get()[1].toString());
	}

	public Document createDocumentFromEmailForExpense(byte[] file, String fileName) throws Exception {
		String parentFolderPath = "/docs/expenseManager/expenses";

		Document document = new Document();
		document.setFileName(fileName);
		document.setFolderPath(parentFolderPath);

		Document saved = documentDao.create(document);
		s3Service.putObjectWithFolders(S3Keys.toBucketPrefix(parentFolderPath), saved.getId(), file,
			"application/octet-stream");
		return saved;
	}

	public Document createDocumentFromEmailInFolder(byte[] file, String fileName, String folderPath,
		Map<String, Object> metaData) throws Exception {
		String parentFolderPath = S3Keys.toUiFolderPath(folderPath);
		ensureFolderPathExists(parentFolderPath);

		Document document = new Document();
		document.setMetaData(metaData);
		document.setFileName(fileName);
		document.setFolderPath(parentFolderPath);

		Document saved = documentDao.create(document);
		persistMetadata(saved);
		s3Service.putObjectWithFolders(S3Keys.toBucketPrefix(parentFolderPath), saved.getId(), file, "application/pdf");
		hydrateDocument(saved);
		return saved;
	}

	public Document createDocumentForRentalStatement(byte[] file, String fileName, String folderPath,
		Map<String, Object> metaData) throws Exception {
		String parentFolderPath = S3Keys
			.toUiFolderPath("/docs/expenseManager/filofax/IPs/" + folderPath.replaceFirst("^/+", ""));

		Document document = new Document();
		document.setMetaData(metaData);
		document.setFileName(fileName);
		document.setFolderPath(parentFolderPath);

		Document saved = documentDao.create(document);
		persistMetadata(saved);
		s3Service.putObjectWithFolders(S3Keys.toBucketPrefix(parentFolderPath), saved.getId(), file,
			"application/octet-stream");
		hydrateDocument(saved);
		return saved;
	}

	public void ensureFolderPathExists(String folderPath) {
		String uiPath = S3Keys.toUiFolderPath(folderPath);
		if (uiPath == null || uiPath.isBlank()) {
			return;
		}

		String relative = uiPath.startsWith("/") ? uiPath.substring(1) : uiPath;
		if (relative.isBlank()) {
			return;
		}

		String currentParent = "";
		for (String segment : relative.split("/")) {
			if (segment.isBlank()) {
				continue;
			}
			String parentForLookup = currentParent.isEmpty() ? "" : "/" + currentParent;
			if (documentDao.getFolder(parentForLookup, segment) == null) {
				String bucketParent = currentParent.isEmpty() ? "" : S3Keys.toBucketPrefix("/" + currentParent);
				s3Service.ensureFolderPrefix(S3Keys.join(bucketParent, segment));

				Document folder = new Document();
				folder.setFileName(segment);
				folder.setFolderPath(parentForLookup);
				folder.setFolder(true);
				documentDao.create(folder);
			}
			currentParent = currentParent.isEmpty() ? segment : currentParent + "/" + segment;
		}
	}

	private String resolveFolderPath(String path, String type) {
		String defaultPath = "/docs/expenseManager/" + type;
		if (path == null || path.isBlank()) {
			return defaultPath;
		}
		return S3Keys.toUiFolderPath(path);
	}

	private void setMetadata(String path, Document document) {
		if (path == null) {
			return;
		}
		String uiPath = S3Keys.toUiFolderPath(path);
		int lastSlash = uiPath.lastIndexOf('/');
		if (lastSlash < 0) {
			return;
		}
		String parentFolderPath = uiPath.substring(0, lastSlash);
		String parentFolderName = uiPath.substring(lastSlash + 1);

		Document parent = documentDao.getFolder(parentFolderPath, parentFolderName);
		if (parent == null) {
			return;
		}
		hydrateDocument(parent);
		if (parent.getMetaData() != null) {
			document.setMetaData(new LinkedHashMap<>(parent.getMetaData()));
		}
	}

	/**
	 * Album dateFrom/dateTo describe the folder timeline. Photos keep their own
	 * capture date and must not inherit that range.
	 */
	private static void stripInheritedPhotoDates(Document document) {
		if (document == null || document.getMetaData() == null || document.getMetaData().isEmpty()) {
			return;
		}
		Map<String, Object> metaData = new LinkedHashMap<>(document.getMetaData());
		metaData.remove(PhotoDateMetadata.DATE_FROM_KEY);
		metaData.remove(PhotoDateMetadata.DATE_TO_KEY);
		document.setMetaData(metaData);
	}

	public Document createDirectory(Document directory) {
		String parentPath;
		if (directory.getFolderPath().contains("root")) {
			String rel = directory.getFolderPath().replace("root", "").replaceAll("^/+", "");
			parentPath = S3Keys.toUiFolderPath("/docs/expenseManager/filofax/" + rel);
		} else {
			parentPath = S3Keys.toUiFolderPath(directory.getFolderPath());
		}

		String folderName = directory.getFileName();
		String newFolderKey = S3Keys.join(S3Keys.toBucketPrefix(parentPath), folderName);
		s3Service.ensureFolderPrefix(newFolderKey);

		int li = parentPath.lastIndexOf('/');
		String parentFolderPath = li < 0 ? "" : parentPath.substring(0, li);
		String parentFolderName = li < 0 ? parentPath : parentPath.substring(li + 1);

		Document document = new Document();
		document.setFileName(folderName);
		document.setFolderPath(parentPath);
		setMetaData(directory, parentFolderPath, parentFolderName, document);
		document.setFolder(true);

		Document saved = documentDao.create(document);
		persistMetadata(saved);
		hydrateDocument(saved);
		return saved;
	}

	private void setMetaData(Document directory, String parentFolderPath, String parentFolderName, Document document) {
		Map<String, Object> metaData = new HashMap<>();
		if (!parentFolderName.equals("filofax")) {
			Document parent = documentDao.getFolder(parentFolderPath, parentFolderName);
			if (parent != null) {
				hydrateDocument(parent);
				if (parent.getMetaData() != null) {
					metaData.putAll(parent.getMetaData());
				}
			}
		}
		if (directory.getMetaData() != null) {
			metaData.putAll(directory.getMetaData());
		}
		document.setMetaData(metaData);
	}

	public void deleteDocument(Document document) {
		if (document.isFolder()) {
			s3Service.deleteAllUnderPrefix(document.getFilePath());
			// folderPath in DB is UI-style (/docs/...); match children the same way
			documentDao.deleteDirectory(S3Keys.toUiFolderPath(document.getFolderPath() + "/" + document.getFileName()));
		} else {
			s3Service.deleteObject(document.getFilePath());
		}
		if (document.getId() != null) {
			entityMetadataService.deleteForEntity(EntityMetadataType.DOCUMENT, document.getId().toString());
		}
		documentDao.deleteById(document.getId());
	}

	public Document getById(UUID id) throws Exception {
		Document document = documentDao.getById(id);
		hydrateDocument(document);
		return document;
	}

	public List<Document> getAll(String folder, boolean includeArchived) throws Exception {
		Map<UUID, Document> uniqueDocuments = new LinkedHashMap<>();
		for (String candidateFolderPath : getFolderPathCandidates(folder)) {
			List<Document> documents = documentDao.getAll(candidateFolderPath, includeArchived);
			documents.forEach(doc -> uniqueDocuments.put(doc.getId(), doc));
		}
		List<Document> results = new ArrayList<>(uniqueDocuments.values());
		hydrateDocuments(results);
		return results;
	}

	public void hydrateDocument(Document document) {
		if (document == null || document.getId() == null) {
			return;
		}
		hydrateDocuments(List.of(document));
	}

	public void hydrateDocuments(List<Document> documents) {
		entityMetadataService.hydrateList(EntityMetadataType.DOCUMENT, documents,
			document -> document.getId() == null ? null : document.getId().toString(),
			(entity, entityMetadata, objectMap, stringMap) -> {
				entity.setEntityMetadata(entityMetadata);
				entity.setMetaData(objectMap);
			});
	}

	private void persistMetadata(Document document) {
		if (document == null || document.getId() == null) {
			return;
		}
		entityMetadataService.replace(EntityMetadataType.DOCUMENT, document.getId().toString(), document.getMetaData());
	}

	private Set<String> getFolderPathCandidates(String folder) {
		Set<String> candidates = new LinkedHashSet<>();
		if (folder == null || folder.isBlank()) {
			return candidates;
		}
		addFolderPathVariants(candidates, folder);
		addFolderPathVariants(candidates, S3Keys.toUiFolderPath(folder));
		addFolderPathVariants(candidates, S3Keys.toBucketPrefix(folder));
		return candidates;
	}

	private static void addFolderPathVariants(Set<String> candidates, String path) {
		if (path == null || path.isBlank()) {
			return;
		}
		candidates.add(path);
		if (path.endsWith("/")) {
			candidates.add(path.substring(0, path.length() - 1));
		} else {
			candidates.add(path + "/");
		}
	}

	public void moveFiles(String destinationParentFolderKey, UUID[] files) {
		String destParent = S3Keys.toUiFolderPath(destinationParentFolderKey);
		Arrays.asList(files).forEach(fileId -> {
			Document file = documentDao.getById(fileId);
			if (file.isFolder()) {
				moveFolder(file, destParent);
			} else {
				String destKey = S3Keys.join(S3Keys.toBucketPrefix(destParent), file.getId().toString());
				s3Service.moveObject(resolveSourceKey(file), destKey);
				file.setFolderPath(destParent);
				documentDao.update(file);
			}
		});
	}

	/**
	 * Files are normally stored at {@code folderPath/id}, but objects migrated from
	 * the old filesystem layout can still live at {@code folderPath/fileName}.
	 */
	private String resolveSourceKey(Document file) {
		String idKey = file.getFilePath();
		if (s3Service.objectExists(idKey)) {
			return idKey;
		}
		String legacyKey = S3Keys.join(S3Keys.toBucketPrefix(file.getFolderPath()), file.getFileName());
		if (s3Service.objectExists(legacyKey)) {
			return legacyKey;
		}
		throw new IllegalStateException(
			"S3 object not found for document " + file.getId() + " (tried " + idKey + " and " + legacyKey + ")");
	}

	private void moveFolder(Document folder, String destParent) {
		String oldPrefix = S3Keys.join(S3Keys.toBucketPrefix(folder.getFolderPath()), folder.getFileName());
		String destParentPrefix = S3Keys.toBucketPrefix(destParent);
		String newPrefix = S3Keys.join(destParentPrefix, folder.getFileName());
		if (oldPrefix.equals(newPrefix)) {
			return;
		}
		if (destParentPrefix.equals(oldPrefix) || destParentPrefix.startsWith(oldPrefix + "/")) {
			throw new IllegalArgumentException("cannot move a folder into itself or one of its subfolders");
		}
		s3Service.renamePrefix(oldPrefix, newPrefix);
		renameFolderPathsInDatabase(uiFolderFullPath(folder.getFolderPath(), folder.getFileName()),
			uiFolderFullPath(destParent, folder.getFileName()));
		folder.setFolderPath(destParent);
		documentDao.update(folder);
	}

	private void renameFolderPathsInDatabase(String parentFolderPath, String oldName, String newName) {
		renameFolderPathsInDatabase(uiFolderFullPath(parentFolderPath, oldName),
			uiFolderFullPath(parentFolderPath, newName));
	}

	private void renameFolderPathsInDatabase(String oldPath, String newPath) {
		documentDao.updateDirectoryPaths(oldPath, newPath);
		String oldBucketPath = S3Keys.toBucketPrefix(oldPath);
		String newBucketPath = S3Keys.toBucketPrefix(newPath);
		if (!oldBucketPath.equals(oldPath)) {
			documentDao.updateDirectoryPaths(oldBucketPath, newBucketPath);
		}
	}

	private static String uiFolderFullPath(String parentFolderPath, String folderName) {
		String parent = S3Keys.toUiFolderPath(parentFolderPath);
		if (parent == null || parent.isBlank()) {
			return S3Keys.toUiFolderPath("/docs/" + folderName);
		}
		return parent + "/" + folderName;
	}

	/**
	 * Moves a file object’s S3 key to
	 * {@code newParentFolderKey}/{@code document.getId()}} and updates the entity.
	 */
	public void moveDocumentToParentFolder(Document document, String newParentFolderKey) {
		String destParent = S3Keys.toUiFolderPath(newParentFolderKey);
		String destKey = S3Keys.join(S3Keys.toBucketPrefix(destParent), document.getId().toString());
		s3Service.moveObject(resolveSourceKey(document), destKey);
		document.setFolderPath(destParent);
		documentDao.update(document);
	}

	public static boolean isMaintenanceFolder(String folderPath) {
		String uiPath = S3Keys.toUiFolderPath(folderPath);
		return uiPath != null && MAINTENANCE_FOLDER.matcher(uiPath).find();
	}

	/**
	 * Sets the {@code Total} metadata on every file in an
	 * {@code IPs/{property}/{yyyy-yyyy}/Maintenance} folder that doesn't already
	 * have one, so manually entered totals are never overwritten.
	 */
	public List<MaintenanceTotalBackfillDto> backfillMaintenanceTotals(boolean dryRun) {
		List<Document> files = documentDao.getFilesInFoldersLike("%IPs/%/Maintenance%").stream()
			.filter(file -> isMaintenanceFolder(file.getFolderPath())).toList();
		hydrateDocuments(files);

		List<MaintenanceTotalBackfillDto> results = new ArrayList<>();
		for (Document file : files) {
			Map<String, Object> metaData = file.getMetaData() == null
				? new LinkedHashMap<>()
				: new LinkedHashMap<>(file.getMetaData());
			Object existing = metaData.get(MaintenanceInvoiceTotalExtractor.TOTAL_KEY);
			if (existing != null) {
				results.add(backfillResult(file, String.valueOf(existing), Status.SKIPPED_EXISTING, null));
				continue;
			}
			try {
				String total = maintenanceInvoiceTotalExtractor
					.extractTotal(s3Service.getObjectAsBytes(resolveSourceKey(file)));
				if (!dryRun) {
					metaData.put(MaintenanceInvoiceTotalExtractor.TOTAL_KEY, total);
					entityMetadataService.replace(EntityMetadataType.DOCUMENT, file.getId().toString(), metaData);
				}
				results.add(backfillResult(file, total, dryRun ? Status.WOULD_SET : Status.SET, null));
			} catch (Exception e) {
				LOGGER.warn("Maintenance total backfill failed for document " + file.getId(), e);
				results.add(backfillResult(file, null, Status.FAILED, e.getMessage()));
			}
		}
		return results;
	}

	private static MaintenanceTotalBackfillDto backfillResult(Document file, String total, Status status,
		String error) {
		return new MaintenanceTotalBackfillDto(file.getId(), file.getFolderPath(), file.getFileName(), total, status,
			error);
	}

	/** Maps UI / DB folder paths to an S3 key prefix within the bucket. */
	public String toBucketKey(String uiPathOrKey) {
		return S3Keys.toBucketPrefix(uiPathOrKey);
	}

	static String basename(String fileName) {
		if (fileName == null || fileName.isBlank()) {
			return fileName;
		}
		String normalized = fileName.replace('\\', '/');
		int slash = normalized.lastIndexOf('/');
		return slash >= 0 ? normalized.substring(slash + 1) : normalized;
	}
}
