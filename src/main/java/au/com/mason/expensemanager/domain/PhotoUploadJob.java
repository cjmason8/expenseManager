package au.com.mason.expensemanager.domain;

import java.time.LocalDateTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(name = "photouploadjobs")
public class PhotoUploadJob {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(nullable = false)
	private String folderName;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 32)
	private PhotoUploadJobStatus status = PhotoUploadJobStatus.IN_PROGRESS;

	@Column(columnDefinition = "TEXT")
	private String metaDataChunk;

	private boolean applyFolderFromToPhotos;

	private int totalCount;
	private int uploadedCount;
	private int failedCount;

	@CreationTimestamp
	@Column(name = "created")
	private LocalDateTime created;

	@UpdateTimestamp
	@Column(name = "updated")
	private LocalDateTime updated;

	public UUID getId() {
		return id;
	}

	public void setId(UUID id) {
		this.id = id;
	}

	public String getFolderName() {
		return folderName;
	}

	public void setFolderName(String folderName) {
		this.folderName = folderName;
	}

	public PhotoUploadJobStatus getStatus() {
		return status;
	}

	public void setStatus(PhotoUploadJobStatus status) {
		this.status = status;
	}

	public String getMetaDataChunk() {
		return metaDataChunk;
	}

	public void setMetaDataChunk(String metaDataChunk) {
		this.metaDataChunk = metaDataChunk;
	}

	public boolean isApplyFolderFromToPhotos() {
		return applyFolderFromToPhotos;
	}

	public void setApplyFolderFromToPhotos(boolean applyFolderFromToPhotos) {
		this.applyFolderFromToPhotos = applyFolderFromToPhotos;
	}

	public int getTotalCount() {
		return totalCount;
	}

	public void setTotalCount(int totalCount) {
		this.totalCount = totalCount;
	}

	public int getUploadedCount() {
		return uploadedCount;
	}

	public void setUploadedCount(int uploadedCount) {
		this.uploadedCount = uploadedCount;
	}

	public int getFailedCount() {
		return failedCount;
	}

	public void setFailedCount(int failedCount) {
		this.failedCount = failedCount;
	}

	public LocalDateTime getCreated() {
		return created;
	}

	public void setCreated(LocalDateTime created) {
		this.created = created;
	}

	public LocalDateTime getUpdated() {
		return updated;
	}

	public void setUpdated(LocalDateTime updated) {
		this.updated = updated;
	}

	public int getPendingCount() {
		return Math.max(0, totalCount - uploadedCount - failedCount);
	}
}
