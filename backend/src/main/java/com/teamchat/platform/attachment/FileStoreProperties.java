package com.teamchat.platform.attachment;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How to reach the S3-compatible store. AWS S3 itself would need only other values here.
 *
 * @param linkLifetime how long a download link works (PRD 3.8: a few minutes)
 */
@ConfigurationProperties("chat.files")
record FileStoreProperties(URI endpoint, String region, String bucket, String accessKey, String secretKey,
                           @DefaultValue("PT5M") Duration linkLifetime) {
}
