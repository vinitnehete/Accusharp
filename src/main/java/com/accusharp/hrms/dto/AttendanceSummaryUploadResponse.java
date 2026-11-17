package com.accusharp.hrms.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;

/** A stored monthly summary. {@code locked} means payroll was generated from it. */
public record AttendanceSummaryUploadResponse(
        String userId,
        String employeeName,
        YearMonth month,
        int daysInMonth,
        /** Days the employee was expected to work: the month less weekly offs and mandatory holidays. */
        long workingDays,
        BigDecimal presentDays,
        /** Worked out: working days less present and leave days. Unpaid for a monthly salary. */
        BigDecimal absentDays,
        BigDecimal casualLeaveDays,
        BigDecimal sickLeaveDays,
        BigDecimal earnedLeaveDays,
        BigDecimal totalHours,
        BigDecimal overtimeHours,
        String remarks,
        boolean locked,
        String uploadedBy,
        Instant uploadedAt
) {
}
