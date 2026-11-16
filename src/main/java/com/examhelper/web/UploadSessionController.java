package com.examhelper.web;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.ingest.UploadSessionService;
import com.examhelper.ingest.UploadStorage;
import com.examhelper.model.Models.Course;
import com.examhelper.model.Models.UserRow;
import com.examhelper.store.Db;
import com.examhelper.web.dto.ChunkAckResponse;
import com.examhelper.web.dto.CompleteUploadResponse;
import com.examhelper.web.dto.CreateUploadSessionRequest;
import com.examhelper.web.dto.UploadSessionResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 同一 zip 分片上传接口。每次请求同时校验课程所有者与会话所有者；
 * 管理员不豁免，他人资源统一 404，响应不包含服务器路径。
 */
@RestController
@RequestMapping("/api/courses/{courseId}/upload-sessions")
public class UploadSessionController {

    private static final String ANONYMOUS_OWNER = "anonymous";

    private final UploadSessionService sessions;
    private final UploadStorage storage;
    private final Db db;
    private final ExamHelperProperties props;
    private final CurrentUser currentUser;

    public UploadSessionController(UploadSessionService sessions, UploadStorage storage, Db db,
                                   ExamHelperProperties props, CurrentUser currentUser) {
        this.sessions = sessions;
        this.storage = storage;
        this.db = db;
        this.props = props;
        this.currentUser = currentUser;
    }

    @PostMapping
    public UploadSessionResponse create(@PathVariable String courseId,
                                        @RequestBody CreateUploadSessionRequest request) {
        String ownerId = requireOwner(courseId);
        return sessions.create(courseId, ownerId, request);
    }

    @GetMapping
    public List<UploadSessionResponse> list(@PathVariable String courseId,
                                            @RequestParam(defaultValue = "true") boolean active) {
        String ownerId = requireOwner(courseId);
        // 只定义活动会话列表：历史/过期会话不通过列表暴露，避免回显已完成上传的内部关联。
        return active ? sessions.listActive(courseId, ownerId) : List.of();
    }

    @GetMapping("/{uploadId}")
    public UploadSessionResponse detail(@PathVariable String courseId,
                                        @PathVariable String uploadId) {
        String ownerId = requireOwner(courseId);
        return sessions.detail(courseId, ownerId, uploadId);
    }

    @PutMapping("/{uploadId}/chunks/{chunkIndex}")
    public ChunkAckResponse chunk(@PathVariable String courseId, @PathVariable String uploadId,
                                  @PathVariable int chunkIndex, HttpServletRequest request)
            throws IOException {
        String ownerId = requireOwner(courseId);
        return sessions.receiveChunk(courseId, ownerId, uploadId, chunkIndex,
                request.getInputStream(), request.getContentLengthLong(),
                request.getHeader("X-Chunk-SHA256"));
    }

    @PostMapping("/{uploadId}/complete")
    public CompleteUploadResponse complete(@PathVariable String courseId,
                                           @PathVariable String uploadId) {
        String ownerId = requireOwner(courseId);
        return sessions.complete(courseId, ownerId, uploadId);
    }

    /** 严格课程所有者；认证关闭时退化为匿名演示身份。 */
    private String requireOwner(String courseId) {
        Course course = db.getCourse(courseId);
        if (course == null) {
            throw ApiException.notFound("课程不存在");
        }
        if (props.auth() == null || !props.auth().enabled()) {
            return ANONYMOUS_OWNER;
        }
        UserRow user = currentUser.get();
        if (user == null) {
            throw ApiException.unauthorized("UNAUTHENTICATED", "未登录或会话已失效");
        }
        String owner = db.getCourseOwner(courseId);
        if (owner == null || !owner.equals(user.id())) {
            throw ApiException.notFound("课程不存在");
        }
        return owner;
    }
}