package net.akr.scenario;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.akr.scenario.npc.core.CivilianPool;

/** A bounded writer of detached immutable snapshots; never accesses a game object. */
final class CleanupSnapshotWriter implements AutoCloseable {
  static final int CAPACITY = 4;
  private final ArrayBlockingQueue<Job> queue = new ArrayBlockingQueue<>(CAPACITY);
  private final AtomicInteger outstanding = new AtomicInteger();
  private final Thread worker;
  private volatile boolean closed;

  record Ticket(CompletableFuture<Void> completion) {
    boolean done() {
      return completion.isDone();
    }

    void verify() {
      completion.join();
    }
  }

  private record Job(Path path, byte[] bytes, Ticket ticket) {}

  CleanupSnapshotWriter() {
    worker = new Thread(this::run, "akr-cleanup-snapshot-writer");
    worker.setDaemon(true);
    worker.start();
  }

  /** Null means backpressure; the caller retains the exact receipt and retries later. */
  Ticket submit(Path path, CivilianPool.Snapshot snapshot) {
    if (closed) throw new IllegalStateException("snapshot_writer_closed");
    if (outstanding.incrementAndGet() > CAPACITY) {
      outstanding.decrementAndGet();
      return null;
    }
    var ticket = new Ticket(new CompletableFuture<>());
    try {
      if (!queue.offer(new Job(path, snapshot.bytes(), ticket))) {
        outstanding.decrementAndGet();
        return null;
      }
      return ticket;
    } catch (RuntimeException error) {
      outstanding.decrementAndGet();
      throw error;
    }
  }

  private void run() {
    while (!closed || !queue.isEmpty()) {
      Job job;
      try {
        job = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
      } catch (InterruptedException interrupted) {
        continue;
      }
      if (job == null) continue;
      try {
        Files.createDirectories(job.path().getParent());
        try (var output =
            FileChannel.open(job.path(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
          var bytes = ByteBuffer.wrap(job.bytes());
          while (bytes.hasRemaining()) output.write(bytes);
          output.force(true);
        }
        job.ticket().completion().complete(null);
      } catch (IOException | RuntimeException error) {
        job.ticket().completion().completeExceptionally(error);
      } finally {
        outstanding.decrementAndGet();
      }
    }
  }

  int outstanding() {
    return outstanding.get();
  }

  @Override
  public void close() {
    closed = true;
    worker.interrupt();
  }
}
