package com.accusharp.hrms.dto;

/**
 * A company's logo. {@code data} is the image file, written to JSON as base64,
 * so a browser can show it as a {@code data:} URL without a second request -
 * an {@code <img>} cannot send the bearer token a plain image URL would need.
 */
public record CompanyLogoResponse(String contentType, byte[] data) {
}
