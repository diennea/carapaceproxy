/*
 Licensed to Diennea S.r.l. under one
 or more contributor license agreements. See the NOTICE file
 distributed with this work for additional information
 regarding copyright ownership. Diennea S.r.l. licenses this file
 to you under the Apache License, Version 2.0 (the
 "License"); you may not use this file except in compliance
 with the License.  You may obtain a copy of the License at

 http://www.apache.org/licenses/LICENSE-2.0

 Unless required by applicable law or agreed to in writing,
 software distributed under the License is distributed on an
 "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 KIND, either express or implied.  See the License for the
 specific language governing permissions and limitations
 under the License.

 */
package org.carapaceproxy.utils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;

/**
 * An HTTP/1.1 backend on a raw socket, that records each request target with the bytes it received, one char per byte.
 * It answers 200 with the body {@code backend} and closes the connection.
 */
public final class RawBackend implements AutoCloseable {

    private final ServerSocket socket;
    private final BlockingQueue<String> targets = new LinkedBlockingQueue<>();

    public RawBackend() throws IOException {
        this(new ServerSocket(0, 50, InetAddress.getLoopbackAddress()));
    }

    /**
     * A TLS backend: it negotiates no application protocol, so clients fall back to HTTP/1.1.
     *
     * @param sslContext the context that holds the backend certificate
     * @throws IOException if the socket cannot be bound
     */
    public RawBackend(final SSLContext sslContext) throws IOException {
        this(sslContext.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getLoopbackAddress()));
    }

    private RawBackend(final ServerSocket socket) {
        this.socket = socket;
        final Thread thread = new Thread(this::serve, "raw-backend");
        thread.setDaemon(true);
        thread.start();
    }

    public int port() {
        return socket.getLocalPort();
    }

    /**
     * Wait for the next request.
     *
     * @param timeoutMillis how long to wait
     * @return the request target, or null if no request arrived in time
     * @throws InterruptedException if interrupted while waiting
     */
    public String nextTarget(final long timeoutMillis) throws InterruptedException {
        return targets.poll(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    private void serve() {
        while (!socket.isClosed()) {
            try (Socket connection = socket.accept()) {
                final BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1));
                final String requestLine = in.readLine();
                for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                    // headers are not needed
                }
                if (requestLine != null) {
                    final int start = requestLine.indexOf(' ') + 1;
                    targets.add(requestLine.substring(start, requestLine.lastIndexOf(' ')));
                }
                final OutputStream out = connection.getOutputStream();
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nbackend".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException e) {
                // closed
            }
        }
    }
}
