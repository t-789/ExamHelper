package com.examhelper.index;

import com.examhelper.store.Db;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 一批索引成果的短事务提交：chunk_index 与 chunk 摘要同进同退。
 * 批次失败只回滚本批，之前批次已提交成果保留供续跑对账。
 */
@Component
public class IndexBatchCommitter {

    public record ChunkIndexChange(String chunkId, String summary, String knowledgePoints,
                                   String priority, String source) {
    }

    private final Db db;

    public IndexBatchCommitter(Db db) {
        this.db = db;
    }

    public void commit(List<ChunkIndexChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        db.inTransaction(() -> {
            for (ChunkIndexChange change : changes) {
                db.upsertChunkIndex(change.chunkId(), change.summary(),
                        change.knowledgePoints(), change.priority(), change.source());
                db.updateChunkSummary(change.chunkId(), change.summary(), change.priority());
            }
        });
    }
}