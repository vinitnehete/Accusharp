package com.accusharp.hrms.repository;

import com.accusharp.hrms.entity.AttendanceSummaryUpload;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AttendanceSummaryUploadRepository extends JpaRepository<AttendanceSummaryUpload, Long> {

    Optional<AttendanceSummaryUpload> findByUserIdAndMonth(String userId, String month);

    List<AttendanceSummaryUpload> findAllByUserIdInAndMonth(Collection<String> userIds, String month);

    /** {@code month} is {@code yyyy-MM} text, so a string range is a month range. */
    List<AttendanceSummaryUpload> findAllByUserIdInAndMonthBetween(Collection<String> userIds,
                                                                  String fromMonth, String toMonth);
}
