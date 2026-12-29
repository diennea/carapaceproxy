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
package org.carapaceproxy.core;

import static org.carapaceproxy.server.config.SSLCertificateConfiguration.CertificateMode.STATIC;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.server.config.SSLCertificateConfiguration;
import org.carapaceproxy.server.config.BackendConfiguration;
import org.carapaceproxy.utils.HttpTestUtils;
import org.carapaceproxy.utils.KeyStoreRule;
import org.carapaceproxy.utils.RawBackend;
import org.carapaceproxy.utils.TestEndpointMapper;
import org.carapaceproxy.utils.TestUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import reactor.netty.http.HttpProtocol;

/**
 * What reaches the backend for a request target: the bytes the client sent, but brackets as {@code %5B}/{@code %5D} on every listener.
 * Strings stand for bytes, one char per byte, as the request line is read and written by the raw sockets here.
 */
public class ForwardedTargetTest {

    private static final String TARGET = "/nl/res/1/[ico:v_button]?a[]=1";
    private static final String FORWARDED = "/nl/res/1/%5Bico:v_button%5D?a%5B%5D=1";

    @ClassRule(order = 0)
    public static TemporaryFolder keyStoreDir = new TemporaryFolder();
    @ClassRule(order = 1)
    public static KeyStoreRule backendKeyStore = new KeyStoreRule(keyStoreDir);

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private RawBackend backend;
    private HttpProxyServer server;

    @Before
    public void setUp() throws Exception {
        backend = new RawBackend();
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
        backend.close();
    }

    @Test
    public void bracketsOverCleartext() throws Exception {
        startServer();
        assertForwardedAs(FORWARDED, TARGET);
    }

    @Test
    public void bracketsOverTlsWithoutAlpn() throws Exception {
        assertBracketsForwardedOverTls(null, "");
    }

    @Test
    public void bracketsOverTlsWithAlpnHttp11() throws Exception {
        assertBracketsForwardedOverTls("http/1.1", "http/1.1");
    }

    @Test
    public void nonAsciiBytesAreForwardedAsReceived() throws Exception {
        startServer();
        // é (C3 A9) in the path, € (E2 82 AC) and à (C3 A0) in the query
        assertForwardedAs("/caf\u00C3\u00A9?q=\u00E2\u0082\u00AC&r=\u00C3\u00A0", "/caf\u00C3\u00A9?q=\u00E2\u0082\u00AC&r=\u00C3\u00A0");
        // ą (C4 85): a 0x85 that continues a UTF-8 character
        assertForwardedAs("/a\u00C4\u0085", "/a\u00C4\u0085");
        // bytes that are not UTF-8 cannot be written raw, so they are percent-encoded
        assertForwardedAs("/a%E9?q=%85", "/a\u00E9?q=\u0085");
        assertForwardedAs("/a|b", "/a|b");
    }

    @Test
    public void nonAsciiBytesInARequestWithABody() throws Exception {
        // a request with a body is not upgraded to H2C, so the client pipeline is a plain HTTP/1.1 one
        startServer();
        try (Socket socket = new Socket("localhost", server.getLocalPort())) {
            send(socket, "POST", "/caf\u00C3\u00A9?q=\u00E9", "Content-Length: 1\r\n", "x");
        }
        assertEquals("/caf\u00C3\u00A9?q=%E9", backend.nextTarget(10_000));
    }

    @Test
    public void nonAsciiBytesReachATlsBackend() throws Exception {
        final KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(backendKeyStore.getKeyStore(), backendKeyStore.getKeyPassword());
        final SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagers.getKeyManagers(), null, null);
        try (RawBackend tlsBackend = new RawBackend(sslContext)) {
            final BackendConfiguration configuration = new BackendConfiguration("tls", new EndpointKey("localhost", tlsBackend.port()), "/index.html", 0,
                    true, backendKeyStore.getTrustStoreFile().getAbsolutePath(), new String(backendKeyStore.getKeyStorePassword()), "https");
            startServer(new TestEndpointMapper(configuration, false));
            get("/caf\u00C3\u00A9?q=\u00E9");
            assertEquals("/caf\u00C3\u00A9?q=%E9", tlsBackend.nextTarget(10_000));
        }
    }

    @Test
    public void nonAsciiBytesReachAnHttp2Backend() throws Exception {
        final BlockingQueue<String> paths = new LinkedBlockingQueue<>();
        final EventLoopGroup group = new NioEventLoopGroup(1);
        try {
            final Channel h2cBackend = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(final Channel channel) {
                            final HttpServerCodec codec = new HttpServerCodec();
                            channel.pipeline().addLast(codec, new HttpServerUpgradeHandler(codec, protocol ->
                                    new Http2ServerUpgradeCodec(Http2FrameCodecBuilder.forServer().build(), new Http2MultiplexHandler(new RecordingStream(paths)))));
                        }
                    })
                    .bind(InetAddress.getLoopbackAddress(), 0).sync().channel();
            final int port = ((InetSocketAddress) h2cBackend.localAddress()).getPort();
            startServer(new TestEndpointMapper("localhost", port));
            final String target = "/caf\u00C3\u00A9?q=\u00E2\u0082\u00AC&r=\u0085";
            // stream 1 is the request that upgrades the connection, written by the HTTP/1.1 encoder: a byte that is not UTF-8 is
            // percent-encoded there, while the HTTP/2 encoder of stream 3 writes it raw
            get(target);
            assertEquals("1 /caf\u00C3\u00A9?q=\u00E2\u0082\u00AC&r=%85", paths.poll(10, TimeUnit.SECONDS));
            get(target);
            assertEquals("3 " + target, paths.poll(10, TimeUnit.SECONDS));
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS);
        }
    }

    private static final class RecordingStream extends ChannelInitializer<Channel> {

        private final BlockingQueue<String> paths;

        private RecordingStream(final BlockingQueue<String> paths) {
            this.paths = paths;
        }

        @Override
        protected void initChannel(final Channel stream) {
            stream.pipeline().addLast(new SimpleChannelInboundHandler<Http2HeadersFrame>() {
                @Override
                protected void channelRead0(final ChannelHandlerContext ctx, final Http2HeadersFrame frame) {
                    // HPACK and the HTTP/1.1 decoder both give one char per byte
                    paths.add(frame.stream().id() + " " + frame.headers().path());
                    ctx.write(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("200")));
                    ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.copiedBuffer("backend", StandardCharsets.US_ASCII), true));
                }
            });
        }
    }

    private void assertForwardedAs(final String expected, final String target) throws Exception {
        get(target);
        assertEquals(expected, backend.nextTarget(10_000));
    }

    private void get(final String target) throws Exception {
        try (Socket socket = new Socket("localhost", server.getLocalPort())) {
            send(socket, "GET", target, "", "");
        }
    }

    private static void send(final Socket socket, final String method, final String target, final String headers, final String body) throws Exception {
        socket.setSoTimeout(10_000);
        final OutputStream out = socket.getOutputStream();
        out.write((method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" + headers + "\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        final String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1)).readLine();
        assertTrue(String.valueOf(statusLine), statusLine != null && statusLine.contains(" 200 "));
    }

    private void assertBracketsForwardedOverTls(final String alpn, final String negotiated) throws Exception {
        final String certificate = TestUtils.deployResource("localhost.p12", tmpDir.getRoot());
        server = new HttpProxyServer(new TestEndpointMapper("localhost", backend.port()), tmpDir.newFolder());
        server.addCertificate(new SSLCertificateConfiguration("localhost", null, certificate, "testproxy", STATIC));
        server.addListener(NetworkListenerConfiguration.withDefaultSsl("localhost", 0, "localhost"));
        server.start();
        try (SSLSocket socket = (SSLSocket) HttpTestUtils.getSocket_factory().createSocket("localhost", server.getLocalPort())) {
            if (alpn != null) {
                final SSLParameters parameters = socket.getSSLParameters();
                parameters.setApplicationProtocols(new String[]{alpn});
                socket.setSSLParameters(parameters);
            }
            socket.startHandshake();
            assertEquals(negotiated, socket.getApplicationProtocol());
            send(socket, "GET", TARGET, "", "");
            assertEquals(FORWARDED, backend.nextTarget(10_000));
        }
    }

    private void startServer() throws Exception {
        startServer(new TestEndpointMapper("localhost", backend.port()));
    }

    private void startServer(final TestEndpointMapper mapper) throws Exception {
        server = new HttpProxyServer(mapper, tmpDir.newFolder());
        server.addListener(NetworkListenerConfiguration.withoutSsl("localhost", 0, Set.of(HttpProtocol.HTTP11)));
        server.start();
    }
}
