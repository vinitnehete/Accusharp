package com.accusharp.hrms.security;

import com.accusharp.hrms.entity.Employee;
import com.accusharp.hrms.entity.PlatformUser;
import com.accusharp.hrms.enums.CompanyModule;
import com.accusharp.hrms.enums.PrincipalType;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * The authenticated identity for both principal types this application
 * supports: a company {@link Employee} or a platform-level
 * {@link PlatformUser}. {@code username} is {@code Employee.userId} or
 * {@code PlatformUser.username} depending on {@code type} - the two are
 * different login realms and are never confused because {@code type} always
 * travels with the identity, both in this object and in the JWT claims.
 *
 * <p>{@code modules} is the set of optional services the principal's company
 * subscribes to (see {@link CompanyModule}). It travels in the token for the
 * same reason the role does: {@code AuthorizationService} reads it on every
 * authorized request and must not go to the database to do so. A platform
 * principal has no company and is never limited by one.
 */
public class UserPrincipal implements UserDetails {

    private final PrincipalType type;
    private final String username;
    private final String passwordHash;
    private final Long companyId;
    private final String role;
    private final Set<CompanyModule> modules;
    private final boolean enabled;
    private final boolean accountNonLocked;

    private UserPrincipal(PrincipalType type, String username, String passwordHash, Long companyId,
                          String role, Set<CompanyModule> modules, boolean enabled, boolean accountNonLocked) {
        this.type = type;
        this.username = username;
        this.passwordHash = passwordHash;
        this.companyId = companyId;
        this.role = role;
        this.modules = modules;
        this.enabled = enabled;
        this.accountNonLocked = accountNonLocked;
    }

    public static UserPrincipal fromEmployee(Employee employee) {
        return new UserPrincipal(
                PrincipalType.EMPLOYEE,
                employee.getUserId(),
                employee.getPasswordHash(),
                employee.getCompany() == null ? null : employee.getCompany().getId(),
                employee.getRole().name(),
                employee.enabledModules(),
                employee.isAccountEnabled(),
                !employee.isAccountLocked());
    }

    public static UserPrincipal fromPlatformUser(PlatformUser platformUser) {
        return new UserPrincipal(
                PrincipalType.PLATFORM,
                platformUser.getUsername(),
                platformUser.getPasswordHash(),
                null,
                platformUser.getRole().name(),
                CompanyModule.ALL,
                platformUser.isEnabled(),
                !platformUser.isAccountLocked());
    }

    /** Rebuilds a principal from JWT claims alone - no database hit per request. */
    public static UserPrincipal fromClaims(PrincipalType type, String username, Long companyId, String role,
                                           Set<CompanyModule> modules) {
        return new UserPrincipal(type, username, null, companyId, role, modules, true, true);
    }

    public PrincipalType getType() {
        return type;
    }

    public Long getCompanyId() {
        return companyId;
    }

    public String getRole() {
        return role;
    }

    public Set<CompanyModule> getModules() {
        return modules;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role));
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return accountNonLocked;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }
}
