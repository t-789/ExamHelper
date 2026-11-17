package com.examhelper.web.dto;

import com.examhelper.model.DomainEnums.DocumentRetryStatus;
import com.examhelper.model.Models.DocumentRetryRow;
import com.examhelper.model.Models.DocumentRow;
import com.examhelper.model.Models.DocumentStorageInfo;

/**
 * 文档公开视图：保留 DocumentRow 全部公开字段，新增重试相关字段。
 * retrySourceKey、服务器路径与存储位置不进入 DTO。
 */
public record DocumentView(
        String id,
        String courseId,
        String relPath,
        String ext,
        String role,
        int pages,
        int rawChars,
        int cleanChars,
        int lowTextPages,
        String skipReason,
        String status,
        int estTokens,
        int headerFooterLines,
        int duplicatePages,
        boolean retryable,
        DocumentRetryStatus retryStatus,
        int retryCount,
        String lastRetryError,
        String retryHint,
        boolean rebuildRequired,
        long revision
) {

    public static final String SOURCE_MISSING_HINT = "原始文件未保留，请重新上传 zip";

    /** 兼容既有契约测试：有来源键即视为文件可用。 */
    public static DocumentView from(DocumentRow doc, DocumentStorageInfo info) {
        return from(doc, info, null, hasSourceKey(info));
    }

    public static DocumentView from(DocumentRow doc, DocumentStorageInfo info,
                                    DocumentRetryRow latest) {
        return from(doc, info, latest, hasSourceKey(info));
    }

    public static DocumentView from(DocumentRow doc, DocumentStorageInfo info,
                                    DocumentRetryRow latest, boolean sourcePresent) {
        boolean hasSourceKey = hasSourceKey(info);
        boolean error = "ERROR".equalsIgnoreCase(doc.status());
        DocumentRetryStatus retryStatus = parseStatus(latest);
        boolean retryable = error && hasSourceKey && sourcePresent
                && retryStatus != DocumentRetryStatus.RETRYING;
        String retryHint = error && (!hasSourceKey || !sourcePresent)
                ? SOURCE_MISSING_HINT : null;
        return new DocumentView(
                doc.id(), doc.courseId(), doc.relPath(), doc.ext(), doc.role(), doc.pages(),
                doc.rawChars(), doc.cleanChars(), doc.lowTextPages(), doc.skipReason(),
                doc.status(), doc.estTokens(), doc.headerFooterLines(), doc.duplicatePages(),
                retryable, retryStatus, info == null ? 0 : info.retryCount(),
                latest == null ? null : latest.error(), retryHint, false, 0);
    }

    public static DocumentView withRebuild(DocumentView view, boolean rebuildRequired,
                                           long revision) {
        return new DocumentView(view.id(), view.courseId(), view.relPath(), view.ext(),
                view.role(), view.pages(), view.rawChars(), view.cleanChars(), view.lowTextPages(),
                view.skipReason(), view.status(), view.estTokens(), view.headerFooterLines(),
                view.duplicatePages(), view.retryable(), view.retryStatus(), view.retryCount(),
                view.lastRetryError(), view.retryHint(), rebuildRequired, revision);
    }

    private static boolean hasSourceKey(DocumentStorageInfo info) {
        return info != null && info.retrySourceKey() != null
                && !info.retrySourceKey().isBlank();
    }

    private static DocumentRetryStatus parseStatus(DocumentRetryRow latest) {
        if (latest == null || latest.status() == null) {
            return null;
        }
        try {
            return DocumentRetryStatus.valueOf(latest.status());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}