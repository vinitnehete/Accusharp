package com.accusharp.hrms.service;

import com.accusharp.hrms.dto.CompanyRequest;
import com.accusharp.hrms.entity.Company;
import com.accusharp.hrms.enums.AuditOutcome;
import com.accusharp.hrms.enums.CompanyModule;
import com.accusharp.hrms.enums.RecordStatus;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.exception.ConflictException;
import com.accusharp.hrms.exception.NotFoundException;
import com.accusharp.hrms.repository.CompanyLogoRepository;
import com.accusharp.hrms.repository.CompanyRepository;
import com.accusharp.hrms.repository.EmployeeRepository;
import com.accusharp.hrms.security.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class CompanyService {

    private final CompanyRepository companyRepository;
    private final CompanyLogoRepository companyLogoRepository;
    private final EmployeeRepository employeeRepository;
    private final TenantContext tenantContext;
    private final AuditService auditService;

    @Transactional
    public Company create(CompanyRequest request) {
        if (companyRepository.existsByCompanyCode(request.getCompanyCode())) {
            throw new ConflictException("Company already exists with code " + request.getCompanyCode());
        }
        return companyRepository.save(apply(new Company(), request));
    }

    @Transactional
    public Company update(Long id, CompanyRequest request) {
        Company company = getById(id);
        companyRepository.findByCompanyCode(request.getCompanyCode())
                .filter(other -> !other.getId().equals(id))
                .ifPresent(other -> {
                    throw new ConflictException("Another company already uses code " + request.getCompanyCode());
                });
        RecordStatus previousStatus = company.getStatus();
        String previousSubscription = describeSubscription(company);
        Company saved = companyRepository.save(apply(company, request));
        if (previousStatus != saved.getStatus()) {
            auditService.record("COMPANY_STATUS_CHANGE", "Company", saved.getCompanyCode(),
                    AuditOutcome.SUCCESS, previousStatus + " -> " + saved.getStatus());
        }
        // What a company may use and until when is what it pays for - a change
        // to either is recorded with who made it, the same as a status change.
        String subscription = describeSubscription(saved);
        if (!previousSubscription.equals(subscription)) {
            auditService.record("COMPANY_SUBSCRIPTION_CHANGE", "Company", saved.getCompanyCode(),
                    AuditOutcome.SUCCESS, previousSubscription + " -> " + subscription);
        }
        return saved;
    }

    /**
     * A company-scoped caller (any Employee - COMPANY_READ is granted to
     * every role, not just admins) may only ever see their own company, not
     * the platform's entire customer list. A platform principal has no
     * company of its own ({@link TenantContext} returns empty for it) and
     * sees everything, matching {@code COMPANY_CREATE/UPDATE/DELETE} already
     * being platform-only.
     */
    @Transactional(readOnly = true)
    public Company getById(Long id) {
        Company company = companyRepository.findById(id).orElseThrow(() -> NotFoundException.of("Company", id));
        tenantContext.currentCompanyId().ifPresent(callerCompanyId -> {
            if (!callerCompanyId.equals(company.getId())) {
                throw NotFoundException.of("Company", id);
            }
        });
        return company;
    }

    @Transactional(readOnly = true)
    public List<Company> getAll() {
        return tenantContext.currentCompanyId()
                .map(companyId -> companyRepository.findById(companyId).map(List::of).orElseGet(List::of))
                .orElseGet(companyRepository::findAll);
    }

    /**
     * Explicit in-use guard, same shape as Department/Category/Designation's
     * (flagged missing here by the audit's database review) - without it,
     * this either falls through to a generic FK-violation 409 with no
     * indication of what's actually blocking it, or - if a future change
     * ever drops the FK constraint (e.g. for bulk-delete performance) -
     * silently orphans every employee/department/shift/etc. that still
     * points at this company.
     */
    @Transactional
    public void delete(Long id) {
        Company company = getById(id);
        if (!employeeRepository.findByCompanyId(id).isEmpty()) {
            throw new ConflictException("Company still has employees assigned");
        }
        companyLogoRepository.deleteById(id);
        companyRepository.delete(company);
    }

    /**
     * Sets what a company subscribes to: its optional services and the dates
     * its people may sign in between. Shared by create, update and onboarding
     * so both rules are checked in one place - the end date cannot come before
     * the start date, and a service cannot be chosen without the one it needs.
     * A null on any of the three is "no limit": every service, or no date on
     * that side.
     */
    public static void applySubscription(Company company, Set<CompanyModule> modules,
                                         LocalDate start, LocalDate end) {
        if (start != null && end != null && end.isBefore(start)) {
            throw new BusinessRuleException("Subscription end date cannot be before its start date");
        }
        // Copied into an EnumSet rather than kept as whatever collection the
        // request was read into, so the services always list in one order.
        EnumSet<CompanyModule> chosen = null;
        if (modules != null) {
            CompanyModule.validate(modules);
            chosen = EnumSet.noneOf(CompanyModule.class);
            chosen.addAll(modules);
        }
        company.setModules(chosen);
        company.setSubscriptionStart(start);
        company.setSubscriptionEnd(end);
    }

    private static String describeSubscription(Company company) {
        return "services=" + company.getModules() + " from=" + company.getSubscriptionStart()
                + " until=" + company.getSubscriptionEnd();
    }

    private Company apply(Company company, CompanyRequest request) {
        company.setCompanyCode(request.getCompanyCode());
        company.setCompanyName(request.getCompanyName());
        company.setAddress(request.getAddress());
        company.setPhone(request.getPhone());
        company.setEmail(request.getEmail());
        company.setStatus(request.getStatus());
        applySubscription(company, request.getModules(), request.getSubscriptionStart(),
                request.getSubscriptionEnd());
        return company;
    }
}
