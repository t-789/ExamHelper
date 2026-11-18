package com.examhelper.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.examhelper.config.ExamHelperProperties;
import com.examhelper.store.Db;
import com.examhelper.support.StubLlmServer;
import com.examhelper.util.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LlmRetryTest {

    @ParameterizedTest
    @ValueSource(strings = {"Indexer", "Writer", "Reviewer"})
    void noAgentSendsApplicationOutputLimitEvenWithLegacyArgument(String agent) throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.usage(100, 0, 12000);
            Db db = openDb(props(stub, 1));
            LlmClient client = new LlmClient(props(stub, 1), db);
            var result = client.chat(null, null, "task-limit", agent, null, "flash",
                    "system", "user", true, 64);
            var request = Json.MAPPER.readTree(stub.requestBodies().getFirst());
            assertFalse(request.has("max_tokens"));
            assertFalse(request.has("max_completion_tokens"));
            assertEquals(12000, result.completionTokens());
            assertEquals(12100, db.totalTokens("task-limit").total());
        }
    }

    @Test
    void outputLimitIsNotRetried() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.finishReason("length");
            ExamHelperProperties props = props(stub, 3);
            Db db = openDb(props);
            LlmClient client = new LlmClient(props, db);

            ModelLimitException error = assertThrows(ModelLimitException.class,
                    () -> client.chat(null, null, "task-1", "Writer", null, "flash",
                            "system", "user", true, 128));

            assertEquals("MODEL_OUTPUT_LIMIT", error.errorCode());
            assertEquals(1, stub.calls(), "输出超限不得以相同请求原样重试");
        }
    }

    @Test
    void rateLimitIsStillRetriedBoundedly() throws Exception {
        try (StubLlmServer stub = new StubLlmServer()) {
            stub.mode(StubLlmServer.Mode.RATE_LIMIT);
            ExamHelperProperties props = props(stub, 2);
            Db db = openDb(props);
            LlmClient client = new LlmClient(props, db);

            assertThrows(LlmUnavailableException.class,
                    () -> client.chat(null, null, "task-2", "Writer", null, "flash",
                            "system", "user", true, 128));

            assertEquals(2, stub.calls(), "429 应按配置次数重试后失败");
        }
    }

    private static Db openDb(ExamHelperProperties props) {
        Db db = new Db(props);
        db.init();
        return db;
    }

    private static ExamHelperProperties props(StubLlmServer stub, int retries) throws Exception {
        Path dir = Files.createTempDirectory("examhelper-llm-retry");
        return new ExamHelperProperties(
                dir.toString(), "",
                new ExamHelperProperties.Llm(stub.baseUrl(), "test-key", "flash", "pro",
                        5, "false", retries),
                new ExamHelperProperties.Index(4, 3, "auto", 1024),
                new ExamHelperProperties.Plan(4000, "standard", 30),
                new ExamHelperProperties.Retrieve(8),
                new ExamHelperProperties.Write(1024, 12000),
                new ExamHelperProperties.Review(false, 0, 400, ""),
                new ExamHelperProperties.Quota(false, 120000, 200000, 1, 2000000),
                new ExamHelperProperties.Baseline(0.7, 0.7),
                new ExamHelperProperties.Auth(false, 168, 5, 15, "admin", "", 1200,
                        false, false),
                new ExamHelperProperties.Invite(8, 0, 10, false));
    }
}
