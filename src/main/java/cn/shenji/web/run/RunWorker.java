package cn.shenji.web.run;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class RunWorker {
    private static final Logger LOG = LoggerFactory.getLogger(RunWorker.class);
    private final RunService runs;
    private final AtomicBoolean active = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "shenji-audit-worker");
        worker.setDaemon(true);
        return worker;
    });
    private volatile boolean ready;

    RunWorker(RunService runs) {
        this.runs = runs;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        runs.recover();
        ready = true;
    }

    @Scheduled(fixedDelayString = "${shenji.worker.dispatch-delay-ms:250}")
    void dispatch() {
        if (!ready || !active.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    runs.executeNext();
                } catch (Exception failure) {
                    LOG.error("Audit worker dispatch failed", failure);
                } finally {
                    active.set(false);
                }
            });
        } catch (RejectedExecutionException failure) {
            active.set(false);
            if (ready) {
                throw failure;
            }
        }
    }

    @PreDestroy
    void stop() {
        ready = false;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException failure) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
