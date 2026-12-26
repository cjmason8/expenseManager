package au.com.mason.expensemanager.dto;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class PhotoUploadJobDto {

	private UUID id;
	private String folderName;
	private String status;
	private String metaDataChunk;
	private boolean applyFolderFromToPhotos;
	private int totalCount;
	private int uploadedCount;
	private int failedCount;
	/** Files already in the album, counted in uploadedCount but not saved again. */
	private int skippedCount;
	private int pendingCount;
	private int percentComplete;
	private LocalDateTime created;
	private LocalDateTime updated;
	private List<String> pendingRelativePaths = new ArrayList<>();
}
