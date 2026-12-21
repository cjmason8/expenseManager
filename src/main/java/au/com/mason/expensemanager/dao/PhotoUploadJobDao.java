package au.com.mason.expensemanager.dao;

import java.util.List;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Repository;

import au.com.mason.expensemanager.domain.PhotoUploadJob;
import au.com.mason.expensemanager.domain.PhotoUploadJobStatus;

@Repository
@Transactional
public class PhotoUploadJobDao extends BaseDao<PhotoUploadJob> {

	public PhotoUploadJobDao(@Qualifier("entityManagerFactory") EntityManager entityManager) {
		super(PhotoUploadJob.class, entityManager);
	}

	public PhotoUploadJob findLatestActive() {
		TypedQuery<PhotoUploadJob> query = entityManager.createQuery(
			"FROM PhotoUploadJob j WHERE j.status = :status ORDER BY j.created DESC", PhotoUploadJob.class);
		query.setParameter("status", PhotoUploadJobStatus.IN_PROGRESS);
		query.setMaxResults(1);
		List<PhotoUploadJob> results = query.getResultList();
		return results.isEmpty() ? null : results.get(0);
	}

	public PhotoUploadJob findLatestByFolderName(String folderName) {
		if (folderName == null || folderName.isBlank()) {
			return null;
		}
		TypedQuery<PhotoUploadJob> query = entityManager.createQuery(
			"FROM PhotoUploadJob j WHERE j.folderName = :folderName ORDER BY j.created DESC", PhotoUploadJob.class);
		query.setParameter("folderName", folderName);
		query.setMaxResults(1);
		List<PhotoUploadJob> results = query.getResultList();
		return results.isEmpty() ? null : results.get(0);
	}

	public boolean hasInProgressForFolder(String folderName) {
		if (folderName == null || folderName.isBlank()) {
			return false;
		}
		TypedQuery<Long> query = entityManager.createQuery(
			"SELECT COUNT(j) FROM PhotoUploadJob j WHERE j.folderName = :folderName AND j.status = :status",
			Long.class);
		query.setParameter("folderName", folderName);
		query.setParameter("status", PhotoUploadJobStatus.IN_PROGRESS);
		Long count = query.getSingleResult();
		return count != null && count > 0;
	}
}
