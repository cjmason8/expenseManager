package au.com.mason.expensemanager.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "photouploadjobfiles")
public class PhotoUploadJobFile {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(nullable = false)
	private UUID jobId;

	@Column(nullable = false, length = 1024)
	private String relativePath;

	@Column(nullable = false, length = 512)
	private String fileName;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 32)
	private PhotoUploadJobFileStatus status = PhotoUploadJobFileStatus.PENDING;

	@Column(columnDefinition = "TEXT")
	private String errorMessage;

	public UUID getId() {
		return id;
	}

	public void setId(UUID id) {
		this.id = id;
	}

	public UUID getJobId() {
		return jobId;
	}

	public void setJobId(UUID jobId) {
		this.jobId = jobId;
	}

	public String getRelativePath() {
		return relativePath;
	}

	public void setRelativePath(String relativePath) {
		this.relativePath = relativePath;
	}

	public String getFileName() {
		return fileName;
	}

	public void setFileName(String fileName) {
		this.fileName = fileName;
	}

	public PhotoUploadJobFileStatus getStatus() {
		return status;
	}

	public void setStatus(PhotoUploadJobFileStatus status) {
		this.status = status;
	}

	public String getErrorMessage() {
		return errorMessage;
	}

	public void setErrorMessage(String errorMessage) {
		this.errorMessage = errorMessage;
	}
}
