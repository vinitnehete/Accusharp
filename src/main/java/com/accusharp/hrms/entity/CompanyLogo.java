package com.accusharp.hrms.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A company's own logo, shown to its people beside the product's brand.
 *
 * <p>Kept in its own table rather than as a column on {@link Company}: the
 * company row is read with almost every employee, and nothing but the signed-in
 * shell ever needs the picture. Keyed by the company's id, so a company has at
 * most one and replacing it is a plain save.
 */
@Entity
@Table(name = "company_logo")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CompanyLogo {

    /** The largest logo accepted. A logo is drawn a few dozen pixels high; anything bigger is a mistake. */
    public static final int MAX_BYTES = 512 * 1024;

    @Id
    @Column(name = "company_id")
    private Long companyId;

    /** Read from the image itself when it was stored - see {@code LogoFormat}. */
    @Column(name = "content_type", nullable = false, length = 30)
    private String contentType;

    @Column(nullable = false, length = MAX_BYTES)
    private byte[] data;
}
