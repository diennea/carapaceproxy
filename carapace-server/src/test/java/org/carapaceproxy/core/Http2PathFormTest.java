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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamChannelBootstrap;
import io.netty.handler.codec.http2.Http2StreamFrame;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.utils.TestEndpointMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import reactor.netty.http.HttpProtocol;

/**
 * Over HTTP/2 the {@code :path} pseudo-header carries the origin form only.
 */
public class Http2PathFormTest {

    @Rule
    public WireMockRule wireMockRule = new WireMockRule(options().dynamicPort());

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private HttpProxyServer server;

    @Before
    public void setUp() throws Exception {
        stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("backend")));
        server = new HttpProxyServer(new TestEndpointMapper("localhost", wireMockRule.port()), tmpDir.newFolder());
        server.addListener(NetworkListenerConfiguration.withoutSsl("localhost", DYNAMIC_PORT, Set.of(HttpProtocol.H2C)));
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void pathNotInOriginFormIsRefused() throws Exception {
        assertEquals("200 backend", responseFor("/a"));
        assertRefusedHere("http://localhost:" + wireMockRule.port() + "/b");

        verify(1, anyRequestedFor(anyUrl()));
        verify(1, anyRequestedFor(urlEqualTo("/a")));
    }

    @Test
    public void pathWithInvalidEscapesOrControlCharactersIsRefused() throws Exception {
        // unlike the HTTP/1.1 request line, a :path can carry HTAB
        assertRefusedHere("/a\tb");
        assertRefusedHere("/a\u0000b");
        assertRefusedHere("/a%zz");

        verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void bracketsArePercentEncoded() throws Exception {
        assertEquals("200 backend", responseFor("/nl/res/1/[ico:v_button]?a[]=1"));

        verify(1, anyRequestedFor(urlEqualTo("/nl/res/1/%5Bico:v_button%5D?a%5B%5D=1")));
    }

    @Test
    public void queryWithControlCharactersIsRefused() throws Exception {
        assertRefusedHere("/a?x=\u0000");
        assertRefusedHere("/a?x=\u0001");
        assertRefusedHere("/a?x=\tb");

        verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void spaceInTheTargetNeverReachesTheBackend() throws Exception {
        // Netty closes the stream before Carapace sees the request: this fails if an upgrade starts letting spaces through
        assertEquals("closed", responseFor("/a?x= b"));
        assertEquals("closed", responseFor("/a b"));

        verify(0, anyRequestedFor(anyUrl()));
    }

    private void assertRefusedHere(final String path) throws Exception {
        // the backend refuses these paths with a 400 of its own, so the body tells who answered
        final String response = responseFor(path);
        assertTrue(response, response.startsWith("400 ") && response.contains("Bad request"));
    }

    private String responseFor(final String path) throws Exception {
        final int port = server.getLocalPort();
        final EventLoopGroup group = new NioEventLoopGroup(1);
        try {
            final Channel connection = new Bootstrap().group(group).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(final Channel channel) {
                            channel.pipeline().addLast(
                                    Http2FrameCodecBuilder.forClient().build(),
                                    new Http2MultiplexHandler(new ChannelInboundHandlerAdapter()));
                        }
                    })
                    .connect("localhost", port).sync().channel();
            final CompletableFuture<String> received = new CompletableFuture<>();
            final Http2StreamChannel stream = new Http2StreamChannelBootstrap(connection)
                    .handler(new SimpleChannelInboundHandler<Http2StreamFrame>() {
                        private final StringBuilder response = new StringBuilder();

                        @Override
                        protected void channelRead0(final ChannelHandlerContext ctx, final Http2StreamFrame frame) {
                            boolean end = false;
                            if (frame instanceof Http2HeadersFrame headers) {
                                response.append(headers.headers().status()).append(' ');
                                end = headers.isEndStream();
                            } else if (frame instanceof Http2DataFrame data) {
                                response.append(data.content().toString(StandardCharsets.UTF_8));
                                end = data.isEndStream();
                            }
                            if (end) {
                                received.complete(response.toString().replaceAll("\\s+", " ").strip());
                            }
                        }

                        @Override
                        public void channelInactive(final ChannelHandlerContext ctx) {
                            // a stream reset or a connection closed without an answer
                            received.complete("closed");
                        }
                    })
                    .open().sync().getNow();
            stream.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers(false)
                    .method("GET").scheme("http").authority("localhost:" + port).path(path), true)).sync();
            return received.get(10, TimeUnit.SECONDS);
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS);
        }
    }
}
