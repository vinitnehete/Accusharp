package com.accusharp.hrms.service;

import com.accusharp.hrms.dto.CompanyLogoResponse;
import com.accusharp.hrms.entity.CompanyLogo;
import com.accusharp.hrms.exception.BusinessRuleException;
import com.accusharp.hrms.repository.CompanyLogoRepository;
import com.accusharp.hrms.util.LogoFormat;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * A company's own logo - stored by the platform owner, read by the company's
 * people so the signed-in shell can show it beside the product's brand.
 *
 * <p>Every method resolves the company through {@link CompanyService#getById},
 * so the tenant rule is the one the company record itself has: a company's
 * people reach only their own logo, and another company's id is a 404.
 *
 * <p>An SVG is stored as uploaded. That is safe only because of how it is
 * served: as base64 inside a JSON body, which a browser then draws through an
 * {@code <img>} - where a script inside an SVG never runs. It must not be
 * returned as an {@code image/svg+xml} document or written into a page's markup.
 */
@Service
@RequiredArgsConstructor
public class CompanyLogoService {

    private final CompanyLogoRepository companyLogoRepository;
    private final CompanyService companyService;

    @Transactional(readOnly = true)
    public Optional<CompanyLogoResponse> find(Long companyId) {
        companyService.getById(companyId);
        return companyLogoRepository.findById(companyId)
                .map(logo -> new CompanyLogoResponse(logo.getContentType(), logo.getData()));
    }

    /** Stores the company's logo, replacing the one it had. */
    @Transactional
    public void store(Long companyId, byte[] image) {
        companyService.getById(companyId);
        if (image.length > CompanyLogo.MAX_BYTES) {
            throw new BusinessRuleException("Logo must be " + CompanyLogo.MAX_BYTES / 1024 + " KB or smaller");
        }
        String contentType = LogoFormat.contentTypeOf(image)
                .orElseThrow(() -> new BusinessRuleException("Logo must be a PNG, JPEG, WebP or SVG image"));
        companyLogoRepository.save(new CompanyLogo(companyId, contentType, image));
    }

    @Transactional
    public void remove(Long companyId) {
        companyService.getById(companyId);
        companyLogoRepository.deleteById(companyId);
    }
}
