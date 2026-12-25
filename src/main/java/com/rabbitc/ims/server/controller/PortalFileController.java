package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.FileAccessService;
import com.rabbitc.ims.core.service.PortalFileService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/**
 * 用户侧分类文件接口：学生上传毕业论文，教师查看所带学生论文并上传个人简历。
 *
 * <p>入口令牌按教师端与学生端隔离，分类与归属由服务层强制校验；
 * 控制器只负责提取上传文件、分类参数与已认证身份，不向业务层传递 HTTP 类型。
 */
@RestController
public class PortalFileController {

    /** 用户侧分类文件服务。 */
    private final PortalFileService portalFiles;

    /**
     * 装配用户侧分类文件控制器。
     *
     * @param portalFiles 用户侧分类文件服务
     */
    public PortalFileController(PortalFileService portalFiles) {
        this.portalFiles = portalFiles;
    }

    /** GET /api/student/files/categories：查询学生端可上传的文件分类。 */
    @GetMapping("/api/student/files/categories")
    public Map<String, Object> studentCategories() {
        return portalFiles.categories("student");
    }

    /** GET /api/student/files：列出本人上传的毕业论文。 */
    @GetMapping("/api/student/files")
    public Map<String, Object> studentList(HttpServletRequest request,
                                           @RequestParam(value = "category", required = false) String category) {
        return portalFiles.list(portal(request, "student"), "student", category);
    }

    /** POST /api/student/files：上传本人毕业论文，读取 multipart 的 file 字段。 */
    @PostMapping("/api/student/files")
    public Map<String, Object> studentUpload(HttpServletRequest request,
                                             @RequestParam(value = "category", required = false) String category,
                                             @RequestPart(value = "file", required = false) MultipartFile file) {
        return portalFiles.upload(portal(request, "student"), "student", category,
            nameOf(file), contentTypeOf(file), bytesOf(file));
    }

    /** GET /api/student/files/{id}/download：下载本人上传的毕业论文。 */
    @GetMapping("/api/student/files/{id}/download")
    public ResponseEntity<byte[]> studentDownload(HttpServletRequest request,
                                                  @PathVariable("id") String id) {
        PortalFileService.Download download = portalFiles.download(portal(request, "student"), "student", id);
        return FileController.fileResponse(download.data(), download.contentType(), download.name(), true, true);
    }

    /** DELETE /api/student/files/{id}：删除本人上传的毕业论文。 */
    @DeleteMapping("/api/student/files/{id}")
    public Map<String, Object> studentDelete(HttpServletRequest request,
                                             @PathVariable("id") String id) {
        portalFiles.delete(portal(request, "student"), "student", id);
        return Map.of("ok", true);
    }

    /** GET /api/teacher/files/categories：查询教师端可用的文件分类。 */
    @GetMapping("/api/teacher/files/categories")
    public Map<String, Object> teacherCategories() {
        return portalFiles.categories("teacher");
    }

    /** GET /api/teacher/files：列出本人简历或所带学生的毕业论文。 */
    @GetMapping("/api/teacher/files")
    public Map<String, Object> teacherList(HttpServletRequest request,
                                           @RequestParam(value = "category", required = false) String category) {
        return portalFiles.list(portal(request, "teacher"), "teacher", category);
    }

    /** POST /api/teacher/files：上传教师个人简历，读取 multipart 的 file 字段。 */
    @PostMapping("/api/teacher/files")
    public Map<String, Object> teacherUpload(HttpServletRequest request,
                                             @RequestParam(value = "category", required = false) String category,
                                             @RequestPart(value = "file", required = false) MultipartFile file) {
        return portalFiles.upload(portal(request, "teacher"), "teacher", category,
            nameOf(file), contentTypeOf(file), bytesOf(file));
    }

    /** GET /api/teacher/files/{id}/download：下载本人简历或所带学生的毕业论文。 */
    @GetMapping("/api/teacher/files/{id}/download")
    public ResponseEntity<byte[]> teacherDownload(HttpServletRequest request,
                                                  @PathVariable("id") String id) {
        PortalFileService.Download download = portalFiles.download(portal(request, "teacher"), "teacher", id);
        return FileController.fileResponse(download.data(), download.contentType(), download.name(), true, true);
    }

    /** DELETE /api/teacher/files/{id}：删除本人上传的简历。 */
    @DeleteMapping("/api/teacher/files/{id}")
    public Map<String, Object> teacherDelete(HttpServletRequest request,
                                             @PathVariable("id") String id) {
        portalFiles.delete(portal(request, "teacher"), "teacher", id);
        return Map.of("ok", true);
    }

    /** 从已认证的用户侧身份构建业务身份并核对入口编号。 */
    private static FileAccessService.PortalIdentity portal(HttpServletRequest request, String portal) {
        FileAccessService.PortalIdentity identity = FileAccessService.identity(
            AuthInterceptor.currentPortal(request));
        if (!portal.equals(identity.portal())) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
        return identity;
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
}
