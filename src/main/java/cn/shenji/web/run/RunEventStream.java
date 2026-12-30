package cn.shenji.web.run;

import cn.shenji.web.run.RunRecords.Event;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
class RunEventStream {
    private static final int BATCH = 100;
    private final RunService runs;
    private final Set<Subscription> subscribers = ConcurrentHashMap.newKeySet();
    private final Semaphore slots = new Semaphore(30);

    RunEventStream(RunService runs) {
        this.runs = runs;
    }

    SseEmitter open(String runId, long after) {
        runs.terminal(runId); // Resolve missing runs before handing the response to the SSE writer.
        if (!slots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "同时打开的任务事件流过多");
        }
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
        Subscription subscription = new Subscription(runId, after, emitter);
        subscribers.add(subscription);
        emitter.onCompletion(() -> remove(subscription));
        emitter.onError(failure -> remove(subscription));
        emitter.onTimeout(() -> close(subscription));
        return emitter;
    }

    @Scheduled(fixedDelay = 200)
    void pump() {
        for (Subscription subscription : subscribers) {
            try {
                List<Event> events = runs.events(subscription.runId, subscription.after, BATCH);
                send(subscription, events);
                if (events.size() < BATCH && runs.terminal(subscription.runId)) {
                    // A terminal event may commit between the first event read and the status read.
                    List<Event> tail = runs.events(subscription.runId, subscription.after, BATCH);
                    send(subscription, tail);
                    if (tail.size() < BATCH) {
                        close(subscription);
                    }
                } else if (Duration.between(subscription.lastWrite, Instant.now()).getSeconds() >= 15) {
                    subscription.emitter.send(SseEmitter.event().comment("heartbeat"));
                    subscription.lastWrite = Instant.now();
                }
            } catch (IOException | IllegalStateException disconnected) {
                remove(subscription);
            } catch (RuntimeException failure) {
                remove(subscription);
                subscription.emitter.completeWithError(failure);
            }
        }
    }

    private void send(Subscription subscription, List<Event> events) throws IOException {
        for (Event event : events) {
            subscription.emitter.send(SseEmitter.event().id(Long.toString(event.seq())).name(event.type())
                    .data(event, MediaType.APPLICATION_JSON));
            subscription.after = event.seq();
            subscription.lastWrite = Instant.now();
        }
    }

    private void remove(Subscription subscription) {
        if (subscribers.remove(subscription)) {
            slots.release();
        }
    }

    private void close(Subscription subscription) {
        remove(subscription);
        subscription.emitter.complete();
    }

    @PreDestroy
    void stop() {
        subscribers.forEach(this::close);
    }

    private static final class Subscription {
        private final String runId;
        private final SseEmitter emitter;
        private long after;
        private Instant lastWrite = Instant.now();

        private Subscription(String runId, long after, SseEmitter emitter) {
            this.runId = runId;
            this.after = after;
            this.emitter = emitter;
        }
    }
}
