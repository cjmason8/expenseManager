package au.com.mason.expensemanager.dao;

import java.util.List;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Repository;

import au.com.mason.expensemanager.domain.PhotoUploadJobFile;
import au.com.mason.expensemanager.domain.PhotoUploadJobFileStatus;

@Repository
@Transactional
public class PhotoUploadJobFileDao extends BaseDao<PhotoUploadJobFile> {

	public PhotoUploadJobFileDao(@Qualifier("entityManagerFactory") EntityManager entityManager) {
		super(PhotoUploadJobFile.class, entityManager);
	}

	public List<PhotoUploadJobFile> findByJobId(UUID jobId) {
		TypedQuery<PhotoUploadJobFile> query = entityManager.createQuery(
			"FROM PhotoUploadJobFile f WHERE f.jobId = :jobId ORDER BY f.relativePath", PhotoUploadJobFile.class);
		query.setParameter("jobId", jobId);
		return query.getResultList();
	}

	public List<PhotoUploadJobFile> findByJobIdAndStatus(UUID jobId, PhotoUploadJobFileStatus status) {
		TypedQuery<PhotoUploadJobFile> query = entityManager.createQuery(
			"FROM PhotoUploadJobFile f WHERE f.jobId = :jobId AND f.status = :status ORDER BY f.relativePath",
			PhotoUploadJobFile.class);
		query.setParameter("jobId", jobId);
		query.setParameter("status", status);
		return query.getResultList();
	}

	public PhotoUploadJobFile findByJobIdAndRelativePath(UUID jobId, String relativePath) {
		TypedQuery<PhotoUploadJobFile> query = entityManager.createQuery(
			"FROM PhotoUploadJobFile f WHERE f.jobId = :jobId AND f.relativePath = :relativePath",
			PhotoUploadJobFile.class);
		query.setParameter("jobId", jobId);
		query.setParameter("relativePath", relativePath);
		query.setMaxResults(1);
		List<PhotoUploadJobFile> results = query.getResultList();
		return results.isEmpty() ? null : results.get(0);
	}

	public long countByJobIdAndStatus(UUID jobId, PhotoUploadJobFileStatus status) {
		TypedQuery<Long> query = entityManager.createQuery(
			"SELECT COUNT(f) FROM PhotoUploadJobFile f WHERE f.jobId = :jobId AND f.status = :status", Long.class);
		query.setParameter("jobId", jobId);
		query.setParameter("status", status);
		return query.getSingleResult();
	}
}
