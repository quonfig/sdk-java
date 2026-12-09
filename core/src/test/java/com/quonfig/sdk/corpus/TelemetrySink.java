package com.quonfig.sdk.corpus;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A local HTTP server that answers 200 to every request and discards the body: the telemetry
 * endpoint for the golden corpus replay and the bench runner ({@code bench/README.md}, "Telemetry",
 * {@code default}). Counts POSTs so a run can prove the SDK's own sender ran.
 */
public final class TelemetrySink implements AutoCloseable {
  private final HttpServer server;
  private final AtomicLong posts = new AtomicLong();

  public TelemetrySink() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try (InputStream in = exchange.getRequestBody()) {
            in.transferTo(java.io.OutputStream.nullOutputStream());
          }
          if ("POST".equals(exchange.getRequestMethod())) posts.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.setExecutor(Executors.newSingleThreadExecutor(r -> daemon(r, "telemetry-sink")));
    server.start();
  }

  private static Thread daemon(Runnable r, String name) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    return t;
  }

  /** Base URL to hand to {@code Options.Builder#telemetryUrl}. */
  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  public long posts() {
    return posts.get();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
