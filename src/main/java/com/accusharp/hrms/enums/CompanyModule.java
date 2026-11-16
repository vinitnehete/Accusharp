package com.accusharp.hrms.enums;

import com.accusharp.hrms.exception.BusinessRuleException;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The optional services a company can subscribe to, chosen by the platform
 * owner. Each one is a set of permissions and nothing else: a service that is
 * switched off removes those permissions from everybody in the company - a
 * fixed role and a custom role alike (see {@code AuthorizationService}) - so the
 * API refuses its endpoints and the UI, which is drawn from the session's
 * permissions, stops offering its screens. No calculation reads this.
 *
 * <p>Everything not listed here is the base product every company has:
 * employees, masters, leave, salary rules, payroll, salary slips, loans, reports
 * - and attendance kept by hand (correcting a day, the bulk upload, unlocking a
 * month), which is what payroll is paid from when nothing is generated from
 * punches.
 */
public enum CompanyModule {

    /**
     * Attendance generated from biometric punches, and what exists only to
     * serve that: defining shifts, planning the roster, the day thresholds and
     * the attendance policy rules. Reading a shift or a roster stays in the base
     * product - an employee's own attendance page shows them.
     */
    ATTENDANCE_AUTOMATION("Automated attendance", null,
            PermissionCode.SHIFT_MANAGE, PermissionCode.SHIFT_SCHEDULE_MANAGE,
            PermissionCode.ATTENDANCE_GENERATE,
            PermissionCode.ATTENDANCE_RULE_READ, PermissionCode.ATTENDANCE_RULE_MANAGE,
            PermissionCode.ATTENDANCE_POLICY_READ, PermissionCode.ATTENDANCE_POLICY_MANAGE),

    /**
     * Labour contractors and the workforce they deploy. A contractor's worker
     * has no pay here - only a roster and generated attendance - so this is of
     * no use without {@link #ATTENDANCE_AUTOMATION}.
     */
    CONTRACTORS("Contractors", ATTENDANCE_AUTOMATION,
            PermissionCode.CONTRACTOR_READ, PermissionCode.CONTRACTOR_MANAGE);

    /** Every service - what a company that never made a choice has. */
    public static final Set<CompanyModule> ALL = Collections.unmodifiableSet(EnumSet.allOf(CompanyModule.class));

    private static final Map<String, CompanyModule> BY_PERMISSION = new HashMap<>();

    static {
        for (CompanyModule module : values()) {
            for (PermissionCode permission : module.permissions) {
                if (BY_PERMISSION.put(permission.name(), module) != null) {
                    throw new IllegalStateException(permission + " is listed under two services");
                }
            }
        }
    }

    private final String label;
    private final CompanyModule requires;
    private final Set<PermissionCode> permissions;

    CompanyModule(String label, CompanyModule requires, PermissionCode... permissions) {
        this.label = label;
        this.requires = requires;
        this.permissions = EnumSet.copyOf(Arrays.asList(permissions));
    }

    /** The service a permission is sold with, or null when it is part of the base product. */
    public static CompanyModule of(String permissionCode) {
        return BY_PERMISSION.get(permissionCode);
    }

    /** Refuses a choice that includes a service without the one it depends on. */
    public static void validate(Set<CompanyModule> modules) {
        for (CompanyModule module : modules) {
            if (module.requires != null && !modules.contains(module.requires)) {
                throw new BusinessRuleException(module.label + " needs " + module.requires.label
                        + " - choose both, or neither");
            }
        }
    }
}
