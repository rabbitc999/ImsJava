package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.db.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 用户侧分类文件服务：学生上传毕业论文，教师查看所带学生论文并上传个人简历。
 *
 * <p>文件字节落在 {@code sys_file}，分类与归属落在 {@code dis_portal_file}；
 * 所有读写按入口与业务归属校验，客户端无法指定所有者。
 *  tableName 与列名均来自 {@link ModelMeta} 白名单，业务值一律参数绑定。
 */
@Service
public class PortalFileService {

    /** 教师简历允许的扩展名。 */
    private static final List<String> RESUME_EXT = List.of("pdf", "doc", "docx");
    /** 学生毕业论文允许的扩展名。 */
    private static final List<String> THESIS_EXT = List.of("pdf", "doc", "docx", "zip", "rar", "7z");

    /** 公共业务支撑服务。 */
    private final FileAccessService access;

    /**
     * 装配用户侧分类文件服务。
     *
     * @param access 公共业务支撑服务
     */
    public PortalFileService(FileAccessService access) {
        this.access = access;
    }

    /**
     * 返回可选文件分类及其适用入口，供前端渲染上传与筛选控件。
     *
     * @param portal 入口编号
     * @return 分类列表
     */
    public Map<String, Object> categories(String portal) {
        List<Map<String, Object>> list = new ArrayList<>();
        if ("student".equals(portal)) {
            list.add(category(FileAccessService.CATEGORY_THESIS, "毕业论文", "student",
                "上传本人毕业论文，指导教师可查看"));
        } else if ("teacher".equals(portal)) {
            list.add(category(FileAccessService.CATEGORY_TEACHER_RESUME, "教师简历", "teacher",
                "上传个人简历，仅本人可管理"));
            list.add(category(FileAccessService.CATEGORY_THESIS, "学生毕业论文", "teacher",
                "查看所带学生上传的毕业论文"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categories", list);
        return out;
    }

    /**
     * 上传分类文件：学生仅可上传本人毕业论文，教师仅可上传个人简历。
     *
     * @param user 当前用户侧身份
     * @param portal 入口编号
     * @param category 文件分类编码
     * @param name 原始文件名
     * @param contentType 文件类型
     * @param data 文件字节
     * @return 上传结果
     */
    @Transactional
    public Map<String, Object> upload(FileAccessService.PortalIdentity user, String portal,
                                      String category, String name, String contentType, byte[] data) {
        // ---- 入口与分类校验 ----
        requirePortal(user, portal);
        checkPortalStatus(user, portal);
        String code = category == null || category.isBlank()
            ? ("teacher".equals(portal) ? FileAccessService.CATEGORY_TEACHER_RESUME : FileAccessService.CATEGORY_THESIS)
            : category.trim().toUpperCase(Locale.ROOT);
        if (!("student".equals(portal) && FileAccessService.CATEGORY_THESIS.equals(code))
            && !("teacher".equals(portal) && FileAccessService.CATEGORY_TEACHER_RESUME.equals(code))) {
            throw ApiError.badRequest("当前入口不支持上传该分类文件");
        }
        String ext = extensionOf(name);
        if (!formatsOf(code).contains(ext)) {
            throw ApiError.badRequest(allowedFormats(code));
        }
        if (!FileAccessService.checkSignature(ext, data)) {
            throw ApiError.badRequest("文件内容与扩展名不符，请检查文件格式后重新上传");
        }
        // ---- 确定业务归属 ----
        String ownerName;
        String paperId;
        if ("student".equals(portal)) {
            Map<String, Object> paper = studentPaper(user.profileId());
            int cohort = (int) FileAccessService.longOf(paper, "cohort", 0L);
            String reason = access.cohortClosedReason(cohort);
            if (!reason.isEmpty()) {
                throw ApiError.badRequest(reason + "，不能上传毕业论文");
            }
            ownerName = FileAccessService.text(paper, "studentName");
            paperId = FileAccessService.text(paper, "id");
        } else {
            Map<String, Object> teacher = access.requireOne(access.meta("disTeacher"), user.profileId());
            ownerName = FileAccessService.text(teacher, "name");
            paperId = "";
        }
        // ---- 写入文件与分类记录 ----
        String storedId = access.storeFile(user.profileId(), name, contentType, data, true);
        Map<String, Object> stored = access.fileInfo(storedId);
        String id = FileAccessService.uuid();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("category", code);
        row.put("ownerId", user.profileId());
        row.put("ownerName", ownerName);
        row.put("paperId", paperId);
        row.put("fileId", storedId);
        row.put("fileName", FileAccessService.text(stored, "name"));
        row.put("contentType", FileAccessService.text(stored, "contentType"));
        row.put("fileSize", FileAccessService.longOf(stored, "size", 0L));
        row.put("createdAt", FileAccessService.now());
        access.insert(FileAccessService.PORTAL_FILE_META, row);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("category", code);
        out.put("ownerName", ownerName);
        out.put("paperId", paperId);
        out.put("fileName", FileAccessService.text(stored, "name"));
        out.put("contentType", FileAccessService.text(stored, "contentType"));
        out.put("fileSize", FileAccessService.longOf(stored, "size", 0L));
        out.put("createdAt", FileAccessService.text(row, "createdAt"));
        out.put("url", "/api/" + portal + "/files/" + id + "/download");
        return out;
    }

    /**
     * 列出当前入口有权查看的分类文件；教师查看学生论文时自动限制在本人所带学生范围。
     *
     * @param user 当前用户侧身份
     * @param portal 入口编号
     * @param category 可选分类编码
     * @return 文件列表
     */
    public Map<String, Object> list(FileAccessService.PortalIdentity user, String portal, String category) {
        requirePortal(user, portal);
        String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
        Query query = Query.of(FileAccessService.PORTAL_FILE_META);
        if ("student".equals(portal)) {
            if (!cat.isEmpty() && !FileAccessService.CATEGORY_THESIS.equals(cat)) {
                throw ApiError.badRequest("不支持的文件分类");
            }
            query.whereEq("category", FileAccessService.CATEGORY_THESIS);
            query.whereEq("ownerId", user.profileId());
        } else {
            if (cat.isEmpty()) {
                query.whereEq("ownerId", user.profileId());
            } else if (FileAccessService.CATEGORY_TEACHER_RESUME.equals(cat)) {
                query.whereEq("category", FileAccessService.CATEGORY_TEACHER_RESUME);
                query.whereEq("ownerId", user.profileId());
            } else if (FileAccessService.CATEGORY_THESIS.equals(cat)) {
                List<String> owned = ownedPaperIds(user.profileId());
                if (owned.isEmpty()) {
                    return Map.of("items", List.of());
                }
                query.whereEq("category", FileAccessService.CATEGORY_THESIS);
                query.inValues("paperId", owned);
            } else {
                throw ApiError.badRequest("不支持的文件分类");
            }
        }
        query.orderBy("createdAt", true);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            items.add(fileView(row, portal));
        }
        return Map.of("items", items);
    }

    /**
     * 按分类归属校验后读取文件内容。
     *
     * @param user 当前用户侧身份
     * @param portal 入口编号
     * @param id 分类文件编号
     * @return 文件内容、类型与文件名
     */
    public Download download(FileAccessService.PortalIdentity user, String portal, String id) {
        Map<String, Object> row = authorizedRow(user, portal, id);
        String fileId = FileAccessService.text(row, "fileId");
        byte[] data = access.readFileBytes(fileId);
        Map<String, Object> info = access.fileInfo(fileId);
        String contentType = FileAccessService.text(info, "contentType");
        String name = FileAccessService.text(info, "name");
        return new Download(data, contentType.isEmpty() ? "application/octet-stream" : contentType, name);
    }

    /**
     * 删除本人上传的文件；教师只能删除自己的简历，不能删除学生论文。
     *
     * @param user 当前用户侧身份
     * @param portal 入口编号
     * @param id 分类文件编号
     */
    @Transactional
    public void delete(FileAccessService.PortalIdentity user, String portal, String id) {
        Map<String, Object> row = authorizedRow(user, portal, id);
        String category = FileAccessService.text(row, "category");
        if (!("student".equals(portal) && FileAccessService.CATEGORY_THESIS.equals(category))
            && !("teacher".equals(portal) && FileAccessService.CATEGORY_TEACHER_RESUME.equals(category))) {
            throw ApiError.forbidden("只能删除本人上传的文件");
        }
        access.delete(FileAccessService.PORTAL_FILE_META, id);
        access.delete(access.meta("sysFile"), FileAccessService.text(row, "fileId"));
    }

    // ---- 内部归属与格式校验 ----

    /** 校验入口编号与当前身份一致。 */
    private static void requirePortal(FileAccessService.PortalIdentity user, String portal) {
        if (!"teacher".equals(portal) && !"student".equals(portal)) {
            throw ApiError.badRequest("入口不存在");
        }
        if (user == null || !portal.equals(user.portal())) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
    }

    /** 按业务档案状态校验当前入口是否允许上传。 */
    private void checkPortalStatus(FileAccessService.PortalIdentity user, String portal) {
        if ("student".equals(portal)) {
            Map<String, Object> student = access.findOne(access.meta("disStudent"), user.profileId());
            if (student == null || !"STUDYING".equals(FileAccessService.text(student, "status"))) {
                throw ApiError.forbidden("当前学籍状态不允许提交过程材料");
            }
        } else {
            Map<String, Object> teacher = access.findOne(access.meta("disTeacher"), user.profileId());
            String status = teacher == null ? "" : FileAccessService.text(teacher, "status");
            if (!"ACTIVE".equals(status) && !"ON_LEAVE".equals(status)) {
                throw ApiError.forbidden("当前教师状态不允许办理该业务");
            }
        }
    }

    /** 按文件访问归属校验：学生按本人论文，教师按所带学生论文或本人简历。 */
    private Map<String, Object> authorizedRow(FileAccessService.PortalIdentity user, String portal, String id) {
        requirePortal(user, portal);
        Map<String, Object> row = access.findOne(FileAccessService.PORTAL_FILE_META, id);
        if (row == null) {
            throw ApiError.notFound("文件不存在或无权查看");
        }
        String category = FileAccessService.text(row, "category");
        boolean permitted = switch (portal + ":" + category) {
            case "student:THESIS", "teacher:TEACHER_RESUME" ->
                user.profileId().equals(FileAccessService.text(row, "ownerId"));
            case "teacher:THESIS" ->
                ownedPaperIds(user.profileId()).contains(FileAccessService.text(row, "paperId"));
            default -> false;
        };
        if (!permitted) {
            throw ApiError.notFound("文件不存在或无权查看");
        }
        return row;
    }

    /** 按学生档案编号解析本人论文，论文不存在时提示先完成选题。 */
    private Map<String, Object> studentPaper(String studentId) {
        Query query = Query.of(access.meta("disPaper"));
        query.whereEq("studentId", studentId);
        Map<String, Object> paper = access.first(query);
        if (paper == null) {
            throw ApiError.badRequest("尚未找到本人的毕业论文记录");
        }
        return paper;
    }

    /** 按教师档案编号读取所带学生论文编号，仅用于业务归属过滤。 */
    private List<String> ownedPaperIds(String teacherId) {
        Query query = Query.of(access.meta("disPaper"));
        query.whereEq("teacherId", teacherId);
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            ids.add(FileAccessService.text(row, "id"));
        }
        return ids;
    }

    /** 返回文件在列表中的展示视图。 */
    private static Map<String, Object> fileView(Map<String, Object> row, String portal) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", FileAccessService.text(row, "id"));
        out.put("category", FileAccessService.text(row, "category"));
        out.put("ownerId", FileAccessService.text(row, "ownerId"));
        out.put("ownerName", FileAccessService.text(row, "ownerName"));
        out.put("paperId", FileAccessService.text(row, "paperId"));
        out.put("fileName", FileAccessService.text(row, "fileName"));
        out.put("contentType", FileAccessService.text(row, "contentType"));
        out.put("fileSize", FileAccessService.longOf(row, "fileSize", 0L));
        out.put("createdAt", FileAccessService.text(row, "createdAt"));
        out.put("url", "/api/" + portal + "/files/" + FileAccessService.text(row, "id") + "/download");
        return out;
    }

    /** 按分类返回中文格式说明。 */
    private static String allowedFormats(String category) {
        return FileAccessService.CATEGORY_TEACHER_RESUME.equals(category)
            ? "教师简历仅支持 PDF、DOC、DOCX 文档"
            : "毕业论文仅支持 PDF、DOC、DOCX 文档或 ZIP、RAR、7Z 压缩包";
    }

    /** 按分类返回允许的扩展名集合。 */
    private static List<String> formatsOf(String category) {
        return FileAccessService.CATEGORY_TEACHER_RESUME.equals(category) ? RESUME_EXT : THESIS_EXT;
    }

    /** 读取文件名中的小写扩展名。 */
    private static String extensionOf(String name) {
        String raw = FileAccessService.sanitizeName(name);
        int dot = raw.lastIndexOf('.');
        return dot < 0 ? "" : raw.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 构造单个分类的展示项。 */
    private static Map<String, Object> category(String code, String name, String portal, String hint) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("name", name);
        out.put("portal", portal);
        out.put("hint", hint);
        return out;
    }

    /** 分类文件下载结果：内容、文件类型与原始文件名。 */
    public record Download(byte[] data, String contentType, String name) {}
}
