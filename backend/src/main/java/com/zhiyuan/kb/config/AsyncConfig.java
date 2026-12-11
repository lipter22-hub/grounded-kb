package com.zhiyuan.kb.config;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 异步任务线程池：文档解析、SSE 问答、并行召回都跑在自己的线程池里，互不挤占 HTTP 线程。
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

    /**
     * 问答 SSE 专用线程池。
     *
     * <p>SSE 连接会长期占用线程等待模型输出，因此与解析线程池隔离。饱和度策略改为
     * {@link ThreadPoolExecutor.AbortPolicy}：线程池真的满时快速失败并给客户端推 error 事件，
     * 而不是用 CallerRunsPolicy 让 Tomcat 的 IO 线程去执行整段阻塞读流（拖垮整个服务）。</p>
     */
    @Bean(name = "chatExecutor")
    public Executor chatExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("chat-sse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 并行召回专用线程池：一次查询同时跑「向量召回」和「BM25 召回」，把两段 IO/CPU 并行起来。
     */
    @Bean(name = "retrievalExecutor")
    public Executor retrievalExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("retrieval-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
