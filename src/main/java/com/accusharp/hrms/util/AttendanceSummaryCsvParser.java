package com.accusharp.hrms.util;

import com.accusharp.hrms.dto.AttendanceSummaryUploadRow;
import org.apache.commons.csv.CSVRecord;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.List;

/**
 * The monthly attendance summary file: one row per employee, the month given
 * once for the whole file.
 *
 * <pre>
 * userId,daysInMonth,presentDays,casualLeave,sickLeave,earnedLeave,totalHours,overtimeHours,remarks
 * EMP001,30,22,0,1,1,,,
 * EMP002,30,26,,,,,10,
 * DW014,30,20,,,,170,,
 * </pre>
 *
 * There is no absent-days column: absent days are worked out by the service
 * (an {@code absentDays} column in an older file is ignored).
 *
 * Only {@code userId} and {@code presentDays} are required; an empty day count
 * is zero. {@code totalHours} is required for a day-wise worker, and
 * {@code overtimeHours} is only for an overtime-eligible employee on a monthly
 * salary - both checked by the service, because the file does not know who is
 * which.
 */
public final class AttendanceSummaryCsvParser {

    private AttendanceSummaryCsvParser() {
    }

    public static List<ParsedCsvRow<AttendanceSummaryUploadRow>> parse(MultipartFile file, YearMonth month) {
        return CsvRowParser.parse(file, "presentDays", record -> toRow(record, month));
    }

    private static Integer wholeNumber(CSVRecord record, String column) {
        BigDecimal value = CsvRowParser.parseDecimal(record, column, false);
        if (value == null) {
            return null;
        }
        try {
            return value.intValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(column + " must be a whole number, got '" + value.toPlainString() + "'");
        }
    }

    private static AttendanceSummaryUploadRow toRow(CSVRecord record, YearMonth month) {
        AttendanceSummaryUploadRow row = new AttendanceSummaryUploadRow();
        row.setUserId(CsvRowParser.required(record, "userId"));
        row.setMonth(month);
        row.setPresentDays(CsvRowParser.parseDecimal(record, "presentDays", true));
        row.setDaysInMonth(wholeNumber(record, "daysInMonth"));
        row.setCasualLeaveDays(CsvRowParser.parseDecimal(record, "casualLeave", false));
        row.setSickLeaveDays(CsvRowParser.parseDecimal(record, "sickLeave", false));
        row.setEarnedLeaveDays(CsvRowParser.parseDecimal(record, "earnedLeave", false));
        row.setTotalHours(CsvRowParser.parseDecimal(record, "totalHours", false));
        row.setOvertimeHours(CsvRowParser.parseDecimal(record, "overtimeHours", false));
        row.setRemarks(CsvRowParser.get(record, "remarks"));
        return row;
    }
}
