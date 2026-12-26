package au.com.mason.expensemanager.controller;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import au.com.mason.expensemanager.domain.Document;
import au.com.mason.expensemanager.dto.DocumentDto;
import au.com.mason.expensemanager.dto.PhotoBulkDeleteDto;
import au.com.mason.expensemanager.dto.PhotoBulkMoveDto;
import au.com.mason.expensemanager.dto.PhotoGoogleShareImportDto;
import au.com.mason.expensemanager.dto.PhotoOneDriveShareImportDto;
import au.com.mason.expensemanager.dto.PhotoRotateDto;
import au.com.mason.expensemanager.dto.PhotoSearchResultsDto;
import au.com.mason.expensemanager.dto.PhotoUploadJobCreateDto;
import au.com.mason.expensemanager.dto.PhotoUploadJobDto;
import au.com.mason.expensemanager.dto.SearchParamsDto;
import au.com.mason.expensemanager.service.PhotoService;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

@RestController
public class PhotosController {

	private static final Logger LOGGER = LogManager.getLogger(PhotosController.class);

	private final PhotoService photoService;

	public PhotosController(PhotoService photoService) {
		this.photoService = photoService;
	}

	@PostMapping(value = "/photos/search", produces = "application/json", consumes = "application/json")
	PhotoSearchResultsDto search(@RequestBody SearchParamsDto searchParamsDto) throws Exception {
		LOGGER.info("entering PhotosController search");
		PhotoSearchResultsDto results = photoService.search(searchParamsDto);
		LOGGER.info("leaving PhotosController search - folders=" + results.getFolders().size() + " photos="
			+ results.getPhotos().size());
		return results;
	}

	@PostMapping(value = "/photos/upload", consumes = {"multipart/form-data"}, produces = "application/json")
	List<DocumentDto> upload(@RequestPart("files") List<MultipartFile> files,
		@RequestParam(value = "relativePaths", required = false) List<String> relativePaths,
		@RequestParam(value = "metaDataChunk", required = false) String metaDataChunk,
		@RequestParam(value = "applyFolderFromToPhotos", required = false, defaultValue = "false") boolean applyFolderFromToPhotos)
		throws Exception {
		LOGGER.info("entering PhotosController upload - files=" + (files == null ? 0 : files.size())
			+ " applyFolderFromToPhotos=" + applyFolderFromToPhotos);
		List<DocumentDto> uploaded = photoService.upload(files == null ? new ArrayList<>() : files, relativePaths,
			metaDataChunk, applyFolderFromToPhotos);
		LOGGER.info("leaving PhotosController upload - uploaded=" + uploaded.size());
		return uploaded;
	}

	@PostMapping(value = "/photos/jobs", produces = "application/json", consumes = "application/json")
	PhotoUploadJobDto createUploadJob(@RequestBody PhotoUploadJobCreateDto request) throws Exception {
		LOGGER.info("entering PhotosController createUploadJob - paths="
			+ (request == null || request.getRelativePaths() == null ? 0 : request.getRelativePaths().size()));
		PhotoUploadJobDto job = photoService.createUploadJob(request);
		LOGGER.info("leaving PhotosController createUploadJob - " + job.getId());
		return job;
	}

	@PostMapping(value = "/photos/jobs/from-google-share", produces = "application/json", consumes = "application/json")
	PhotoUploadJobDto importFromGoogleShare(@RequestBody PhotoGoogleShareImportDto request) throws Exception {
		LOGGER.info("entering PhotosController importFromGoogleShare - folder="
			+ (request == null ? null : request.getFolderName()));
		PhotoUploadJobDto job = photoService.importFromGoogleShare(request);
		LOGGER.info("leaving PhotosController importFromGoogleShare - " + job.getId());
		return job;
	}

	@PostMapping(value = "/photos/jobs/from-onedrive-share", produces = "application/json", consumes = "application/json")
	PhotoUploadJobDto importFromOneDriveShare(@RequestBody PhotoOneDriveShareImportDto request) throws Exception {
		LOGGER.info("entering PhotosController importFromOneDriveShare - folder="
			+ (request == null ? null : request.getFolderName()));
		PhotoUploadJobDto job = photoService.importFromOneDriveShare(request);
		LOGGER.info("leaving PhotosController importFromOneDriveShare - " + job.getId());
		return job;
	}

	@PostMapping(value = "/photos/jobs/{id}/files", consumes = {"multipart/form-data"}, produces = "application/json")
	PhotoUploadJobDto uploadJobFiles(@PathVariable UUID id, @RequestPart("files") List<MultipartFile> files,
		@RequestParam(value = "relativePaths", required = false) List<String> relativePaths) throws Exception {
		LOGGER.info(
			"entering PhotosController uploadJobFiles - job=" + id + " files=" + (files == null ? 0 : files.size()));
		PhotoUploadJobDto job = photoService.uploadJobFiles(id, files == null ? new ArrayList<>() : files,
			relativePaths);
		LOGGER.info("leaving PhotosController uploadJobFiles - job=" + id + " uploaded=" + job.getUploadedCount()
			+ " pending=" + job.getPendingCount());
		return job;
	}

	@GetMapping(value = "/photos/jobs/active", produces = "application/json")
	ResponseEntity<PhotoUploadJobDto> getActiveUploadJob() {
		LOGGER.info("entering PhotosController getActiveUploadJob");
		PhotoUploadJobDto job = photoService.getActiveUploadJob();
		LOGGER.info("leaving PhotosController getActiveUploadJob - " + (job == null ? "none" : job.getId()));
		if (job == null) {
			return ResponseEntity.noContent().build();
		}
		return ResponseEntity.ok(job);
	}

	@GetMapping(value = "/photos/jobs/{id}", produces = "application/json")
	PhotoUploadJobDto getUploadJob(@PathVariable UUID id) {
		LOGGER.info("entering PhotosController getUploadJob - " + id);
		PhotoUploadJobDto job = photoService.getUploadJob(id);
		LOGGER.info("leaving PhotosController getUploadJob - " + id);
		return job;
	}

	@PostMapping(value = "/photos/jobs/{id}/cancel", produces = "application/json")
	PhotoUploadJobDto cancelUploadJob(@PathVariable UUID id) {
		LOGGER.info("entering PhotosController cancelUploadJob - " + id);
		PhotoUploadJobDto job = photoService.cancelUploadJob(id);
		LOGGER.info("leaving PhotosController cancelUploadJob - " + id);
		return job;
	}

	@GetMapping(value = "/photos/albums", produces = "application/json")
	List<DocumentDto> listAlbumFolders() throws Exception {
		LOGGER.info("entering PhotosController listAlbumFolders");
		List<DocumentDto> albums = photoService.listAlbumFolders();
		LOGGER.info("leaving PhotosController listAlbumFolders - count=" + albums.size());
		return albums;
	}

	@PostMapping(value = "/photos/directories", produces = "application/json", consumes = "application/json")
	DocumentDto createDirectory(@RequestBody DocumentDto directory) throws Exception {
		LOGGER.info("entering PhotosController createDirectory - " + directory.getFileName());
		DocumentDto created = photoService.createDirectory(directory);
		LOGGER.info("leaving PhotosController createDirectory - " + created.getId());
		return created;
	}

	@GetMapping(value = "/photos/folders/{id}/photos", produces = "application/json")
	PhotoSearchResultsDto listFolderPhotos(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController listFolderPhotos - " + id);
		PhotoSearchResultsDto media = photoService.listMediaInFolder(id);
		LOGGER.info("leaving PhotosController listFolderPhotos - photos=" + media.getPhotos().size() + " videos="
			+ media.getVideos().size());
		return media;
	}

	@PutMapping(value = "/photos/folders/{id}", produces = "application/json", consumes = "application/json")
	DocumentDto updateFolder(@PathVariable UUID id, @RequestBody DocumentDto folder,
		@RequestParam(value = "applyFolderFromToPhotos", required = false, defaultValue = "false") boolean applyFolderFromToPhotos)
		throws Exception {
		LOGGER.info(
			"entering PhotosController updateFolder - " + id + " applyFolderFromToPhotos=" + applyFolderFromToPhotos);
		DocumentDto updated = photoService.updateFolder(id, folder.getMetaDataChunk(), applyFolderFromToPhotos);
		LOGGER.info("leaving PhotosController updateFolder - " + id);
		return updated;
	}

	@DeleteMapping(value = "/photos/folders/{id}", produces = "application/json")
	String deleteFolder(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController deleteFolder - " + id);
		photoService.deleteFolder(id);
		LOGGER.info("leaving PhotosController deleteFolder - " + id);
		return "{\"result\":\"ok\"}";
	}

	@PutMapping(value = "/photos/{id}", produces = "application/json", consumes = "application/json")
	DocumentDto updatePhoto(@PathVariable UUID id, @RequestBody DocumentDto photo) throws Exception {
		LOGGER.info("entering PhotosController updatePhoto - " + id);
		DocumentDto updated = photoService.updateMedia(id, photo.getMetaDataChunk());
		LOGGER.info("leaving PhotosController updatePhoto - " + id);
		return updated;
	}

	@PostMapping(value = "/photos/{id}/rotate", produces = "application/json", consumes = "application/json")
	DocumentDto rotatePhoto(@PathVariable UUID id, @RequestBody PhotoRotateDto request) throws Exception {
		int degrees = request == null ? 0 : request.getDegrees();
		LOGGER.info("entering PhotosController rotatePhoto - " + id + " degrees=" + degrees);
		DocumentDto rotated = photoService.rotateMedia(id, degrees);
		LOGGER.info("leaving PhotosController rotatePhoto - " + id);
		return rotated;
	}

	@DeleteMapping(value = "/photos/{id}", produces = "application/json")
	String deletePhoto(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController deletePhoto - " + id);
		photoService.deleteMedia(id);
		LOGGER.info("leaving PhotosController deletePhoto - " + id);
		return "{\"result\":\"ok\"}";
	}

	@PostMapping(value = "/photos/delete", produces = "application/json", consumes = "application/json")
	String deletePhotos(@RequestBody PhotoBulkDeleteDto request) throws Exception {
		List<UUID> ids = request == null || request.getIds() == null ? List.of() : request.getIds();
		LOGGER.info("entering PhotosController deletePhotos - count=" + ids.size());
		int deleted = photoService.deleteMediaBulk(ids);
		LOGGER.info("leaving PhotosController deletePhotos - deleted=" + deleted);
		return "{\"result\":\"ok\",\"deleted\":" + deleted + "}";
	}

	@PostMapping(value = "/photos/move", produces = "application/json", consumes = "application/json")
	String movePhotos(@RequestBody PhotoBulkMoveDto request) throws Exception {
		List<UUID> ids = request == null || request.getIds() == null ? List.of() : request.getIds();
		String targetFolderName = request == null ? null : request.getTargetFolderName();
		LOGGER.info("entering PhotosController movePhotos - count=" + ids.size() + ", target=" + targetFolderName);
		int moved = photoService.moveMediaBulk(ids, targetFolderName);
		LOGGER.info("leaving PhotosController movePhotos - moved=" + moved);
		return "{\"result\":\"ok\",\"moved\":" + moved + "}";
	}

	@GetMapping(value = "/photos/{id}/thumbnail")
	ResponseEntity<byte[]> thumbnail(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController thumbnail - " + id);
		byte[] body = photoService.getThumbnailBytes(id);
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.parseMediaType(photoService.getThumbnailContentType(id)));
		headers.setCacheControl("private, no-cache, must-revalidate");
		LOGGER.info("leaving PhotosController thumbnail - " + id);
		return new ResponseEntity<>(body, headers, HttpStatus.OK);
	}

	@GetMapping(value = "/photos/{id}/preview")
	ResponseEntity<byte[]> preview(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController preview - " + id);
		byte[] body = photoService.getPreviewBytes(id);
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.parseMediaType(photoService.getPreviewContentType(id)));
		headers.setCacheControl("private, no-cache, must-revalidate");
		LOGGER.info("leaving PhotosController preview - " + id + " bytes=" + body.length);
		return new ResponseEntity<>(body, headers, HttpStatus.OK);
	}

	/**
	 * Streams original photo/video bytes from S3 so the browser can start receiving
	 * data without the server buffering the whole file first.
	 */
	@GetMapping(value = "/photos/{id}/content")
	ResponseEntity<StreamingResponseBody> content(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController content - " + id);
		Document document = photoService.requirePhotosMedia(id);
		ResponseInputStream<GetObjectResponse> stream = photoService.openMediaStream(document);
		return streamMedia(document, stream, photoService.getMediaContentType(document), id, "content");
	}

	/**
	 * Browser playback stream. MOV is converted to H.264 MP4 when needed. Must
	 * return {@link StreamingResponseBody} concretely — {@code ResponseEntity<?>}
	 * breaks message conversion for {@code video/mp4}.
	 */
	@GetMapping(value = "/photos/{id}/playback")
	ResponseEntity<StreamingResponseBody> playback(@PathVariable UUID id) throws Exception {
		LOGGER.info("entering PhotosController playback - " + id);
		Document document = photoService.requirePhotosMedia(id);
		try {
			ResponseInputStream<GetObjectResponse> stream = photoService.openPlaybackStream(document);
			return streamMedia(document, stream, photoService.getPlaybackContentType(document), id, "playback");
		} catch (IllegalStateException e) {
			LOGGER.warn("playback unavailable for {}: {}", id, e.getMessage());
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), e);
		}
	}

	private ResponseEntity<StreamingResponseBody> streamMedia(Document document,
		ResponseInputStream<GetObjectResponse> stream, String contentType, UUID id, String label) {
		long contentLength = stream.response().contentLength();

		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.parseMediaType(contentType));
		headers.setCacheControl("private, no-cache, must-revalidate");
		headers.set(HttpHeaders.CONTENT_DISPOSITION,
			"inline; filename=\"" + sanitizeFileName(document.getFileName()) + "\"");
		if (contentLength >= 0) {
			headers.setContentLength(contentLength);
		}

		StreamingResponseBody body = outputStream -> {
			try (InputStream in = stream) {
				in.transferTo(outputStream);
				outputStream.flush();
			}
		};
		LOGGER.info("leaving PhotosController {} - {}", label, id);
		return new ResponseEntity<>(body, headers, HttpStatus.OK);
	}

	private static String sanitizeFileName(String fileName) {
		if (fileName == null || fileName.isBlank()) {
			return "photo";
		}
		return fileName.replace("\"", "");
	}
}
