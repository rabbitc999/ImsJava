package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.FileAccessService;
import com.rabbitc.ims.core.service.ScoreExportService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 教师端学生成绩导出与打印数据接口。
 *
 * <p>仅返回当前指导教师所带学生的成绩，导出文件由服务端生成；
 * 筛选条件在服务端校验，控制器只负责提取认证身份与查询参数。
 */
@RestController
public class ScoreExportController {

    /** 成绩导出服务。 */
    private final ScoreExportService scoreExport;

    /**
     * 装配成绩导出控制器。
     *
     * @param scoreExport 成绩导出服务
     */
    public ScoreExportController(ScoreExportService scoreExport) {
        this.scoreExport = scoreExport;
    }

    /** GET /api/teacher/scores/export：按筛选条件导出 Excel 或 Word 成绩表。 */
    @GetMapping("/api/teacher/scores/export")
    public ResponseEntity<byte[]> export(HttpServletRequest request,
                                         @RequestParam(value = "format", required = false) String format,
                                         @RequestParam(value = "cohort", required = false) String cohort,
                                         @RequestParam(value = "departmentId", required = false) String departmentId,
                                         @RequestParam(value = "keyword", required = false) String keyword) {
        ScoreExportService.Download file = scoreExport.export(teacher(request), format,
            filters(cohort, departmentId, keyword));
        return FileController.fileResponse(file.data(), file.contentType(), file.name(), true, true);
    }

    /** GET /api/teacher/scores/rows：返回可打印的成绩表行与表头。 */
    @GetMapping("/api/teacher/scores/rows")
    public Map<String, Object> rows(HttpServletRequest request,
                                    @RequestParam(value = "cohort", required = false) String cohort,
                                    @RequestParam(value = "departmentId", required = false) String departmentId,
                                    @RequestParam(value = "keyword", required = false) String keyword) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ScoreExportService.ScoreRow row : scoreExport.rows(teacher(request),
            filters(cohort, departmentId, keyword))) {
            items.add(ScoreExportService.view(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headers", ScoreExportService.HEADERS);
        out.put("rows", items);
        return out;
    }

    /** 从已认证的用户侧身份构建教师业务身份并核对入口编号。 */
    private static FileAccessService.PortalIdentity teacher(HttpServletRequest request) {
        FileAccessService.PortalIdentity identity = FileAccessService.identity(
            AuthInterceptor.currentPortal(request));
        if (!"teacher".equals(identity.portal())) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
        return identity;
    }

    /** 组装去空白后的筛选参数，空值不参与过滤。 */
    private static Map<String, String> filters(String cohort, String departmentId, String keyword) {
        Map<String, String> out = new LinkedHashMap<>();
        if (cohort != null && !cohort.isBlank()) {
            out.put("cohort", cohort.trim());
        }
        if (departmentId != null && !departmentId.isBlank()) {
            out.put("departmentId", departmentId.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            out.put("keyword", keyword.trim());
        }
        return out;
    }
}
