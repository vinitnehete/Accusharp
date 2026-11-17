package com.accusharp.hrms.dto;

import com.accusharp.hrms.enums.LeaveType;

import java.math.BigDecimal;
import java.time.YearMonth;

/**
 * Paid leave entered as a total in a monthly attendance summary - "3 days of sick
 * leave in October" - which has a month but no dates. Listed beside the dated leave
 * requests so it shows where people look for leave, without pretending to know the
 * days. One entry per employee, month and leave type.
 */
public record SummaryLeaveResponse(
        String userId,
        String employeeName,
        YearMonth month,
        LeaveType leaveType,
        BigDecimal days,
        /** Payroll has been generated from the summary it came from. */
        boolean locked
) {
}
