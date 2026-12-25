package com.teamchat.platform.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;

import jakarta.annotation.PreDestroy;

import org.springframework.core.io.InputStreamSource;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Component;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * The object store, through the plain S3 API (ARCHITECTURE §10). Nothing here contacts the store at
 * start-up: while it is down only files stop working, not the chat.
 */
@Component
class FileStore {

    /** The store could not do what was asked. The caller decides what that means for the user. */
    static class UnavailableException extends RuntimeException {
        UnavailableException(SdkException cause) {
            super("The file store is unavailable", cause);
        }

        /** It answered, with an error: another file may still work. Otherwise it could not be reached. */
        boolean storeAnswered() {
            return getCause() instanceof SdkServiceException;
        }
    }

    /** Bucket in the path, not in the hostname: /files/key instead of files.host/key. */
    private static final S3Configuration PATH_STYLE = S3Configuration.builder().pathStyleAccessEnabled(true).build();

    private final FileStoreProperties properties;
    private final StaticCredentialsProvider credentials;
    private final Region region;
    private final S3Client s3;

    FileStore(FileStoreProperties properties) {
        this.properties = properties;
        this.credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(properties.accessKey(), properties.secretKey()));
        this.region = Region.of(properties.region());
        this.s3 = S3Client.builder()
                .endpointOverride(properties.endpoint())
                .region(region)
                .credentialsProvider(credentials)
                .serviceConfiguration(PATH_STYLE)
                // The SDK's newer default adds checksum trailers that not every S3-compatible server knows.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2))
                        .socketTimeout(Duration.ofSeconds(10)))
                // Covers all attempts: an upload is answered, one way or the other, within this time.
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(20)))
                .build();
    }

    void put(String key, String contentType, long size, InputStreamSource content) {
        try {
            // A provider rather than one stream, so that a retry reads the file from the start again.
            s3.putObject(r -> r.bucket(properties.bucket()).key(key).contentType(contentType),
                    RequestBody.fromContentProvider(() -> open(content), size, contentType));
        } catch (SdkException e) {
            throw new UnavailableException(e);
        }
    }

    private static InputStream open(InputStreamSource content) {
        try {
            return content.getInputStream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Deleting something that isn't there succeeds, so a repeated clean-up is harmless. */
    void delete(String key) {
        try {
            s3.deleteObject(r -> r.bucket(properties.bucket()).key(key));
        } catch (SdkException e) {
            throw new UnavailableException(e);
        }
    }

    /**
     * A link that lets whoever has it download this one file for a few minutes. Made here
     * without contacting the store: it is the request, signed with our secret key.
     *
     * <p>The signature covers the hostname, so it must be the one the browser will use. That is why the
     * link is made for {@code siteOrigin} (our own site, whose proxy passes /files/* on with the Host
     * header unchanged) and not for the address at which this app reaches the store.
     */
    URI link(URI siteOrigin, String key, String contentType, ContentDisposition disposition) {
        try (S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(siteOrigin)
                .region(region)
                .credentialsProvider(credentials)
                .serviceConfiguration(PATH_STYLE)
                .build()) {
            return URI.create(presigner.presignGetObject(p -> p
                    .signatureDuration(properties.linkLifetime())
                    .getObjectRequest(r -> r.bucket(properties.bucket()).key(key)
                            .responseContentType(contentType)
                            .responseContentDisposition(disposition.toString()))).url().toString());
        }
    }

    @PreDestroy
    void close() {
        s3.close();
    }
}
