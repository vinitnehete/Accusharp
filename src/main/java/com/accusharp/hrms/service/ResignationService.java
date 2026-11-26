package com.accusharp.hrms.service;

import com.accusharp.hrms.dto.EmployeeResponse;
import com.accusharp.hrms.dto.ResignationRequest;
import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.LeaveRequest;
import com.accusharp.hrms.enums.AuditOutcome;
import com.accusharp.hrms.enums.LeaveStatus;
import com.accusharp.hrms.enums.PrincipalType;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.enums.SeparationType;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.mapper.EmployeeMapper;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.repository.LeaveRequestRepository;
import com.accusharp.hrms.repository.RefreshTokenRepository;
import com.accusharp.hrms.repository.ShiftScheduleRepository;
import com.accusharp.hrms.security.TenantContext;
import com.accusharp.hrms.security.UserPrincipal;
import com.accusharp.hrms.service.leave.LeaveBalanceService;
import com.accusharp.hrms.service.leave.LeaveYears;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * An employee resigning: recorded with a last working day and a reason, and taking
 * effect the day after that day.
 *
 * <h2>While on notice</h2>
 * The employee stays active and works, applies for leave and is paid as usual. The
 * resignation can be withdrawn.
 *
 * <h2>When it takes effect</h2>
 * The day after the last working day ({@link #finalizeDueResignations}, run nightly and
 * at start-up; at once when the day is already past):
 * <ul>
 *   <li>the record becomes INACTIVE and the login is disabled, every session revoked;</li>
 *   <li>their team moves to their own supervisor (none, if they had none - their leave
 *       then goes straight to HR), and leave requests waiting for them to endorse move
 *       with it;</li>
 *   <li>their own leave after the last working day is cancelled - approved leave gives
 *       its days back - and their roster after that day is removed.</li>
 * </ul>
 * Every record stays. They are in the month they leave for attendance and payroll
 * (paid up to the last working day) and in nothing after it - see
 * {@code EmployeeService#getEntitiesOnBooksIn}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ResignationService {

    private final EmployeeService employeeService;
    private final EmployeeRepository employeeRepository;
    private final EmployeeMapper employeeMapper;
    private final LeaveRequestRepository leaveRequestRepository;
    private final LeaveBalanceService leaveBalanceService;
    private final ShiftScheduleRepository shiftScheduleRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TenantContext tenantContext;
    private final AuditService auditService;

    @Transactional
    public EmployeeResponse resign(Long id, ResignationRequest request) {
        // The company check, and "not your own record, not the admin's" - as every employee edit.
        Employee employee = employeeService.getEntityForChange(id);
        if (employee.isCompanyAccount()) {
            throw new BusinessRuleException("The admin account cannot resign - it is the company's account, not an employee");
        }
        if (employee.getSeparationType() != null || employee.getRecordStatus() != RecordStatus.ACTIVE) {
            throw new BusinessRuleException(employee.getUserId() + " has already resigned or is no longer active");
        }
        LocalDate lastDay = request.getLastWorkingDay();
        if (employee.getJoiningDate() != null && lastDay.isBefore(employee.getJoiningDate())) {
            throw new BusinessRuleException("The last working day " + lastDay + " is before their joining date "
                    + employee.getJoiningDate());
        }

        employee.setSeparationType(SeparationType.RESIGNED);
        employee.setRelievingDate(lastDay);
        employee.setSeparationReason(request.getReason() == null || request.getReason().isBlank()
                ? null : request.getReason().trim());
        employee.setSeparationRecordedAt(Instant.now());
        employee.setSeparationRecordedBy(tenantContext.currentPrincipal().map(UserPrincipal::getUsername).orElse(null));
        employeeRepository.save(employee);
        auditService.record("EMPLOYEE_RESIGN", "Employee", employee.getUserId(), AuditOutcome.SUCCESS,
                "lastWorkingDay=" + lastDay);
        log.info("employee.resign userId={} lastWorkingDay={}", employee.getUserId(), lastDay);

        // Already past: it takes effect now. Today or ahead: the day after.
        if (lastDay.isBefore(LocalDate.now())) {
            takeEffect(employee);
        }
        return employeeMapper.toResponse(employee);
    }

    /** Withdraws a resignation that has not taken effect yet - the employee is staying. */
    @Transactional
    public EmployeeResponse withdrawResignation(Long id) {
        Employee employee = employeeService.getEntityForChange(id);
        if (employee.getSeparationType() == null) {
            throw new BusinessRuleException(employee.getUserId() + " has no resignation to withdraw");
        }
        if (employee.getRecordStatus() != RecordStatus.ACTIVE) {
            throw new BusinessRuleException(employee.getUserId() + " has already left - a resignation can only "
                    + "be withdrawn before the last working day has passed");
        }
        employee.setSeparationType(null);
        employee.setRelievingDate(null);
        employee.setSeparationReason(null);
        employee.setSeparationRecordedAt(null);
        employee.setSeparationRecordedBy(null);
        employeeRepository.save(employee);
        auditService.record("EMPLOYEE_RESIGNATION_WITHDRAW", "Employee", employee.getUserId(), AuditOutcome.SUCCESS, null);
        return employeeMapper.toResponse(employee);
    }

    /**
     * Makes every resignation whose last working day is before {@code today} take
     * effect. Idempotent: one that already has is not touched again. Returns how many
     * took effect.
     */
    @Transactional
    public int finalizeDueResignations(LocalDate today) {
        List<Employee> due = employeeRepository
                .findBySeparationTypeIsNotNullAndRecordStatusAndRelievingDateBefore(RecordStatus.ACTIVE, today);
        due.forEach(this::takeEffect);
        if (!due.isEmpty()) {
            log.info("employee.resignations-effective count={} asOf={}", due.size(), today);
        }
        return due.size();
    }

    private void takeEffect(Employee employee) {
        String userId = employee.getUserId();
        LocalDate lastDay = employee.getRelievingDate();

        employee.setRecordStatus(RecordStatus.INACTIVE);
        employee.setAccountEnabled(false);
        employeeRepository.save(employee);
        refreshTokenRepository.revokeAllForPrincipal(PrincipalType.EMPLOYEE, userId);

        // Their team, and the leave waiting on them, go to their own supervisor.
        Employee newSupervisor = employee.getSupervisor();
        String newSupervisorId = newSupervisor == null ? null : newSupervisor.getUserId();
        List<Employee> team = employeeRepository.findBySupervisorUserId(userId).stream()
                .filter(member -> Objects.equals(companyIdOf(member), companyIdOf(employee)))
                .toList();
        team.forEach(member -> member.setSupervisor(newSupervisor));
        employeeRepository.saveAll(team);
        List<LeaveRequest> waiting = leaveRequestRepository.findAllBySupervisorIdAndStatus(userId, LeaveStatus.PENDING);
        waiting.forEach(request -> request.setSupervisorId(newSupervisorId));
        leaveRequestRepository.saveAll(waiting);

        // Their own leave after the last working day will never be taken.
        int startMonth = LeaveYears.startMonthOf(employee);
        List<LeaveRequest> later = leaveRequestRepository.findAllByUserIdOrderByFromDateDesc(userId).stream()
                .filter(request -> request.getFromDate().isAfter(lastDay))
                .filter(request -> request.getStatus() == LeaveStatus.PENDING
                        || request.getStatus() == LeaveStatus.SUPERVISOR_APPROVED
                        || request.getStatus() == LeaveStatus.APPROVED)
                .toList();
        for (LeaveRequest request : later) {
            if (request.getStatus() == LeaveStatus.APPROVED) {
                // Only approval takes days off the balance - see LeaveService#approve.
                leaveBalanceService.restore(userId, LeaveYears.leaveYearOf(request.getFromDate(), startMonth),
                        request.getLeaveType(), request.getTotalDays());
            }
            request.setStatus(LeaveStatus.CANCELLED);
            request.setDecidedAt(Instant.now());
            request.setApprovalComments("Cancelled - the employee resigned, last working day " + lastDay);
        }
        leaveRequestRepository.saveAll(later);

        shiftScheduleRepository.deleteByUserIdAndShiftDateAfter(userId, lastDay);

        auditService.recordWithActor(null, null, companyIdOf(employee), "EMPLOYEE_RESIGNATION_EFFECTIVE",
                "Employee", userId, AuditOutcome.SUCCESS, "lastWorkingDay=" + lastDay + " teamMoved=" + team.size()
                        + " leaveCancelled=" + later.size() + " newSupervisor=" + newSupervisorId);
    }

    private static Long companyIdOf(Employee employee) {
        return employee.getCompany() == null ? null : employee.getCompany().getId();
    }
}
