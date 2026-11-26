package com.accusharp.hrms.service.payroll;

import com.accusharp.hrms.dto.SalarySlipResponse;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.Payroll;
import com.accusharp.hrms.enums.PayrollMode;
import com.accusharp.hrms.repository.CompanyLogoRepository;
import com.accusharp.hrms.service.EmployeeService;
import com.accusharp.hrms.util.AmountInWords;
import com.accusharp.hrms.util.CsvSanitizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Builds the salary slip from an immutable payroll snapshot. Nothing is
 * recalculated here - the slip shows exactly what payroll recorded, which is
 * what makes a reprint reproducible months later.
 */
@Service
@RequiredArgsConstructor
public class SalarySlipService {

    private static final DateTimeFormatter GENERATED_AT =
            DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm").withLocale(Locale.ENGLISH)
                    .withZone(java.time.ZoneId.systemDefault());

    private final PayrollService payrollService;
    private final EmployeeService employeeService;
    private final CompanyLogoRepository companyLogoRepository;
    private final TemplateEngine templateEngine;

    @Transactional(readOnly = true)
    public SalarySlipResponse getSlip(String employeeId, int month, int year) {
        return toSlip(payrollService.getCurrent(employeeId, month, year));
    }

    @Transactional(readOnly = true)
    public List<SalarySlipResponse> getSlipsForPeriod(int month, int year) {
        return payrollService.getPeriodForCaller(month, year).stream().map(this::toSlip).toList();
    }

    public SalarySlipResponse toSlip(Payroll payroll) {
        List<SalarySlipResponse.Line> earnings = new ArrayList<>();
        addLine(earnings, "Basic + DA", payroll.getEarnBasicDA());
        addLine(earnings, "HRA", payroll.getEarnHra());
        addLine(earnings, "Conveyance Allowance", payroll.getEarnConveyance());
        addLine(earnings, "Education Allowance", payroll.getEarnEducation());
        addLine(earnings, "Medical Allowance", payroll.getEarnMedical());
        addLine(earnings, "Other Allowance", payroll.getEarnOther());
        addLine(earnings, "Overtime Allowance", payroll.getOtAllowance());
        addLine(earnings, "Bonus", payroll.getBonus());
        addLine(earnings, "Incentive", payroll.getIncentive());

        List<SalarySlipResponse.Line> deductions = new ArrayList<>();
        addLine(deductions, "Provident Fund", payroll.getPfDeduction());
        addLine(deductions, "ESIC", payroll.getEsic());
        addLine(deductions, "Professional Tax", payroll.getProfessionalTax());
        addLine(deductions, "MLWF", payroll.getMlwf());
        addLine(deductions, "TDS", payroll.getTds());
        addLine(deductions, "Advance", payroll.getAdvanceDeduction());
        addLine(deductions, "Loan", payroll.getLoanDeduction());
        addLine(deductions, "Fine", payroll.getFine());
        addLine(deductions, "Other Deduction", payroll.getOtherDeduction());
        addLine(deductions, "Canteen", payroll.getCanteen());

        SalarySlipResponse.AttendanceSummary attendance = new SalarySlipResponse.AttendanceSummary(
                payroll.getDaysInMonth(), payBaseDays(payroll), payroll.getWorkingDays(), payroll.getPresentDays(),
                payroll.getPaidLeaveDays(), payroll.getLopDays(), payroll.getPayableDays(),
                payroll.getTotalHours(), payroll.getOvertimeHours());

        return new SalarySlipResponse(
                payroll.getCompanyName(),
                payroll.getEmployeeId(),
                payroll.getEmployeeCode(),
                payroll.getEmployeeName(),
                payroll.getDepartmentName(),
                payroll.getDesignationName(),
                periodLabel(payroll),
                attendance,
                earnings,
                deductions,
                payroll.getTotalEarnings(),
                payroll.getTotalDeduction(),
                payroll.getNetSalary(),
                AmountInWords.convert(payroll.getNetSalary()),
                recoveryBalances(payroll),
                payroll.getRevision(),
                payroll.getGeneratedAt());
    }

    /**
     * The loan/advance/fine/other balances either side of this period, read
     * straight off the payroll snapshot.
     *
     * <p>Omitted entirely when the employee owed nothing and nothing was
     * recovered, so an ordinary slip is unchanged - and omitted for any
     * payroll generated before recoveries were tracked, whose balances are
     * null rather than zero (a null there means "not recorded", which is not
     * the same claim as "owed nothing").
     */
    private List<SalarySlipResponse.RecoveryBalance> recoveryBalances(Payroll payroll) {
        List<SalarySlipResponse.RecoveryBalance> balances = new ArrayList<>();
        addBalance(balances, "Advance", payroll.getAdvanceOpeningBalance(),
                payroll.getAdvanceDeduction(), payroll.getAdvanceClosingBalance());
        addBalance(balances, "Loan", payroll.getLoanOpeningBalance(),
                payroll.getLoanDeduction(), payroll.getLoanClosingBalance());
        addBalance(balances, "Fine", payroll.getFineOpeningBalance(),
                payroll.getFine(), payroll.getFineClosingBalance());
        addBalance(balances, "Other Deduction", payroll.getOtherOpeningBalance(),
                payroll.getOtherDeduction(), payroll.getOtherClosingBalance());
        return balances;
    }

    private void addBalance(List<SalarySlipResponse.RecoveryBalance> balances, String label,
                            BigDecimal opening, BigDecimal recovered, BigDecimal closing) {
        if (opening == null && closing == null) {
            return;
        }
        boolean nothingToShow = signum(opening) == 0 && signum(recovered) == 0 && signum(closing) == 0;
        if (nothingToShow) {
            return;
        }
        balances.add(new SalarySlipResponse.RecoveryBalance(label, opening, recovered, closing));
    }

    private int signum(BigDecimal value) {
        return value == null ? 0 : value.signum();
    }

    /**
     * Print-ready slip. Self-contained HTML - the company's logo included, as a
     * data: URL - so it can be opened, printed or saved as PDF from any browser
     * without a server-side PDF dependency. The layout is the Thymeleaf template
     * {@code templates/salary-slip.html}; this method only hands it the figures.
     */
    @Transactional(readOnly = true)
    public String renderHtml(String employeeId, int month, int year) {
        SalarySlipResponse slip = getSlip(employeeId, month, year);
        SalarySlipResponse.AttendanceSummary a = slip.attendance();

        Context context = new Context(Locale.ENGLISH);
        context.setVariable("slip", slip);
        context.setVariable("logo", logoOf(employeeId));
        context.setVariable("generatedAt", GENERATED_AT.format(slip.generatedAt()));
        context.setVariable("employee", List.of(
                new Row("Employee ID", orDash(slip.employeeId())),
                new Row("Employee Code", orDash(slip.employeeCode())),
                new Row("Name", orDash(slip.employeeName())),
                new Row("Department", orDash(slip.departmentName())),
                new Row("Designation", orDash(slip.designationName()))));
        context.setVariable("attendance", List.of(
                new Row("Days in Month", String.valueOf(a.daysInMonth())),
                new Row("Pay Base Days", String.valueOf(a.payBaseDays())),
                new Row("Working Days", String.valueOf(a.workingDays())),
                new Row("Present Days", String.valueOf(a.presentDays())),
                new Row("Paid Leave Days", String.valueOf(a.paidLeaveDays())),
                new Row("LOP Days", String.valueOf(a.lopDays())),
                new Row("Payable Days", String.valueOf(a.payableDays())),
                new Row("Total Hours", String.valueOf(a.totalHours())),
                new Row("Overtime Hours", String.valueOf(a.overtimeHours()))));
        return templateEngine.process("salary-slip", context);
    }

    /** One label and its value on the printed slip. */
    public record Row(String label, String value) {
    }

    /**
     * The logo of the employee's company as a data: URL, or null when the company
     * has none. The caller has already been allowed to read this employee's slip.
     */
    private String logoOf(String employeeId) {
        Employee employee = employeeService.getEntityByUserId(employeeId);
        if (employee.getCompany() == null) {
            return null;
        }
        return companyLogoRepository.findById(employee.getCompany().getId())
                .map(logo -> "data:" + logo.getContentType() + ";base64,"
                        + Base64.getEncoder().encodeToString(logo.getData()))
                .orElse(null);
    }

    /** Spreadsheet-friendly export of a whole period. */
    @Transactional(readOnly = true)
    public String renderPeriodCsv(int month, int year) {
        StringBuilder csv = new StringBuilder(2048);
        csv.append("employeeId,employeeCode,employeeName,department,designation,workingDays,presentDays,")
                .append("paidLeaveDays,lopDays,payableDays,totalEarnings,totalDeductions,netSalary\n");

        for (Payroll payroll : payrollService.getPeriodForCaller(month, year)) {
            csv.append(csvCell(payroll.getEmployeeId())).append(',')
                    .append(csvCell(payroll.getEmployeeCode())).append(',')
                    .append(csvCell(payroll.getEmployeeName())).append(',')
                    .append(csvCell(payroll.getDepartmentName())).append(',')
                    .append(csvCell(payroll.getDesignationName())).append(',')
                    .append(payroll.getWorkingDays()).append(',')
                    .append(payroll.getPresentDays()).append(',')
                    .append(payroll.getPaidLeaveDays()).append(',')
                    .append(payroll.getLopDays()).append(',')
                    .append(payroll.getPayableDays()).append(',')
                    .append(payroll.getTotalEarnings()).append(',')
                    .append(payroll.getTotalDeduction()).append(',')
                    .append(payroll.getNetSalary()).append('\n');
        }
        return csv.toString();
    }

    // ---- helpers -----------------------------------------------------------

    /**
     * What this payroll measured payable days against, as PayrollService.build
     * chose it: the per-attended-day base it stored, or the days of the month
     * (a fixed-monthly run is paid on the month even for a day-wise type).
     */
    private static int payBaseDays(Payroll payroll) {
        boolean perDayBase = payroll.getPayableDaysCap() != null && payroll.wasPaidPerAttendedDay()
                && payroll.getPayrollMode() != PayrollMode.FIXED_MONTHLY;
        return perDayBase ? payroll.getPayableDaysCap() : payroll.getDaysInMonth();
    }

    private void addLine(List<SalarySlipResponse.Line> lines, String label, BigDecimal amount) {
        if (amount != null && amount.signum() != 0) {
            lines.add(new SalarySlipResponse.Line(label, amount));
        }
    }

    private String periodLabel(Payroll payroll) {
        YearMonth period = YearMonth.of(payroll.getYear(), payroll.getMonth());
        return period.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + period.getYear();
    }

    private String orDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private String csvCell(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = CsvSanitizer.neutralizeFormula(value).replace("\"", "\"\"");
        return cleaned.contains(",") ? "\"" + cleaned + "\"" : cleaned;
    }

}
