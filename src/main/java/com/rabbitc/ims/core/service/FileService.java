package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 管理端文件、头像与业务记录附件服务：文件内容整体入库，公开裸地址与鉴权下载分离。
 *
 * <p>私有文件仅上传者可下载；头像仅接受图片类型且不超过 5MB；一般文件不超过 10MB。
 * 所有 SQL 标识符来自 {@link ModelMeta} 白名单，业务值一律参数绑定。
 */
@Service
public class FileService {

    /** 公共业务支撑服务。 */
    private final FileAccessService access;
    /** 通用增删改查服务，用于业务记录权限与字段更新。 */
    private final CrudService crud;

    /**
     * 装配文件服务。
     *
     * @param access 公共业务支撑服务
     * @param crud 通用增删改查服务
     */
    public FileService(FileAccessService access, CrudService crud) {
        this.access = access;
        this.crud = crud;
    }

    /**
     * 上传文件并返回访问地址；私有文件仅允许具备智能助手使用权限的用户上传。
     *
     * @param user 当前管理端权限快照
     * @param name 原始文件名
     * @param contentType 文件类型
     * @param data 文件字节
     * @param chatPrivate 是否私有
     * @param ip 来源地址
     * @return 上传结果
     */
    @Transactional
    public StoredFile upload(PermissionSnapshot user, String name, String contentType,
                             byte[] data, boolean chatPrivate, String ip) {
        if (chatPrivate && !user.hasPermission("ai:use")) {
            throw ApiError.forbidden("没有使用智能助手的权限");
        }
        StoredFile stored = store(user.uid(), name, contentType, data, chatPrivate);
        access.audit(user.uid(), "上传", "文件", stored.id(), stored.name(), ip);
        return stored;
    }

    /**
     * 公开内联读取：私有文件返回 404，内容可缓存。
     *
     * @param id 文件编号
     * @return 文件内容、类型与文件名
     */
    public Download raw(String id) {
        Map<String, Object> info = access.fileInfo(id);
        if (FileAccessService.bool(info, "chatPrivate", false)) {
            throw ApiError.notFound("文件不存在");
        }
        return downloadBytes(info);
    }

    /**
     * 登录下载：私有附件只允许上传者下载。
     *
     * @param user 当前管理端权限快照
     * @param id 文件编号
     * @return 文件内容、类型与文件名
     */
    public Download download(PermissionSnapshot user, String id) {
        Map<String, Object> info = access.fileInfo(id);
        if (FileAccessService.bool(info, "chatPrivate", false)
            && !user.uid().equals(FileAccessService.text(info, "createBy"))) {
            throw ApiError.notFound("文件不存在");
        }
        return downloadBytes(info);
    }

    /**
     * 删除文件及其存储内容；仍关联业务记录时拒绝删除。
     *
     * @param user 当前管理端权限快照
     * @param id 文件编号
     * @param ip 来源地址
     */
    @Transactional
    public void delete(PermissionSnapshot user, String id, String ip) {
        Map<String, Object> info = access.fileInfo(id);
        if (!user.isAdminLevel() && !user.uid().equals(FileAccessService.text(info, "createBy"))) {
            throw ApiError.forbidden("只能删除自己上传的文件");
        }
        ModelMeta linkMeta = access.registry().get("recordAttachment");
        if (linkMeta == null) {
            throw ApiError.conflict("请先解除该文件的业务记录关联");
        }
        Query query = Query.of(linkMeta).whereEq("fileId", id);
        if (access.db().count(query) > 0) {
            throw ApiError.conflict("请先解除该文件的业务记录关联");
        }
        access.delete(access.meta("sysFile"), id);
        access.audit(user.uid(), "删除", "文件", id, FileAccessService.text(info, "name"), ip);
    }

    /**
     * 上传个人头像，仅允许图片类型且不超过 5MB，写回用户头像地址。
     *
     * @param user 当前管理端权限快照
     * @param name 原始文件名
     * @param contentType 文件类型
     * @param data 图片字节
     * @param ip 来源地址
     * @return 头像访问地址
     */
    @Transactional
    public String uploadAvatar(PermissionSnapshot user, String name, String contentType,
                               byte[] data, String ip) {
        String mime = contentType == null ? "" : contentType.trim().toLowerCase(Locale.ROOT);
        if (!mime.startsWith("image/")) {
            throw ApiError.badRequest("只能上传图片作为头像");
        }
        if (data == null || data.length == 0 || data.length > FileAccessService.MAX_AVATAR_SIZE) {
            throw ApiError.badRequest("头像不能超过 5MB");
        }
        StoredFile stored = store(user.uid(), name, contentType, data, false);
        String url = "/api/files/" + stored.id() + "/raw";
        access.update(access.meta("user"), user.uid(), Map.of("avatar", url));
        access.audit(user.uid(), "修改", "用户", user.uid(), "更新头像", ip);
        return url;
    }

    /**
     * 清空头像引用，不删除已上传的文件记录。
     *
     * @param user 当前管理端权限快照
     * @param ip 来源地址
     */
    @Transactional
    public void clearAvatar(PermissionSnapshot user, String ip) {
        access.update(access.meta("user"), user.uid(), Map.of("avatar", ""));
        access.audit(user.uid(), "修改", "用户", user.uid(), "清空头像", ip);
    }

    /**
     * 读取业务记录附件列表，仅持有记录权限者可访问。
     *
     * @param user 当前管理端权限快照
     * @param model 业务模型编号，仅支持工单与资产
     * @param recordId 业务记录编号
     * @return 附件列表
     */
    public List<Map<String, Object>> recordAttachments(PermissionSnapshot user, String model, String recordId) {
        String column = requireEditableRecord(user, model, recordId);
        Query query = Query.of(access.meta("recordAttachment")).whereEq(column, recordId);
        query.orderBy("createdAt", true);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            String fileId = FileAccessService.text(row, "fileId");
            Map<String, Object> file = access.findOne(access.meta("sysFile"), fileId);
            if (file == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", FileAccessService.text(row, "id"));
            item.put("fileId", fileId);
            item.put("name", FileAccessService.text(file, "name"));
            item.put("contentType", FileAccessService.text(file, "contentType"));
            item.put("size", FileAccessService.longOf(file, "size", 0L));
            item.put("url", "/api/files/" + fileId + "/download");
            out.add(item);
        }
        return out;
    }

    /**
     * 上传并关联业务附件，字段更新与关联写入在同一服务调用内完成。
     *
     * @param user 当前管理端权限快照
     * @param model 业务模型编号
     * @param recordId 业务记录编号
     * @param name 原始文件名
     * @param contentType 文件类型
     * @param data 文件字节
     * @param values 可选的同步更新字段
     * @param ip 来源地址
     * @return 附件信息
     */
    @Transactional
    public Map<String, Object> attachRecord(PermissionSnapshot user, String model, String recordId,
                                            String name, String contentType, byte[] data,
                                            Map<String, Object> values, String ip) {
        String column = requireEditableRecord(user, model, recordId);
        if (data == null || data.length == 0 || data.length > FileAccessService.MAX_FILE_SIZE) {
            throw ApiError.badRequest("请选择不超过 10MB 的非空文件");
        }
        String mime = contentType == null || contentType.isBlank()
            ? "application/octet-stream" : contentType.trim();
        String safeName = FileAccessService.sanitizeName(name);
        String fileId = access.storeFile(user.uid(), name, mime, data, false);
        Map<String, Object> link = new LinkedHashMap<>();
        link.put("id", FileAccessService.uuid());
        link.put("fileId", fileId);
        link.put(column, recordId);
        link.put("createdAt", FileAccessService.now());
        String linkId = access.insert(access.meta("recordAttachment"), link);
        if (values != null && !values.isEmpty()) {
            access.update(access.meta(model), recordId, values);
        }
        access.audit(user.uid(), "上传", "业务附件", recordId, safeName, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", linkId);
        out.put("fileId", fileId);
        out.put("name", safeName);
        out.put("contentType", mime);
        out.put("size", (long) data.length);
        out.put("url", "/api/files/" + fileId + "/download");
        return out;
    }

    /**
     * 解除附件与业务记录的关联。
     *
     * @param user 当前管理端权限快照
     * @param model 业务模型编号
     * @param attachmentId 附件关联编号
     * @param ip 来源地址
     */
    @Transactional
    public void detachRecord(PermissionSnapshot user, String model, String attachmentId, String ip) {
        String column = attachmentColumn(model);
        Map<String, Object> row = access.findOne(access.meta("recordAttachment"), attachmentId);
        if (row == null) {
            throw ApiError.notFound("附件不存在");
        }
        String recordId = FileAccessService.text(row, column);
        requireEditableRecord(user, model, recordId);
        access.delete(access.meta("recordAttachment"), attachmentId);
        access.audit(user.uid(), "删除", "业务附件", recordId, attachmentId, ip);
    }

    /**
     * 下载已关联的业务附件，先按业务记录可见范围校验。
     *
     * @param user 当前管理端权限快照
     * @param model 业务模型编号
     * @param attachmentId 附件关联编号
     * @return 文件内容、类型与文件名
     */
    public Download downloadRecordAttachment(PermissionSnapshot user, String model, String attachmentId) {
        String column = attachmentColumn(model);
        Map<String, Object> row = access.findOne(access.meta("recordAttachment"), attachmentId);
        if (row == null) {
            throw ApiError.notFound("附件不存在");
        }
        String recordId = FileAccessService.text(row, column);
        crud.get(user, model, recordId);
        return download(user, FileAccessService.text(row, "fileId"));
    }

    // ---- 内部辅助 ----

    /** 统一文件落库入口，返回访问地址与元数据。 */
    private StoredFile store(String createBy, String name, String contentType,
                             byte[] data, boolean chatPrivate) {
        String id = access.storeFile(createBy, name, contentType, data, chatPrivate);
        Map<String, Object> info = access.fileInfo(id);
        String safeName = FileAccessService.text(info, "name");
        String mime = FileAccessService.text(info, "contentType");
        long size = FileAccessService.longOf(info, "size", 0L);
        String url = "/api/files/" + id + "/" + (chatPrivate ? "download" : "raw");
        return new StoredFile(id, safeName, mime, size, url);
    }

    /** 读取文件字节并组装下载结果。 */
    private Download downloadBytes(Map<String, Object> info) {
        byte[] data = access.readFileBytes(FileAccessService.text(info, "id"));
        String mime = FileAccessService.text(info, "contentType");
        return new Download(data, mime.isEmpty() ? "application/octet-stream" : mime,
            FileAccessService.text(info, "name"));
    }

    /** 校验模型仅支持工单与资产，并返回对应的关联列名。 */
    private static String attachmentColumn(String model) {
        return switch (model) {
            case "ticket" -> "ticketId";
            case "asset" -> "assetId";
            default -> throw ApiError.notFound("未知模型");
        };
    }

    /** 校验业务记录可见性与编辑权限，返回对应的关联列名。 */
    private String requireEditableRecord(PermissionSnapshot user, String model, String recordId) {
        String column = attachmentColumn(model);
        ModelMeta meta = access.meta(model);
        if (!user.levelGranted(meta.edit)
            || (!meta.editKey.isEmpty() && !user.hasPermission(meta.editKey))) {
            throw ApiError.forbidden("没有修改该业务记录的权限");
        }
        crud.get(user, model, recordId);
        return column;
    }

    /** 上传结果，直接供前端图片与附件字段使用。 */
    public record StoredFile(String id, String name, String contentType, long size, String url) {}

    /** 文件内容、类型与原始文件名。 */
    public record Download(byte[] data, String contentType, String name) {}
}
