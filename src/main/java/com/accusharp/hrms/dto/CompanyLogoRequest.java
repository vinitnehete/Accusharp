package com.accusharp.hrms.dto;

import jakarta.validation.constraints.NotEmpty;

/** A new logo for a company - the image file itself, sent as base64 like any binary JSON value. */
public record CompanyLogoRequest(@NotEmpty byte[] logo) {
}
