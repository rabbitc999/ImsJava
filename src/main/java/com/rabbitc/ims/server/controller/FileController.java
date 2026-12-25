package com.rabbitc.ims.server.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.FileAccessService;
import com.rabbitc.ims.core.service.FileService;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 管理端文件、头像与业务记录附件接口。
 *
 * <p>公开裸地址仅供图片标签引用，私有文件必须通过鉴权下载接口访问；
 * 控制器负责提取上传内容、认证头与来源地址，业务层不依赖 HTTP 类型。
 */
@RestController
public class FileController {

    /** 文件服务。 */
    private final FileService files;
    /** 公共业务支撑服务。 */
    private final FileAccessService access;
    /** JSON 解析器，用于读取附件附带的字段信息。 */
    private final ObjectMapper mapper;

    /**
     * 装配文件控制器。
     *
     * @param files 文件服务
     * @param access 公共业务支撑服务
     * @param mapper JSON 解析器
     */
    public FileController(FileService files, FileAccessService access, ObjectMapper mapper) {
        this.files = files;
        this.access = access;
        this.mapper = mapper;
    }

    /** POST /api/files：上传文件并获取访问地址。 */
    @PostMapping("/api/files")
    public Map<String, Object> upload(HttpServletRequest request,
                                      @RequestParam(value = "chatPrivate", required = false, defaultValue = "false") boolean chatPrivate,
                                      @RequestPart(value = "file", required = false) MultipartFile file) {
        FileService.StoredFile stored = files.upload(admin(request), nameOf(file), contentTypeOf(file),
            bytesOf(file), chatPrivate, clientIp(request));
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("id", stored.id());
        out.put("name", stored.name());
        out.put("contentType", stored.contentType());
        out.put("size", stored.size());
        out.put("url", stored.url());
        return out;
    }

    /** GET /api/files/{id}/raw：公开读取文件内容，供图片标签直接引用。 */
    @GetMapping("/api/files/{id}/raw")
    public ResponseEntity<byte[]> raw(@PathVariable("id") String id) {
        FileService.Download download = files.raw(id);
        return fileResponse(download.data(), download.contentType(), download.name(), false, false);
    }

    /** GET /api/files/{id}/download：鉴权下载文件，禁止缓存。 */
    @GetMapping("/api/files/{id}/download")
    public ResponseEntity<byte[]> download(HttpServletRequest request,
                                           @PathVariable("id") String id) {
        FileService.Download download = files.download(admin(request), id);
        return fileResponse(download.data(), download.contentType(), download.name(), true, false);
    }

    /** DELETE /api/files/{id}：删除文件及其存储内容。 */
    @DeleteMapping("/api/files/{id}")
    public Map<String, Object> delete(HttpServletRequest request,
                                      @PathVariable("id") String id) {
        files.delete(admin(request), id, clientIp(request));
        return Map.of("ok", true);
    }

    /** POST /api/profile/avatar：上传当前用户头像。 */
    @PostMapping("/api/profile/avatar")
    public Map<String, Object> uploadAvatar(HttpServletRequest request,
                                            @RequestPart(value = "file", required = false) MultipartFile file) {
        String url = files.uploadAvatar(admin(request), nameOf(file), contentTypeOf(file),
            bytesOf(file), clientIp(request));
        return Map.of("avatarUrl", url);
    }

    /** DELETE /api/profile/avatar：清空当前用户头像。 */
    @DeleteMapping("/api/profile/avatar")
    public Map<String, Object> clearAvatar(HttpServletRequest request) {
        files.clearAvatar(admin(request), clientIp(request));
        return Map.of("avatarUrl", "");
    }

    /** GET /api/models/{model}/{recordId}/attachments：列出业务记录附件。 */
    @GetMapping("/api/models/{model}/{recordId}/attachments")
    public List<Map<String, Object>> recordAttachments(HttpServletRequest request,
                                                       @PathVariable("model") String model,
                                                       @PathVariable("recordId") String recordId) {
        return files.recordAttachments(admin(request), model, recordId);
    }

    /** POST /api/models/{model}/{recordId}/attachments：给业务记录添加附件。 */
    @PostMapping("/api/models/{model}/{recordId}/attachments")
    public Map<String, Object> attachRecord(HttpServletRequest request,
                                            @PathVariable("model") String model,
                                            @PathVariable("recordId") String recordId,
                                            @RequestPart(value = "file", required = false) MultipartFile file,
                                            @RequestPart(value = "values", required = false) String values) {
        return files.attachRecord(admin(request), model, recordId, nameOf(file), contentTypeOf(file),
            bytesOf(file), parseValues(values), clientIp(request));
    }

    /** GET /api/models/{model}/{recordId}/attachments/{attachmentId}/download：鉴权下载记录附件。 */
    @GetMapping("/api/models/{model}/{recordId}/attachments/{attachmentId}/download")
    public ResponseEntity<byte[]> downloadRecordAttachment(HttpServletRequest request,
                                                            @PathVariable("model") String model,
                                                            @PathVariable("attachmentId") String attachmentId) {
        FileService.Download download = files.downloadRecordAttachment(admin(request), model, attachmentId);
        return fileResponse(download.data(), download.contentType(), download.name(), true, true);
    }

    /** DELETE /api/models/{model}/{recordId}/attachments/{attachmentId}：解除并删除记录附件。 */
    @DeleteMapping("/api/models/{model}/{recordId}/attachments/{attachmentId}")
    public Map<String, Object> detachRecord(HttpServletRequest request,
                                            @PathVariable("model") String model,
                                            @PathVariable("attachmentId") String attachmentId) {
        files.detachRecord(admin(request), model, attachmentId, clientIp(request));
        return Map.of("ok", true);
    }

    /** 生成统一文件内容响应与下载头，私有附件不允许缓存。 */
    public static ResponseEntity<byte[]> fileResponse(byte[] data, String contentType, String name,
                                                      boolean attachment, boolean privateFile) {
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(contentType == null || contentType.isBlank()
                ? "application/octet-stream" : contentType);
        } catch (Exception ignored) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        String safeName = (name == null ? "未命名文件" : name)
            .replace("\r", "").replace("\n", "").replace("\"", "");
        String encoded = URLEncoder.encode(safeName, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
            .contentType(mediaType)
            .header(HttpHeaders.CONTENT_DISPOSITION,
                (attachment ? "attachment" : "inline") + "; filename*=UTF-8''" + encoded)
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CACHE_CONTROL, privateFile ? "no-store" : "public, max-age=86400")
            .body(data == null ? new byte[0] : data);
    }

    /** 从请求头重建管理端权限快照并要求达到管理员等级。 */
    private PermissionSnapshot admin(HttpServletRequest request) {
        return access.requireAdmin(request.getHeader("Authorization"));
    }

    /** 解析附件附带的 JSON 字段信息，格式非法或缺失时返回 null。 */
    private Map<String, Object> parseValues(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(raw, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw ApiError.badRequest("附件信息格式不正确");
        }
    }

    /** 读取上传文件名，缺失时返回默认名称。 */
    private static String nameOf(MultipartFile file) {
        return file == null || file.getOriginalFilename() == null || file.getOriginalFilename().isBlank()
            ? "未命名文件" : file.getOriginalFilename();
    }

    /** 读取上传文件类型，缺失时返回通用二进制类型。 */
    private static String contentTypeOf(MultipartFile file) {
        return file == null || file.getContentType() == null || file.getContentType().isBlank()
            ? "application/octet-stream" : file.getContentType();
    }

    /** 读取上传文件字节，无法读取时转中文业务错误。 */
    private static byte[] bytesOf(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiError.badRequest("请选择要上传的文件");
        }
        try {
            return file.getBytes();
        } catch (Exception e) {
            throw ApiError.badRequest("无法读取上传内容");
        }
    }

    /** 从请求头提取审计来源地址，不向业务层传递 HTTP 类型。 */
    private static String clientIp(HttpServletRequest request) {
        return FileAccessService.clientIp(request.getHeader("X-Forwarded-For"));
    }
}
