package dev.mahindra.tenantforge.export;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import jakarta.persistence.LockModeType;

public interface ExportRepository extends JpaRepository<ExportJob, UUID> {

    List<ExportJob> findTop20ByOrderByCreatedAtDesc();

    /**
     * {@code select ... for update}: the row stays locked until the caller's transaction ends, so a second copy of the
     * same queue message waits here and then reads the status the first copy committed.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select job from ExportJob job where job.id = :id")
    Optional<ExportJob> lockById(UUID id);
}
