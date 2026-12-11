package com.zhiyuan.kb.config;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 异步任务线程池：文档解析属于耗时 IO/CPU 操作，不能占着 HTTP 线程同步干。
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * 文档解析专用线程池。
     *
     * <p>核心 2、最大 4、队列 200；队列满时用调用线程兜底执行（CallerRunsPolicy），
     * 保证任务不会因为线程池饱和而直接丢失。</p>
     */
    @Bean(name = "documentExecutor")
    public Executor documentExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("doc-parse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
