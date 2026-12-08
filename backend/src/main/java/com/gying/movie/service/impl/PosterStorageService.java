package com.gying.movie.service.impl;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import jakarta.annotation.PostConstruct;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;
import java.nio.file.Files;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class PosterStorageService {

    private static final Logger log = LoggerFactory.getLogger(PosterStorageService.class);
    private static final String TMDB_IMAGE_BASE_URL = "https://image.tmdb.org/t/p/w500";

    private final RestTemplate restTemplate;
    private final String endpoint;
    private final String accessKey;
    private final String secretKey;
    private final String bucket;
    private final boolean secure;

    private MinioClient minioClient;
    @Autowired(required = false)
    private FilePosterStore fileStore;
    @Value("${app.poster-files.write-mode:minio}")
    private String writeMode = "minio";

    public PosterStorageService(
            RestTemplateBuilder restTemplateBuilder,
            @Value("${minio.endpoint:}") String endpoint,
            @Value("${minio.access-key:}") String accessKey,
            @Value("${minio.secret-key:}") String secretKey,
            @Value("${minio.bucket:gying}") String bucket,
            @Value("${minio.secure:false}") boolean secure) {
        this.restTemplate = restTemplateBuilder.build();
        this.endpoint = endpoint;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.bucket = bucket;
        this.secure = secure;
    }

    @PostConstruct
    void validateStorageMode() {
        String mode = storageMode();
        if (!mode.equals("minio") && fileStore == null) throw new IllegalStateException("File poster storage must be enabled before selecting its write mode");
    }

    private String storageMode() {
        String mode = writeMode == null ? "minio" : writeMode.toLowerCase(Locale.ROOT).trim();
        if (!java.util.Set.of("minio", "mirror", "files").contains(mode)) throw new IllegalArgumentException("Unknown poster write mode");
        return mode;
    }

    public String storeTmdbPoster(String mediaType, Long tmdbId, String posterPath) {
        return storeTmdbPoster(mediaType, tmdbId, null, posterPath);
    }

    public String storeTmdbSeasonPoster(Long tmdbId, int season, String posterPath) {
        if (season < 1 || season > 99) return null;
        return storeTmdbPoster("tv", tmdbId, season, posterPath);
    }

    private String storeTmdbPoster(String mediaType, Long tmdbId, Integer season, String posterPath) {
        if (!hasText(mediaType) || tmdbId == null || tmdbId <= 0 || !hasText(posterPath) || !isConfigured()) {
            return null;
        }
        String extension = extension(posterPath);
        String objectName = "tmdb/" + mediaType.trim().toLowerCase() + "/" + tmdbId
                + (season == null ? "" : "/season-" + season) + "/poster" + extension;
        try {
            ResponseEntity<byte[]> response = restTemplate.getForEntity(TMDB_IMAGE_BASE_URL + posterPath, byte[].class);
            byte[] body = response.getBody();
            if (!response.getStatusCode().is2xxSuccessful() || body == null || body.length == 0) {
                return null;
            }
            storeObject(objectName, body, contentType(extension));
            return objectName;
        } catch (Exception e) {
            log.warn("Failed to store TMDB poster {}", objectName, e);
            return null;
        }
    }

    public String storeUploadedPoster(String movieId, MultipartFile file) {
        if (!hasText(movieId) || file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Image file is required");
        }
        if (file.getSize() > 8 * 1024 * 1024L) {
            throw new IllegalArgumentException("Image must be smaller than 8 MB");
        }
        if (!isConfigured()) throw new IllegalArgumentException("Image storage is not configured");
        String safeMovieId = movieId.replaceAll("[^A-Za-z0-9._-]", "_");
        try {
            byte[] body = file.getBytes();
            ImageFormat format = detectImageFormat(body);
            if (format == null) {
                throw new IllegalArgumentException("Only valid JPEG, PNG, WebP or AVIF images are supported");
            }
            String objectName = "manual/" + safeMovieId + "/poster-" + UUID.randomUUID() + format.extension();
            storeObject(objectName, body, format.contentType());
            return objectName;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to store uploaded poster for movie {}", movieId, e);
            throw new IllegalArgumentException("Failed to store image");
        }
    }

    private ImageFormat detectImageFormat(byte[] body) {
        if (body.length >= 3 && (body[0] & 0xff) == 0xff && (body[1] & 0xff) == 0xd8
                && (body[2] & 0xff) == 0xff) {
            return new ImageFormat(".jpg", "image/jpeg");
        }
        byte[] pngSignature = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        if (body.length >= pngSignature.length
                && Arrays.equals(Arrays.copyOf(body, pngSignature.length), pngSignature)) {
            return new ImageFormat(".png", "image/png");
        }
        if (body.length >= 12 && ascii(body, 0, 4).equals("RIFF") && ascii(body, 8, 4).equals("WEBP")) {
            return new ImageFormat(".webp", "image/webp");
        }
        if (body.length >= 12 && ascii(body, 4, 4).equals("ftyp")) {
            String brand = ascii(body, 8, 4);
            if ("avif".equals(brand) || "avis".equals(brand)) {
                return new ImageFormat(".avif", "image/avif");
            }
        }
        return null;
    }

    private String ascii(byte[] body, int offset, int length) {
        return new String(body, offset, length, StandardCharsets.US_ASCII);
    }

    private record ImageFormat(String extension, String contentType) {
    }

    private void storeObject(String key, byte[] bytes, String contentType) throws Exception {
        String mode = storageMode();
        if (mode.equals("files")) {
            fileStore.put(key, bytes, contentType);
            return;
        }
        if (mode.equals("mirror")) {
            try (var input = new ByteArrayInputStream(bytes)) {
                fileStore.putMirrored(key, input, bytes.length, contentType, (blob, proposed) -> {
                    try {
                        ensureBucket();
                        io.minio.ObjectWriteResponse written;
                        try (var staged = Files.newInputStream(blob)) {
                            written = client().putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                                    .stream(staged, proposed.bytes(), -1).contentType(contentType).build());
                        }
                        StatObjectResponse observed = client().statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
                        if (!java.util.Objects.equals(written.etag(), observed.etag()) || observed.size() != proposed.bytes())
                            throw new IOException("Poster origin changed while mirroring");
                        return representation(observed);
                    } catch (Exception failure) { throw new IOException("Poster mirror write was not completed", failure); }
                });
            }
            return;
        }
        ensureBucket();
        try (var input = new ByteArrayInputStream(bytes)) {
            client().putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                    .stream(input, bytes.length, -1).contentType(contentType).build());
        }
    }

    static FilePosterStore.Representation representation(StatObjectResponse response) {
        Map<String, String> headers = new HashMap<>();
        for (String name : response.headers().names()) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (java.util.Set.of("cache-control", "content-disposition", "content-encoding", "content-language", "expires").contains(lower)
                    || lower.startsWith("x-amz-meta-")) headers.put(name, response.headers().get(name));
        }
        return new FilePosterStore.Representation(response.contentType(), response.etag(), response.lastModified().toInstant().toEpochMilli(), headers);
    }

    private void ensureBucket() throws Exception {
        boolean exists = client().bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        if (!exists) {
            client().makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        }
    }

    private MinioClient client() {
        if (minioClient == null) {
            String scheme = secure ? "https://" : "http://";
            String url = endpoint.startsWith("http://") || endpoint.startsWith("https://")
                    ? endpoint
                    : scheme + endpoint;
            minioClient = MinioClient.builder()
                    .endpoint(url)
                    .credentials(accessKey, secretKey)
                    .build();
        }
        return minioClient;
    }

    private boolean isConfigured() {
        if (storageMode().equals("files")) return fileStore != null;
        return hasText(endpoint) && hasText(accessKey) && hasText(secretKey) && hasText(bucket);
    }

    private String extension(String posterPath) {
        int queryIndex = posterPath.indexOf('?');
        String cleanPath = queryIndex >= 0 ? posterPath.substring(0, queryIndex) : posterPath;
        int dotIndex = cleanPath.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == cleanPath.length() - 1) {
            return ".jpg";
        }
        String extension = cleanPath.substring(dotIndex).toLowerCase();
        return extension.length() <= 8 ? extension : ".jpg";
    }

    private String contentType(String extension) {
        return switch (extension) {
            case ".png" -> "image/png";
            case ".webp" -> "image/webp";
            case ".avif" -> "image/avif";
            default -> "image/jpeg";
        };
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
