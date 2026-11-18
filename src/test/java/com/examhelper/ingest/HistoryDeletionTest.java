package com.examhelper.ingest;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

import com.examhelper.model.Models.TaskRow;
import com.examhelper.model.Models.SectionRow;
import com.examhelper.util.Json;
import com.examhelper.index.IndexExecutionRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** 删除走真实鉴权、SQLite 与输出文件，验证删除范围、额度和运行态保护。 */
class HistoryDeletionTest extends UploadTestSupport {
    @Autowired IndexExecutionRegistry registry;

    @Test
    void activeIndexBlocksCourseDeletion() throws Exception {
        String owner = newUserCookie("idxdel");
        String course = createCourse(owner, "索引删除保护");
        registry.register(course, "test-delete-run");
        try {
            assertEquals(409, remove(owner, "/api/courses/" + course));
            assertNotNull(db.getCourse(course));
        } finally { registry.release(course, "test-delete-run"); }
        assertEquals(200, remove(owner, "/api/courses/" + course));
    }
    @Test
    void onlyOwnerCanDeleteTerminalTaskAndUsageIsKept() throws Exception {
        String owner = newUserCookie("del"), other = newUserCookie("other");
        String course = createCourse(owner, "历史删除");
        String task = seedTask(course, "DONE");
        Path output = output(task);
        db.insertSection(new SectionRow(Json.id(), task, 0, "第一章", "<p>知识点</p>", "摘要", 10, 20));
        db.updateSql("INSERT INTO feedback(id,task_id,rating) VALUES(?,?,1)", Json.id(), task);
        String userId = db.getCourseOwner(course), date = LocalDate.now().toString();
        db.addUsage(userId, date, 10, 0, 20, false);
        long used = db.usedTokensOn(userId, date), server = db.serverUsedTokensOn(date);
        assertEquals(404, remove(other, "/api/tasks/" + task));
        assertEquals(404, remove(login("admin", "AdminPass123"), "/api/tasks/" + task));
        assertNotNull(db.getTask(task));
        assertTrue(Files.exists(output));
        assertEquals(200, remove(owner, "/api/tasks/" + task));
        assertNull(db.getTask(task));
        assertTrue(db.listSections(task).isEmpty());
        assertEquals(0, queryLong("SELECT COUNT(*) FROM feedback WHERE task_id=?", task));
        assertNotNull(db.getCourse(course));
        assertFalse(Files.exists(output));
        assertEquals(used, db.usedTokensOn(userId, date));
        assertEquals(server, db.serverUsedTokensOn(date));
        assertEquals(404, remove(owner, "/api/tasks/" + task));
    }

    @Test
    void runningAndQueuedTasksBlockDeletionThenCourseCleansOutputs() throws Exception {
        String owner = newUserCookie("busy"), other = newUserCookie("stranger");
        String course = createCourse(owner, "运行保护");
        String task = seedTask(course, "PENDING");
        Path output = output(task);
        assertEquals(409, remove(owner, "/api/tasks/" + task));
        assertEquals(409, remove(owner, "/api/courses/" + course));
        db.setTaskStatus(task, "RUNNING", null);
        assertEquals(409, remove(owner, "/api/tasks/" + task));
        db.setTaskStatus(task, "FAILED", "测试失败");
        assertEquals(404, remove(other, "/api/courses/" + course));
        assertEquals(404, remove(login("admin", "AdminPass123"), "/api/courses/" + course));
        assertEquals(200, remove(owner, "/api/courses/" + course));
        assertNull(db.getCourse(course));
        assertNull(db.getTask(task));
        assertFalse(Files.exists(output));
    }

    private String seedTask(String course, String status) {
        String id = Json.id();
        db.insertTask(new TaskRow(id, course, "测试任务", status, null, 0, null,
                System.currentTimeMillis(), 0, null, "standard", false, "{}", 0, null));
        return id;
    }

    private Path output(String task) throws Exception {
        Path path = dataDir().resolve("output").resolve(task + ".html");
        Files.createDirectories(path.getParent());
        Files.writeString(path, "测试指南");
        db.setTaskOutput(task, path.toString());
        return path;
    }

    private int remove(String cookie, String path) throws Exception {
        return mvc.perform(delete(path).cookie(cookieOf(cookie)))
                .andReturn().getResponse().getStatus();
    }
}
