package com.examhelper.ingest;

/**
 * 启动恢复扩展点：索引恢复入口在完成自身恢复后回调本接口，
 * 让上传会话与索引恢复共用同一个启动时机。
 */
public interface UploadRecoveryHook {

    void recoverMergingSessions();
}