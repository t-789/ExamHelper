package com.examhelper;

import com.examhelper.agent.TaskRecoveryService;
import com.examhelper.index.IndexRecoveryService;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ExamHelperApplication {

    public static void main(String[] args) {
        SpringApplication.run(ExamHelperApplication.class, args);
    }

    /** schema v5 迁移完成后执行一次索引恢复；失败即终止启动，不带不一致状态对外服务。 */
    @Bean
    ApplicationRunner indexRecoveryRunner(IndexRecoveryService recoveryService) {
        return args -> recoveryService.recover();
    }

    /** 生成任务无进程内执行体时标记明确中断终态，并保留已完成章节产物。 */
    @Bean
    ApplicationRunner taskRecoveryRunner(TaskRecoveryService recoveryService) {
        return args -> recoveryService.recover();
    }
}