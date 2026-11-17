package com.accusharp.hrms.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One employee's attendance for one month, given as totals rather than built
 * from punches: how many days present, absent and on each paid leave, and for
 * a day-wise worker the hours worked. Payroll for that month is run from this
 * row instead of from generated days.
 *
 * <p>For a company - or a population inside one - that keeps its muster by
 * hand. An employee-month has one source only: this row, or generated
 * {@link DailyAttendance} days, never both.
 *
 * <p>Carries {@code company_id} and {@code employee_id} as well as the user id,
 * unlike the older attendance tables, so the company wall can be a query.
 */
@Entity
@Table(name = "attendance_summary_upload",
        uniqueConstraints = @UniqueConstraint(name = "uk_summary_upload_user_month",
                columnNames = {"user_id", "`month`"}),
        indexes = @Index(name = "idx_summary_upload_company_month", columnList = "company_id, `month`"))
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AttendanceSummaryUpload {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "company_id")
    private Long companyId;

    @Column(name = "employee_id", nullable = false)
    private Long employeeId;

    @Column(name = "user_id", nullable = false, length = 50)
    private String userId;

    /** {@code yyyy-MM}, as in {@link MonthlyAttendanceSummary}. */
    @Column(name = "`month`", nullable = false, length = 7)
    private String month;

    /** Days actually worked - not weekly offs, holidays or leave. */
    @Column(name = "present_days", nullable = false, precision = 6, scale = 1)
    private BigDecimal presentDays;

    /**
     * Working days less present and leave days, as worked out when the row was
     * last stored or paid from - kept for the record. What is paid is always
     * worked out again from the calendar at that moment.
     */
    @Column(name = "absent_days", nullable = false, precision = 6, scale = 1)
    private BigDecimal absentDays;

    @Column(name = "casual_leave_days", nullable = false, precision = 6, scale = 1)
    private BigDecimal casualLeaveDays;

    @Column(name = "sick_leave_days", nullable = false, precision = 6, scale = 1)
    private BigDecimal sickLeaveDays;

    @Column(name = "earned_leave_days", nullable = false, precision = 6, scale = 1)
    private BigDecimal earnedLeaveDays;

    /** Hours worked in the month. Required for a per-attended-day type, whose overtime is measured from it. */
    @Column(name = "total_hours", precision = 8, scale = 2)
    private BigDecimal totalHours;

    /**
     * Overtime hours for someone on a monthly salary who is paid overtime - there
     * are no daily shifts in this row to measure overtime against, so it is
     * given. Never set for a per-attended-day type, whose overtime is worked
     * out from {@link #totalHours}.
     */
    @Column(name = "overtime_hours", precision = 8, scale = 2)
    private BigDecimal overtimeHours;

    @Column(length = 500)
    private String remarks;

    /** Set when payroll is generated from this row; cleared by the attendance unlock. */
    @Column(nullable = false)
    private boolean locked;

    @Column(name = "uploaded_by", nullable = false, length = 50)
    private String uploadedBy;

    @Column(name = "uploaded_at", nullable = false)
    private Instant uploadedAt;

    public BigDecimal paidLeaveDays() {
        return casualLeaveDays.add(sickLeaveDays).add(earnedLeaveDays);
    }
}
