package com.gying.movie.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.QuarkShareResult;
import java.util.regex.Matcher;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class QuarkShareClient {

    private static final String TRANSFER_IMAGE_NAME = "救星小窝基地.jpg";
    private static final String BASE_URL = "https://drive-pc.quark.cn";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) quark-cloud-drive/3.14.2 Chrome/112.0.5615.165 Electron/24.1.3.8 Safari/537.36";
    private static final Pattern MEDIA_FILE_PATTERN = Pattern.compile(
            "(?i).+\\.(mp4|mkv|avi|mov|flv|wmv|webm|m4v|ts|m2ts|iso)$");
    private static final Pattern QUARK_SHARE_PWD_ID_PATTERN = Pattern.compile(
            "(?i)https?://pan\\.quark\\.cn/s/([A-Za-z0-9]+)");
    private static final int MEDIA_SCAN_MAX_DEPTH = 6;
    private static final int MEDIA_SCAN_PAGE_SIZE = 100;
    private static final int MEDIA_SCAN_MAX_PAGES = 20;

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final ResourceHubProperties properties;
    private final QuarkAutoSaveClient quarkAutoSaveClient;

    public QuarkShareClient(RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            ResourceHubProperties properties,
            QuarkAutoSaveClient quarkAutoSaveClient) {
        this.restTemplate = buildRestTemplate(restTemplateBuilder, Duration.ofSeconds(10), Duration.ofSeconds(30));
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.quarkAutoSaveClient = quarkAutoSaveClient;
    }

    private static RestTemplate buildRestTemplate(RestTemplateBuilder builder, Duration connectTimeout, Duration readTimeout) {
        RestTemplateBuilder configured = builder.setConnectTimeout(connectTimeout);
        if (configured != null) {
            RestTemplateBuilder withRead = configured.setReadTimeout(readTimeout);
            if (withRead != null) {
                RestTemplate built = withRead.build();
                if (built != null) return built;
            }
        }
        return builder.build();
    }

    private static long backoffInterval(int attemptIndex, long configuredMs) {
        long bounded = Math.max(configuredMs, 100);
        if (bounded <= 250) return bounded;
        if (attemptIndex == 0) return 250;
        if (attemptIndex == 1) return 500;
        return bounded;
    }

    JsonNode p2pRequest(String path, Map<String, Object> body) {
        JsonNode result = post(quarkAutoSaveClient.getPrimaryCookie(), path, body);
        ensureOk(result, "Quark P2P file operation failed");
        return result;
    }

    List<JsonNode> p2pChildren(String parent) {
        List<JsonNode> result = new ArrayList<>();
        String cookie = quarkAutoSaveClient.getPrimaryCookie();
        for (int page = 1; page <= 100; page++) {
            JsonNode response = get(cookie, "/1/clouddrive/file/sort", Map.of("pdir_fid", parent,
                    "_page", String.valueOf(page), "_size", "100", "_fetch_total", "1",
                    "_fetch_sub_dirs", "0", "sort", "file_type:asc,updated_at:desc"));
            ensureOk(response, "Quark P2P folder listing failed");
            JsonNode items = response.path("data").path("list");
            if (!items.isArray()) throw new IllegalStateException("Quark folder listing missing");
            items.forEach(result::add);
            if (items.size() < 100) return result;
        }
        throw new IllegalStateException("Quark P2P folder listing exceeded limit");
    }

    String p2pFolder(String preferredPath, String fallbackPath) {
        String parent = "0";
        if (hasText(preferredPath)) {
            parent = resolvePath(quarkAutoSaveClient.getPrimaryCookie(), preferredPath).fid();
        } else {
            if (!hasText(fallbackPath) || "/".equals(fallbackPath)) throw new IllegalArgumentException("Movie folder required");
            for (String segment : fallbackPath.split("/+")) {
                if (!segment.isBlank()) parent = p2pChildFolder(parent, segment);
            }
        }
        if ("0".equals(parent)) throw new IllegalStateException("P2P files cannot be stored in root");
        return p2pChildFolder(parent, "磁力种子");
    }

    private String p2pChildFolder(String parent, String name) {
        if (name.equals(".") || name.equals("..")) throw new IllegalArgumentException("Invalid folder segment");
        for (JsonNode child : p2pChildren(parent)) {
            if (child.path("dir").asBoolean() && name.equals(child.path("file_name").asText())) {
                return child.path("fid").asText();
            }
        }
        JsonNode data = p2pRequest("/1/clouddrive/file", Map.of("pdir_fid", parent,
                "file_name", name, "dir_path", "", "dir_init_lock", false)).path("data");
        String fid = data.path("fid").asText();
        if (fid.isBlank()) throw new IllegalStateException("Quark movie folder creation failed");
        return fid;
    }

    String p2pShare(String folder, String title) {
        if (!properties.getQuark().isShareEnabled()) throw new IllegalStateException("Quark sharing disabled");
        return createShare(quarkAutoSaveClient.getPrimaryCookie(), List.of(folder), title).getShareUrl();
    }

    public QuarkShareResult createShareForPath(String savePath, String title) {
        return createShareForPath(savePath, title, null);
    }

    public QuarkShareResult createShareForPath(String savePath, String title, String accountId) {
        if (!properties.getQuark().isShareEnabled()) {
            throw new IllegalStateException("Quark share creation is disabled");
        }
        String cookie = accountCookie(accountId);
        PathInfo pathInfo = resolvePath(cookie, savePath);
        String shareTitle = firstText(title, pathInfo.name(), "GYing Resource");
        QuarkShareResult result;
        try {
            result = createShare(cookie, List.of(pathInfo.fid()), shareTitle);
        } catch (QuarkShareRejectedException rejected) {
            List<String> mediaFids = findMediaFids(cookie, pathInfo.fid(), 0, new HashSet<>());
            mediaFids.removeAll(rejected.invalidFids());
            if (mediaFids.isEmpty()) {
                throw rejected;
            }
            String imageFid = findTransferImageFid(cookie, pathInfo.fid());
            if (imageFid != null && rejected.invalidFids().contains(imageFid)) imageFid = null;
            result = createShareExcludingRejected(cookie, mediaFids, imageFid, shareTitle);
        }
        result.setFid(pathInfo.fid());
        return result;
    }

    private QuarkShareResult createShareExcludingRejected(
            String cookie,
            List<String> initialFids,
            String imageFid,
            String title) {
        // Keep videos separate from the companion image: never publish an image-only resource.
        List<String> fids = new ArrayList<>(initialFids);
        for (int attempt = 0; attempt < 3 && !fids.isEmpty(); attempt++) {
            try {
                List<String> shareFids = new ArrayList<>(fids);
                if (hasText(imageFid)) shareFids.add(imageFid);
                return createShare(cookie, shareFids, title);
            } catch (QuarkShareRejectedException rejected) {
                boolean changed = fids.removeAll(rejected.invalidFids());
                if (imageFid != null && rejected.invalidFids().contains(imageFid)) {
                    imageFid = null;
                    changed = true;
                }
                if (!changed) throw rejected;
            }
        }
        throw new IllegalStateException("Saved Quark folder has no shareable media files");
    }

    private QuarkShareResult createShare(String cookie, List<String> fids, String title) {
        String taskId = createShareTask(cookie, fids, title, properties.getQuark().getShareExpiredType());
        String shareId = pollShareId(cookie, taskId);
        return submitShare(cookie, shareId);
    }

    /** Copies the account-owned image, never moving it or taking an image from the source share. */
    public void ensureTransferImage(String folderFid) {
        ensureTransferImage(folderFid, null);
    }

    public void ensureTransferImage(String folderFid, String accountId) {
        if (!hasText(folderFid)) {
            throw new IllegalArgumentException("Quark transfer folder id is required");
        }
        String cookie = accountCookie(accountId);
        if (hasText(findTransferImageFid(cookie, folderFid))) {
            return;
        }
        String sourceFid = findTransferImageFid(cookie, "0");
        if (!hasText(sourceFid)) {
            throw new IllegalStateException("Quark transfer image is missing from /" + TRANSFER_IMAGE_NAME);
        }
        // Account-file copy uses filelist/action_type, not the share-save fid_list contract.
        JsonNode response = post(cookie, "/1/clouddrive/file/copy", Map.of(
                "action_type", 1, "filelist", List.of(sourceFid),
                "to_pdir_fid", folderFid, "exclude_fids", List.of()));
        ensureOk(response, "copy Quark transfer image failed");
        String taskId = response.path("data").path("task_id").asText(null);
        int attempts = Math.max(properties.getQuark().getSharePollAttempts(), 1);
        long intervalMs = Math.max(properties.getQuark().getSharePollIntervalMs(), 100);
        boolean copyComplete = !hasText(taskId);
        for (int index = 0; index < attempts; index++) {
            if (!copyComplete) {
                JsonNode task = get(cookie, "/1/clouddrive/task",
                        Map.of("task_id", taskId, "retry_index", String.valueOf(index)));
                ensureOk(task, "copy Quark transfer image failed");
                int status = task.path("data").path("status").asInt(0);
                if (status == 3) {
                    throw new IllegalStateException("Quark transfer image copy task failed");
                }
                copyComplete = status == 2;
            }
            if (copyComplete && hasText(findTransferImageFid(cookie, folderFid))) {
                return;
            }
            if (index + 1 < attempts) {
                sleep(backoffInterval(index, intervalMs));
            }
        }
        throw new IllegalStateException("Quark transfer image was not copied to the destination: "
                + TRANSFER_IMAGE_NAME);
    }

    private String findTransferImageFid(String cookie, String folderFid) {
        for (int page = 1; page <= MEDIA_SCAN_MAX_PAGES; page++) {
            JsonNode response = get(cookie, "/1/clouddrive/file/sort", Map.of(
                    "pdir_fid", folderFid, "_page", String.valueOf(page),
                    "_size", String.valueOf(MEDIA_SCAN_PAGE_SIZE), "_fetch_total", "1",
                    "_fetch_sub_dirs", "0", "sort", "file_type:asc,updated_at:desc"));
            ensureOk(response, "find Quark transfer image failed");
            JsonNode data = response.path("data");
            JsonNode files = firstArray(data.path("list"), data.path("items"), data.path("files"));
            if (files == null || files.isEmpty()) return null;
            for (JsonNode file : files) {
                if (!file.path("dir").asBoolean(false)
                        && TRANSFER_IMAGE_NAME.equals(file.path("file_name").asText())) {
                    String fid = file.path("fid").asText(null);
                    if (!hasText(fid)) throw new IllegalStateException("Quark transfer image has no file id");
                    return fid;
                }
            }
            if (files.size() < MEDIA_SCAN_PAGE_SIZE) return null;
        }
        throw new IllegalStateException("Quark transfer image lookup exceeded the folder page limit");
    }

    public FolderContentCheck checkFolderContent(String savePath) {
        return checkFolderContent(savePath, null);
    }

    public FolderContentCheck checkFolderContent(String savePath, String accountId) {
        String cookie = accountCookie(accountId);
        PathInfo pathInfo = resolvePath(cookie, savePath);
        int mediaFileCount = findMediaFiles(cookie, pathInfo.fid(), 0, new HashSet<>());
        return new FolderContentCheck(pathInfo.fid(), pathInfo.name(), mediaFileCount > 0, mediaFileCount);
    }

    public FolderContentCheck waitForFolderContent(String savePath, int attempts, long intervalMs) {
        return waitForFolderContent(savePath, attempts, intervalMs, null);
    }

    public FolderContentCheck waitForFolderContent(String savePath, int attempts, long intervalMs, String accountId) {
        int safeAttempts = Math.max(attempts, 1);
        FolderContentCheck lastCheck = null;
        for (int index = 0; index < safeAttempts; index++) {
            lastCheck = checkFolderContent(savePath, accountId);
            if (lastCheck.hasContent()) {
                return lastCheck;
            }
            if (index + 1 < safeAttempts) {
                sleep(backoffInterval(index, intervalMs));
            }
        }
        return lastCheck;
    }

    private String accountCookie(String accountId) {
        return accountId == null ? quarkAutoSaveClient.getPrimaryCookie() : quarkAutoSaveClient.getAccountCookie(accountId);
    }

    public record MaterialFolder(String fid, Map<String, String> fileIds) {}

    /** The helper accepts only quark-<number> in the existing temporary root. */
    public MaterialFolder inspectMaterials(String path, String owner, List<MaterialFiles.Entry> plan) {
        if (owner == null || !owner.matches("[a-f0-9]{64}") || path == null
                || !path.matches("/[^\\\\%\\r\\n]+/quark-[1-9][0-9]*") || path.contains("..") || path.contains("//")) {
            throw new IllegalStateException("QUARK_MATERIAL_PATH_CHANGED");
        }
        String cookie = accountCookie(owner);
        JsonNode response = post(cookie, "/1/clouddrive/file/info/path_list", Map.of("file_path", List.of(path), "namespace", "0"));
        ensureOk(response, "QUARK_MATERIAL_LOOKUP_FAILED");
        JsonNode data = response.path("data");
        if (!data.isArray() || data.size() > 1) throw new IllegalStateException("QUARK_MATERIAL_PATH_CHANGED");
        if (data.isEmpty()) return null;
        JsonNode folder = data.get(0);
        String fid = folder.path("fid").asText("");
        if (!path.equals(folder.path("file_path").asText()) || !fid.matches("[a-zA-Z0-9_-]{1,128}") || "0".equals(fid)
                || !folder.path("dir").asBoolean(true)) throw new IllegalStateException("QUARK_MATERIAL_PATH_CHANGED");
        Map<String, String> ids = new LinkedHashMap<>();
        if (plan != null) {
            Map<String, MaterialFiles.Entry> expected = new LinkedHashMap<>();
            for (var item : plan) expected.put(item.path(), item);
            if (expected.isEmpty() || expected.size() != plan.size()) throw new IllegalStateException("QUARK_MATERIAL_TREE_CHANGED");
            readMaterialFolder(cookie, fid, "", expected, ids);
            if (ids.containsValue(fid) || new HashSet<>(ids.values()).size() != ids.size()) {
                throw new IllegalStateException("QUARK_MATERIAL_TREE_CHANGED");
            }
        }
        return new MaterialFolder(fid, Map.copyOf(ids));
    }

    private void readMaterialFolder(String cookie, String fid, String prefix,
            Map<String, MaterialFiles.Entry> expected, Map<String, String> ids) {
        for (int page = 1; page <= MEDIA_SCAN_MAX_PAGES; page++) {
            JsonNode data = get(cookie, "/1/clouddrive/file/sort", Map.of("pdir_fid", fid,
                    "_page", Integer.toString(page), "_size", Integer.toString(MEDIA_SCAN_PAGE_SIZE), "_fetch_total", "1", "_fetch_sub_dirs", "0",
                    "sort", "file_type:asc,updated_at:desc"));
            ensureOk(data, "QUARK_MATERIAL_LIST_FAILED");
            JsonNode entries = data.path("data").path("list");
            if (!entries.isArray()) throw new IllegalStateException("QUARK_MATERIAL_LIST_FAILED");
            for (JsonNode row : entries) {
                String name = row.path("file_name").asText("");
                String path = prefix + name;
                var item = expected.get(path);
                String id = row.path("fid").asText("");
                if (item == null || name.contains("/") || !hasText(id) || "0".equals(id) || ids.put(path, id) != null
                        || !row.path("dir").isBoolean() || item.directory() != row.path("dir").asBoolean()
                        || !item.directory() && item.size() != row.path("size").asLong(-1)) {
                    throw new IllegalStateException("QUARK_MATERIAL_TREE_CHANGED");
                }
                if (item.directory()) readMaterialFolder(cookie, id, path + "/", expected, ids);
            }
            if (entries.size() < MEDIA_SCAN_PAGE_SIZE) return;
        }
        throw new IllegalStateException("QUARK_MATERIAL_SCAN_LIMIT");
    }

    public String startMaterialShare(String owner, MaterialFolder folder, String title) {
        if (!properties.getQuark().isShareEnabled() || folder.fileIds().isEmpty()) {
            throw new IllegalStateException("QUARK_MATERIAL_SHARE_DISABLED");
        }
        return createShareTask(accountCookie(owner), List.of(folder.fid()), title, 2);
    }

    public String materialShareId(String owner, String taskId) {
        String shareId = pollShareId(accountCookie(owner), taskId);
        if (!hasText(shareId) || !shareId.matches("[a-zA-Z0-9_-]{1,128}")) {
            throw new IllegalStateException("QUARK_MATERIAL_SHARE_RESPONSE_INVALID");
        }
        return shareId;
    }

    public String materialShareUrl(String owner, String shareId) {
        if (!hasText(shareId) || !shareId.matches("[a-zA-Z0-9_-]{1,128}")) {
            throw new IllegalStateException("QUARK_MATERIAL_SHARE_RESPONSE_INVALID");
        }
        return submitShare(accountCookie(owner), shareId).getShareUrl();
    }

    public void trashMaterialFolder(String owner, String path, List<MaterialFiles.Entry> plan, MaterialFolder expected) {
        if (expected == null || !expected.equals(inspectMaterials(path, owner, plan))) {
            throw new IllegalStateException("QUARK_MATERIAL_TREE_CHANGED");
        }
        JsonNode deleted = post(accountCookie(owner), "/1/clouddrive/file/delete", Map.of(
                "action_type", 2, "filelist", List.of(expected.fid()), "exclude_fids", List.of()));
        ensureOk(deleted, "QUARK_MATERIAL_TRASH_FAILED");
    }

    /** QQ cleanup goes to the recycle bin of the recorded owner, never to another configured account. */
    public void trashPath(String path, String accountId) {
        if (path == null || !path.matches("/[^\\\\%\\r\\n]+/quark-[1-9][0-9]*")
                || path.contains("..") || path.contains("//")) {
            throw new IllegalStateException("QQ Quark cleanup refused: invalid temporary path");
        }
        if (accountId == null || !accountId.matches("[a-f0-9]{64}")) {
            throw new IllegalStateException("QQ Quark cleanup refused: account owner is missing or invalid");
        }
        String cookie = accountCookie(accountId);
        JsonNode body = post(cookie, "/1/clouddrive/file/info/path_list", Map.of("file_path", List.of(path), "namespace", "0"));
        ensureOk(body, "resolve QQ Quark cleanup path failed");
        JsonNode data = body.path("data");
        if (!data.isArray()) throw new IllegalStateException("QQ Quark cleanup path response is invalid");
        if (data.isEmpty()) return;
        String fid = data.get(0).path("fid").asText(null);
        if (!hasText(fid) || "0".equals(fid)) throw new IllegalStateException("QQ Quark cleanup folder id is invalid");
        JsonNode deleted = post(cookie, "/1/clouddrive/file/delete", Map.of(
                "action_type", 2, "filelist", List.of(fid), "exclude_fids", List.of()));
        ensureOk(deleted, "QQ Quark temporary file deletion failed");
    }

    private int findMediaFiles(String cookie, String folderFid, int depth, Set<String> visited) {
        if (depth > MEDIA_SCAN_MAX_DEPTH || !visited.add(folderFid)) {
            return 0;
        }
        for (int page = 1; page <= MEDIA_SCAN_MAX_PAGES; page++) {
            JsonNode body = get(cookie, "/1/clouddrive/file/sort", Map.of(
                    "pdir_fid", folderFid,
                    "_page", String.valueOf(page),
                    "_size", String.valueOf(MEDIA_SCAN_PAGE_SIZE),
                    "_fetch_total", "1",
                    "_fetch_sub_dirs", "0",
                    "sort", "file_type:asc,updated_at:desc"));
            ensureOk(body, "list Quark folder failed");
            JsonNode data = body.path("data");
            JsonNode list = firstArray(data.path("list"), data.path("items"), data.path("files"));
            if (list == null || list.isEmpty()) {
                break;
            }
            for (JsonNode item : list) {
                if (!item.path("dir").asBoolean(false)
                        && MEDIA_FILE_PATTERN.matcher(item.path("file_name").asText("")).matches()) {
                    return 1;
                }
            }
            if (depth < MEDIA_SCAN_MAX_DEPTH) {
                for (JsonNode item : list) {
                    String childFid = item.path("fid").asText(null);
                    if (item.path("dir").asBoolean(false)
                            && hasText(childFid)
                            && findMediaFiles(cookie, childFid, depth + 1, visited) > 0) {
                        return 1;
                    }
                }
            }
            if (list.size() < MEDIA_SCAN_PAGE_SIZE) {
                break;
            }
        }
        return 0;
    }

    private List<String> findMediaFids(String cookie, String folderFid, int depth, Set<String> visited) {
        List<String> mediaFids = new ArrayList<>();
        if (depth > MEDIA_SCAN_MAX_DEPTH || !visited.add(folderFid)) {
            return mediaFids;
        }
        for (int page = 1; page <= MEDIA_SCAN_MAX_PAGES; page++) {
            JsonNode body = get(cookie, "/1/clouddrive/file/sort", Map.of(
                    "pdir_fid", folderFid,
                    "_page", String.valueOf(page),
                    "_size", String.valueOf(MEDIA_SCAN_PAGE_SIZE),
                    "_fetch_total", "1",
                    "_fetch_sub_dirs", "0",
                    "sort", "file_type:asc,updated_at:desc"));
            ensureOk(body, "list Quark folder failed");
            JsonNode list = firstArray(body.path("data").path("list"),
                    body.path("data").path("items"), body.path("data").path("files"));
            if (list == null || list.isEmpty()) {
                break;
            }
            for (JsonNode item : list) {
                String fid = item.path("fid").asText(null);
                String fileName = item.path("file_name").asText("");
                if (!item.path("dir").asBoolean(false) && hasText(fid)
                        && MEDIA_FILE_PATTERN.matcher(fileName).matches()) {
                    mediaFids.add(fid);
                }
            }
            if (depth < MEDIA_SCAN_MAX_DEPTH) {
                for (JsonNode item : list) {
                    String childFid = item.path("fid").asText(null);
                    if (item.path("dir").asBoolean(false) && hasText(childFid)) {
                        mediaFids.addAll(findMediaFids(cookie, childFid, depth + 1, visited));
                    }
                }
            }
            if (list.size() < MEDIA_SCAN_PAGE_SIZE) {
                break;
            }
        }
        return mediaFids;
    }

    private PathInfo resolvePath(String cookie, String savePath) {
        String normalizedPath = normalizePath(savePath);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("file_path", List.of(normalizedPath));
        payload.put("namespace", "0");
        JsonNode body = post(cookie, "/1/clouddrive/file/info/path_list", payload);
        ensureOk(body, "resolve Quark save path failed");
        JsonNode data = body.path("data");
        if (!data.isArray() || data.isEmpty()) {
            throw new IllegalStateException("Quark save path does not exist: " + normalizedPath);
        }
        JsonNode item = data.get(0);
        String fid = item.path("fid").asText(null);
        if (fid == null || fid.isBlank()) {
            throw new IllegalStateException("Quark save path fid is empty: " + normalizedPath);
        }
        return new PathInfo(fid, item.path("file_name").asText(lastPathSegment(normalizedPath)));
    }

    private String createShareTask(String cookie, List<String> fids, String title, int expiryType) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fid_list", fids);
        payload.put("title", title);
        payload.put("url_type", properties.getQuark().getShareUrlType());
        payload.put("expired_type", expiryType);
        if (properties.getQuark().getShareUrlType() == 2 && hasText(properties.getQuark().getSharePasscode())) {
            payload.put("passcode", properties.getQuark().getSharePasscode().trim());
        }
        JsonNode body = post(cookie, "/1/clouddrive/share", payload);
        ensureOk(body, "create Quark share task failed");
        String taskId = body.path("data").path("task_id").asText(null);
        if (!hasText(taskId)) {
            throw new IllegalStateException("create Quark share task response missing task_id");
        }
        return taskId;
    }

    private String pollShareId(String cookie, String taskId) {
        int attempts = Math.max(properties.getQuark().getSharePollAttempts(), 1);
        long intervalMs = Math.max(properties.getQuark().getSharePollIntervalMs(), 100);
        for (int i = 0; i < attempts; i++) {
            JsonNode body = get(cookie, "/1/clouddrive/task",
                    Map.of("task_id", taskId, "retry_index", String.valueOf(i)));
            if (body.path("code").asInt(-1) == 0 || body.path("status").asInt(-1) == 200) {
                String shareId = findTextByField(body, "share_id", "shareId");
                if (hasText(shareId)) {
                    return shareId;
                }
            }
            if (body.path("data").path("status").asInt(0) == 3
                    || (body.has("code") && body.path("code").asInt(0) != 0)) {
                throw new QuarkShareRejectedException(
                        firstText(body.path("message").asText(null), "Quark share task failed"),
                        findTextArrayByField(body, "invalid_fids"));
            }
            if (i + 1 < attempts) {
                sleep(backoffInterval(i, intervalMs));
            }
        }
        throw new IllegalStateException("Quark share task did not return share_id");
    }

    private QuarkShareResult submitShare(String cookie, String shareId) {
        JsonNode body = post(cookie, "/1/clouddrive/share/password", Map.of("share_id", shareId));
        ensureOk(body, "submit Quark share failed");
        String shareUrl = findTextByField(body, "share_url", "shareUrl");
        if (!hasText(shareUrl)) {
            throw new IllegalStateException("submit Quark share response missing share_url");
        }
        String passcode = findTextByField(body, "passcode", "pwd", "password");
        QuarkShareResult result = new QuarkShareResult();
        result.setShareUrl(hasText(passcode) ? shareUrl + "?pwd=" + passcode : shareUrl);
        result.setTitle(findTextByField(body, "title"));
        return result;
    }

    private String findTextByField(JsonNode node, String... fieldNames) {
        if (node == null || node.isMissingNode() || node.isNull() || fieldNames == null) {
            return null;
        }
        if (node.isObject()) {
            for (String fieldName : fieldNames) {
                JsonNode value = node.get(fieldName);
                if (value != null && value.isValueNode() && hasText(value.asText(null))) {
                    return value.asText().trim();
                }
            }
            var fields = node.fields();
            while (fields.hasNext()) {
                String found = findTextByField(fields.next().getValue(), fieldNames);
                if (hasText(found)) {
                    return found;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                String found = findTextByField(child, fieldNames);
                if (hasText(found)) {
                    return found;
                }
            }
        }
        return null;
    }

    private Set<String> findTextArrayByField(JsonNode node, String fieldName) {
        Set<String> values = new HashSet<>();
        collectTextArrayByField(node, fieldName, values);
        return values;
    }

    private void collectTextArrayByField(JsonNode node, String fieldName, Set<String> values) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            JsonNode field = node.get(fieldName);
            if (field != null && field.isArray()) {
                for (JsonNode value : field) {
                    if (value.isValueNode() && hasText(value.asText(null))) {
                        values.add(value.asText().trim());
                    }
                }
            }
            var fields = node.fields();
            while (fields.hasNext()) {
                collectTextArrayByField(fields.next().getValue(), fieldName, values);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectTextArrayByField(child, fieldName, values);
            }
        }
    }

    private JsonNode get(String cookie, String path, Map<String, String> extraParams) {
        String url = baseUrl(path, extraParams);
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(headers(cookie)), String.class);
            return objectMapper.readTree(response.getBody());
        } catch (RestClientResponseException e) {
            throw httpFailure("GET", path, e);
        } catch (RestClientException e) {
            throw new IllegalStateException("Quark GET " + path + " request failed ("
                    + e.getClass().getSimpleName() + ")");
        } catch (Exception e) {
            throw new IllegalStateException("Quark GET " + path + " response parse failed");
        }
    }

    private JsonNode post(String cookie, String path, Object payload) {
        String url = baseUrl(path, Map.of());
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(url,
                    new HttpEntity<>(payload, headers(cookie)), String.class);
            return objectMapper.readTree(response.getBody());
        } catch (RestClientResponseException e) {
            throw httpFailure("POST", path, e);
        } catch (RestClientException e) {
            throw new IllegalStateException("Quark POST " + path + " request failed ("
                    + e.getClass().getSimpleName() + ")");
        } catch (Exception e) {
            throw new IllegalStateException("Quark POST " + path + " response parse failed");
        }
    }

    private IllegalStateException httpFailure(String method, String path, RestClientResponseException error) {
        String code = "";
        try {
            JsonNode body = objectMapper.readTree(error.getResponseBodyAsString());
            if (body != null && body.path("code").isIntegralNumber()) {
                code = ", upstream code " + body.path("code").asText();
            }
        } catch (Exception ignored) {
            // HTML/proxy responses have no structured provider code.
        }
        // Never expose raw response bodies, cookies, query strings or share URLs in task errors.
        return new IllegalStateException("Quark " + method + " " + path
                + " failed: HTTP " + error.getStatusCode().value() + code);
    }

    private String baseUrl(String path, Map<String, String> extraParams) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(BASE_URL)
                .path(path)
                .queryParam("pr", "ucpro")
                .queryParam("fr", "pc")
                .queryParam("uc_param_str", "")
                .queryParam("__dt", ThreadLocalRandom.current().nextInt(600, 10000))
                .queryParam("__t", System.currentTimeMillis());
        extraParams.forEach(builder::queryParam);
        return builder.toUriString();
    }

    private HttpHeaders headers(String cookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("User-Agent", USER_AGENT);
        headers.set("Origin", "https://pan.quark.cn");
        headers.set("Referer", "https://pan.quark.cn/");
        headers.set("Accept-Language", "zh-CN,zh;q=0.9");
        headers.set(HttpHeaders.COOKIE, cookie);
        return headers;
    }

    private void ensureOk(JsonNode body, String message) {
        if (body.has("code") && body.path("code").asInt(-1) == 0) {
            return;
        }
        if (!body.has("code") && body.path("status").asInt(-1) == 200) {
            return;
        }
        throw new IllegalStateException(body.path("message").asText(message));
    }

    private String normalizePath(String savePath) {
        String path = firstText(savePath, "/");
        path = path.replace('\\', '/').replaceAll("/+", "/");
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private String lastPathSegment(String path) {
        int index = path.lastIndexOf('/');
        return index >= 0 ? path.substring(index + 1) : path;
    }

    private void sleep(long intervalMs) {
        try {
            Thread.sleep(intervalMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while polling Quark share task", e);
        }
    }

    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (hasText(value)) {
                return value.trim();
            }
        }
        return null;
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private JsonNode firstArray(JsonNode... values) {
        for (JsonNode value : values) {
            if (value != null && value.isArray()) {
                return value;
            }
        }
        return null;
    }

    private record PathInfo(String fid, String name) {
    }

    private static final class QuarkShareRejectedException extends IllegalStateException {
        private final Set<String> invalidFids;

        private QuarkShareRejectedException(String message, Set<String> invalidFids) {
            super(message);
            this.invalidFids = invalidFids == null ? Set.of() : Set.copyOf(invalidFids);
        }

        private Set<String> invalidFids() {
            return invalidFids;
        }
    }

    /**
     * Read-only anonymous verification that a Quark share link both resolves a valid stoken
     * and still lists at least one file/folder (catches shares whose files were deleted into
     * Recycle Bin, which still return code=0 on the token endpoint).
     * Returns null when the URL is not a Quark share or the check is indeterminate.
     */
    public LinkCheckResult verifyAnonymousShareNotEmpty(String shareUrl) {
        if (!hasText(shareUrl)) return null;
        Matcher matcher = QUARK_SHARE_PWD_ID_PATTERN.matcher(shareUrl.trim());
        if (!matcher.find()) return null;
        String pwdId = matcher.group(1);
        try {
            String passcode = UriComponentsBuilder.fromUriString(shareUrl).build().getQueryParams().getFirst("pwd");
            HttpHeaders tokenHeaders = new HttpHeaders();
            tokenHeaders.setContentType(MediaType.APPLICATION_JSON);
            tokenHeaders.set(HttpHeaders.USER_AGENT, USER_AGENT);
            String tokenUrl = UriComponentsBuilder.fromHttpUrl(BASE_URL + "/1/clouddrive/share/sharepage/token")
                    .queryParam("pr", "ucpro").queryParam("fr", "pc").toUriString();
            ResponseEntity<String> tokenResp = restTemplate.exchange(
                    tokenUrl, HttpMethod.POST,
                    new HttpEntity<>(Map.of("pwd_id", pwdId, "passcode", hasText(passcode) ? passcode : ""), tokenHeaders),
                    String.class);
            JsonNode tokenJson = objectMapper.readTree(tokenResp.getBody() == null ? "{}" : tokenResp.getBody());
            int tokenCode = tokenJson.path("code").asInt(-1);
            if (tokenCode != 0) {
                String msg = firstText(tokenJson.path("message").asText(null), "Quark share token invalid");
                return new LinkCheckResult(shareUrl, true, false, msg);
            }
            String stoken = tokenJson.path("data").path("stoken").asText(null);
            if (!hasText(stoken)) return null;

            HttpHeaders detailHeaders = new HttpHeaders();
            detailHeaders.set(HttpHeaders.USER_AGENT, USER_AGENT);
            // Encode stoken explicitly and pass a URI so RestTemplate does not leave '+' unencoded
            // (which Quark rejects with HTTP 400 code=14001 "Bad Parameter: [非法token]") or double-encode '%'.
            URI detailUri = URI.create(BASE_URL + "/1/clouddrive/share/sharepage/detail"
                    + "?pr=ucpro&fr=pc"
                    + "&pwd_id=" + URLEncoder.encode(pwdId, StandardCharsets.UTF_8)
                    + "&stoken=" + URLEncoder.encode(stoken, StandardCharsets.UTF_8)
                    + "&pdir_fid=0&force=0&_page=1&_size=1");
            ResponseEntity<String> detailResp = restTemplate.exchange(
                    detailUri, HttpMethod.GET, new HttpEntity<>(detailHeaders), String.class);
            JsonNode detailJson = objectMapper.readTree(detailResp.getBody() == null ? "{}" : detailResp.getBody());
            int detailCode = detailJson.path("code").asInt(-1);
            if (detailCode != 0) {
                if (detailCode == 14001) return null;
                String msg = firstText(detailJson.path("message").asText(null), "Quark share detail invalid");
                return new LinkCheckResult(shareUrl, true, false, msg);
            }
            JsonNode list = detailJson.path("data").path("list");
            if (!list.isArray()) return null;
            if (list.isEmpty()) {
                return new LinkCheckResult(shareUrl, true, false, "Quark share is empty (files deleted or moved)");
            }
            return new LinkCheckResult(shareUrl, true, true, "Quark share verified non-empty");
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().is4xxClientError()) {
                try {
                    JsonNode err = objectMapper.readTree(ex.getResponseBodyAsString());
                    int code = err.path("code").asInt(-1);
                    String msg = firstText(err.path("message").asText(null), "Quark share unavailable");
                    if (code == 14001 || msg.contains("Bad Parameter")) return null;
                    if (code > 0) {
                        return new LinkCheckResult(shareUrl, true, false, msg);
                    }
                } catch (Exception ignored) { /* indeterminate */ }
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    public record FolderContentCheck(String fid, String name, boolean hasContent, int itemCount) {
    }
}
