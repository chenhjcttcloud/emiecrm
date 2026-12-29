package com.emie.crm.service;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class SalesTargetUpdates {
  public record Changed() {}

  private final Set<SseEmitter> subscribers = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean dirty = new AtomicBoolean();
  private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
    var thread = new Thread(task, "crm-sales-target-updates");
    thread.setDaemon(true);
    return thread;
  });

  public SalesTargetUpdates() {
    worker.scheduleWithFixedDelay(this::heartbeat, 25, 25, TimeUnit.SECONDS);
  }

  @TransactionalEventListener(fallbackExecution = true)
  public void changed(Changed event) {
    if (dirty.compareAndSet(false, true)) worker.schedule(this::notifyChanges, 100, TimeUnit.MILLISECONDS);
  }

  public SseEmitter subscribe() throws IOException {
    var emitter = new SseEmitter(TimeUnit.MINUTES.toMillis(30));
    emitter.onCompletion(() -> subscribers.remove(emitter));
    emitter.onTimeout(() -> subscribers.remove(emitter));
    emitter.onError(error -> subscribers.remove(emitter));
    subscribers.add(emitter);
    try {
      emitter.send(SseEmitter.event().data("ready"));
    } catch (IOException | IllegalStateException error) {
      subscribers.remove(emitter);
      throw error;
    }
    return emitter;
  }

  private void notifyChanges() {
    dirty.set(false);
    broadcast(() -> SseEmitter.event().data("changed"));
  }

  private void heartbeat() {
    broadcast(() -> SseEmitter.event().comment("keep-alive"));
  }

  private void broadcast(java.util.function.Supplier<SseEmitter.SseEventBuilder> event) {
    for (SseEmitter emitter : subscribers) {
      try {
        emitter.send(event.get());
      } catch (IOException | IllegalStateException error) {
        subscribers.remove(emitter);
        emitter.completeWithError(error);
      }
    }
  }

  @PreDestroy
  void close() {
    worker.shutdownNow();
    subscribers.forEach(SseEmitter::complete);
  }
}
