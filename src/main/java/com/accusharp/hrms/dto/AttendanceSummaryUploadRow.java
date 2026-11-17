package com.accusharp.hrms.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;
import java.time.YearMonth;

/**
 * One employee's month as totals - see {@code AttendanceSummaryUpload}. A day
 * count left out is zero. Absent days are not given: they are what is left of
 * the month's working days after present and leave days, as generated
 * attendance works them out. {@code uploadedBy} is set by the server from the
 * token, never read from the request.
 */
@Data
public class AttendanceSummaryUploadRow {

    @NotBlank
    private String userId;

    @NotNull
    @JsonFormat(pattern = "yyyy-MM")
    private YearMonth month;

    /**
     * The length of the month as written on the muster. Optional; when given it
     * must be the real length of {@link #month}, which catches a sheet filled in
     * for a different month.
     */
    private Integer daysInMonth;

    /** Days actually worked - not weekly offs, holidays or leave. */
    @NotNull
    private BigDecimal presentDays;

    private BigDecimal casualLeaveDays;

    private BigDecimal sickLeaveDays;

    private BigDecimal earnedLeaveDays;

    /** Hours worked in the month - required for a day-wise (per-attended-day) employee. */
    private BigDecimal totalHours;

    /**
     * Overtime hours of an overtime-eligible employee on a monthly salary. Not
     * accepted for a day-wise employee - theirs is worked out from totalHours.
     */
    private BigDecimal overtimeHours;

    @Size(max = 500)
    private String remarks;

    private String uploadedBy;
}
