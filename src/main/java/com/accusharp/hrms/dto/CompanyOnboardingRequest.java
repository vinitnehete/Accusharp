package com.accusharp.hrms.dto;

import com.accusharp.hrms.enums.CompanyModule;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.time.LocalDate;
import java.util.Set;

/**
 * Platform-only: creates a company and its first ADMIN account in one step.
 * Without this, a brand-new company has nobody holding EMPLOYEE_CREATE to add
 * its staff - company-scoped ADMIN/HR only exists once an account already does.
 * The admin is a company account, not an employee, so there is no salary or
 * employee code to give it.
 *
 * <p>What the company subscribes to is chosen here too, and every part of it is
 * optional: left out, the company has every service, no end date and no logo -
 * exactly what onboarding created before these existed.
 */
@Data
public class CompanyOnboardingRequest {

    @NotBlank
    private String companyCode;

    @NotBlank
    private String companyName;

    private String address;

    private String phone;

    @Email
    private String companyEmail;

    @NotBlank
    private String adminUserId;

    @NotBlank
    private String adminName;

    @Email
    private String adminEmail;

    /** The optional services the company subscribes to - see {@link CompanyModule}. */
    private Set<CompanyModule> modules;

    /** The first and last day the company's people may sign in, both inclusive. */
    private LocalDate subscriptionStart;

    private LocalDate subscriptionEnd;

    /** The company's own logo - a PNG, JPEG, WebP or SVG file, sent as base64 like any binary JSON value. */
    private byte[] logo;
}
