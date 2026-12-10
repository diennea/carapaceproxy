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
package org.carapaceproxy.server.cache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.carapaceproxy.server.config.NetworkListenerConfiguration.DEFAULT_FORWARDED_STRATEGY;
import static org.carapaceproxy.server.config.NetworkListenerConfiguration.DEFAULT_SSL_PROTOCOLS;
import static org.carapaceproxy.server.config.SSLCertificateConfiguration.CertificateMode.STATIC;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static reactor.netty.http.HttpProtocol.HTTP11;
import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.util.concurrent.DefaultEventExecutor;
import java.util.List;
import java.util.Map;
import java.util.Set;
import junitparams.JUnitParamsRunner;
import junitparams.Parameters;
import org.carapaceproxy.EndpointStats;
import org.carapaceproxy.core.EndpointKey;
import org.carapaceproxy.core.HttpProxyServer;
import org.carapaceproxy.core.RuntimeServerConfiguration;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.server.config.SSLCertificateConfiguration;
import org.carapaceproxy.utils.RawHttpClient;
import org.carapaceproxy.utils.TestEndpointMapper;
import org.carapaceproxy.utils.TestUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

@RunWith(JUnitParamsRunner.class)
public class CacheTest {

    @Rule
    public WireMockRule wireMockRule = new WireMockRule(0);

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    @Test
    public void testServeFromCache() throws Exception {
        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            long startTs = System.currentTimeMillis();

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
                resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }

                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(2, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());

            List<Map<String, Object>> inspect = server.getCache().inspectCache();
            System.out.println("inspect: " + inspect);
            assertThat(inspect.size(), is(1));
            assertThat(inspect.getFirst().get("method"), is("GET"));
            assertThat(inspect.getFirst().get("scheme"), is("http"));
            assertThat(inspect.getFirst().get("host"), is("localhost"));
            assertThat(inspect.getFirst().get("uri"), is("/index.html"));
            assertThat(inspect.getFirst().get("cacheKey"), is("http | GET | localhost | /index.html"));
            assertThat(inspect.getFirst().get("heapSize"), is(not(0)));
            assertThat(inspect.getFirst().get("directSize"), is(not(0)));
            assertThat(inspect.getFirst().get("totalSize"), is(not(0)));
            assertTrue((long) inspect.getFirst().get("creationTs") >= startTs);
            assertTrue((long) inspect.getFirst().get("expiresTs") >= startTs + ContentsCache.DEFAULT_TTL);
            assertThat(inspect.getFirst().get("hits"), is(2));
        }
    }

    @Test
    public void testNotServeFromCacheIfCachableButClientsDisablesCache() throws Exception {

        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
                resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                {
                    // Ctrl-F5
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: no-cache\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }

                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(1, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
        }

    }

    @Test
    public void testBootSslRelativeCertificatePath() throws Exception {
        TestUtils.deployResource("localhost.p12", tmpDir.getRoot());

        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = new HttpProxyServer(mapper, tmpDir.getRoot());) {
            server.addCertificate(new SSLCertificateConfiguration("localhost", null, "localhost.p12", "testproxy", STATIC));
            server.addListener(new NetworkListenerConfiguration("localhost", 0, true, null, "localhost",
                    DEFAULT_SSL_PROTOCOLS,
                    128, true, 300, 60, 8, 1000, DEFAULT_FORWARDED_STRATEGY, Set.of(), Set.of(HTTP11), new DefaultChannelGroup(new DefaultEventExecutor())));
            server.start();
        }
    }

    @Test
    @Parameters({"true", "false"})
    public void testServeFromCacheSsl(boolean cacheDisabledForSecureRequestsWithoutPublic) throws Exception {
        TestUtils.deployResource("localhost.p12", tmpDir.getRoot());

        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = new HttpProxyServer(mapper, tmpDir.getRoot());) {
            server.addCertificate(new SSLCertificateConfiguration("localhost", null, "localhost.p12", "testproxy", STATIC));
            server.addListener(new NetworkListenerConfiguration("localhost", 0, true, null, "localhost",
                    DEFAULT_SSL_PROTOCOLS, 128, true, 300, 60, 8, 1000, DEFAULT_FORWARDED_STRATEGY, Set.of(), Set.of(HTTP11), new DefaultChannelGroup(new DefaultEventExecutor())));

            RuntimeServerConfiguration currentConfiguration = server.getCurrentConfiguration();
            currentConfiguration.setCacheDisabledForSecureRequestsWithoutPublic(cacheDisabledForSecureRequestsWithoutPublic);
            server.getCache().reloadConfiguration(currentConfiguration);

            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();

            // cached only whether cacheDisabledForSecureRequestsWithoutPublic is false
            try (RawHttpClient client = new RawHttpClient("localhost", port, true)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                    assertEquals(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")), !cacheDisabledForSecureRequestsWithoutPublic);
                }
            }

            int expected = cacheDisabledForSecureRequestsWithoutPublic ? 0 : 1;
            assertEquals(expected, server.getCache().getCacheSize());
            assertEquals(expected, server.getCache().getStats().getHits());
            assertEquals(expected, server.getCache().getStats().getMisses());
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();

            // cached due to cache-control: public
            try (RawHttpClient client = new RawHttpClient("localhost", port, true)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: public\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: public\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached"))); // cached due to cache-control: public header presence in second request
                }
            }
            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(1, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
            assertThat(server.getCache().inspectCache().getFirst().get("scheme"), is("https"));
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();

            // cached due to cache-control: public
            try (RawHttpClient client = new RawHttpClient("localhost", port, true)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: puBlIc, max-age=3600\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: puBlIc, max-age = 3600\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }
            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(1, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
            assertThat(server.getCache().inspectCache().getFirst().get("scheme"), is("https"));
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();

            // never cached due to cache-control: max-age=0
            try (RawHttpClient client = new RawHttpClient("localhost", port, true)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: public, max-age = 0\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nCache-Control: public, max-age = 0\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }
            assertEquals(0, server.getCache().getCacheSize());
            assertEquals(0, server.getCache().getStats().getHits());
            assertEquals(0, server.getCache().getStats().getMisses());
        }
    }

    @Test
    public void testServeFromCacheWithRequestProtocol() throws Exception {
        TestUtils.deployResource("localhost.p12", tmpDir.getRoot());

        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);
        int httpPort = 1234;
        int httpsPort = 1235;

        try (HttpProxyServer server = new HttpProxyServer(mapper, tmpDir.getRoot());) {
            server.addCertificate(new SSLCertificateConfiguration("localhost", null, "localhost.p12", "testproxy", STATIC));
            server.addListener(new NetworkListenerConfiguration("localhost", httpsPort, true, null, "localhost",
                    DEFAULT_SSL_PROTOCOLS, 128, true, 300, 60, 8, 1000, DEFAULT_FORWARDED_STRATEGY, Set.of(), Set.of(HTTP11), new DefaultChannelGroup(new DefaultEventExecutor())));
            server.addListener(NetworkListenerConfiguration.withDefault("localhost", httpPort));
            server.start();
            server.getCache().getStats().resetCacheMetrics();

            try (RawHttpClient client = new RawHttpClient("localhost", httpPort)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
                resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", httpPort)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            try (RawHttpClient client = new RawHttpClient("localhost", httpsPort, true)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            server.getCache().clear();

            try (RawHttpClient client = new RawHttpClient("localhost", httpsPort, true)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                    assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            try (RawHttpClient client = new RawHttpClient("localhost", httpPort)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
                resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", httpPort)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("it <b>works</b> !!"));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }
        }
    }

    @Test
    public void testServeFromCacheChunked() throws Exception {
        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("""
                        12\r
                        it <b>works</b> !!\r
                        0\r
                        \r
                        """));
                resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("""
                            12\r
                            it <b>works</b> !!\r
                            0\r
                            \r
                            """));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("""
                            12\r
                            it <b>works</b> !!\r
                            0\r
                            \r
                            """));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(2, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
        }
    }

    @Test
    public void testServeFromCacheWithConnectionClose() throws Exception {
        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("""
                        12\r
                        it <b>works</b> !!\r
                        0\r
                        \r
                        """));
                resp.getHeaderLines().forEach(h -> System.out.println("HEADER LINE :" + h));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("""
                            12\r
                            it <b>works</b> !!\r
                            0\r
                            \r
                            """));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
                {
                    RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String s = resp.toString();
                    System.out.println("s:" + s);
                    assertTrue(s.contains("""
                            12\r
                            it <b>works</b> !!\r
                            0\r
                            \r
                            """));
                    assertTrue(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
                }
            }

            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(2, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
        }
    }

    @Test
    public void testNotCachableResourceWithQueryString() throws Exception {
        stubFor(get(urlEqualTo("/index.html?_nocache"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.html?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.html?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            assertEquals(0, server.getCache().getCacheSize());
            assertEquals(0, server.getCache().getStats().getHits());
            assertEquals(0, server.getCache().getStats().getMisses());
        }
    }

    @Test
    public void testNotCachableWhenExtensionIsInAPathParameter() throws Exception {
        // a servlet backend serves /secret.php: the extension in the parameter does not count
        assertCacheable("/secret.php;.css?x=1", false);
    }

    @Test
    public void testCachableWithPathParameter() throws Exception {
        assertCacheable("/style.css;v=1?x=1", true);
    }

    /**
     * Send the same GET twice through a proxy with the cache enabled and check whether the response was cached.
     *
     * @param target    the request target
     * @param cacheable whether the first response has to be cached and the second served from the cache
     * @throws Exception if the proxy does not start or a request fails
     */
    private void assertCacheable(final String target, final boolean cacheable) throws Exception {
        final int cached = cacheable ? 1 : 0;
        stubFor(get(urlEqualTo(target))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder())) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            for (int i = 0; i < 2; i++) {
                try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                    assertTrue(client.get(target).toString().contains("it <b>works</b> !!"));
                }
            }

            assertEquals(cached, server.getCache().getCacheSize());
            assertEquals(cached, server.getCache().getStats().getHits());
            assertEquals(cached, server.getCache().getStats().getMisses());
        }
    }

    @Test
    public void testImagesCachableWithQueryString() throws Exception {
        stubFor(get(urlEqualTo("/index.png?_nocache"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                        .withBody("it <b>works</b> !!")));

        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);

        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.png?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.png?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(1, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
        }
    }

    @Test
    @Parameters
    public void testNoCacheResponse(String headerName, String headerValue) throws Exception {
        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);
        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder())) {
            server.start();
            int port = server.getLocalPort();

            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();
            wireMockRule.resetAll();

            stubFor(get(urlEqualTo("/index.png?_nocache"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "text/html")
                            .withHeader(headerName, headerValue)
                            .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                            .withBody("it <b>works</b> !!")));

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.png?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.png?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }
            assertEquals(0, server.getCache().getCacheSize());
            assertEquals(0, server.getCache().getStats().getHits());
            assertEquals(2, server.getCache().getStats().getMisses());
        }
    }

    private Object[] parametersForTestNoCacheResponse() {
        return new Object[]{
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "private"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "no-cache"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "no-store"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "max-age=0"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "no-cache, no-store"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "max-age  = 0"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "No-CacHe"},
            new Object[]{HttpHeaderNames.PRAGMA.toString(), "no-cache"},
            new Object[]{HttpHeaderNames.PRAGMA.toString(), "No-CacHe"}
        };
    }

    @Test
    public void testNoCacheResponse_cachable() throws Exception {
        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);
        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder())) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();
            wireMockRule.resetAll();
            stubFor(get(urlEqualTo("/index.png?_nocache"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "text/html")
                            .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                            .withBody("it <b>works</b> !!")));
            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.png?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.png?_nocache").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }
            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(1, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
        }
    }

    @Test
    @Parameters
    public void testNoCacheRequest(String headerName, String headerValue) throws Exception {
        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);
        EndpointKey key = new EndpointKey("localhost", wireMockRule.port());
        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();
            wireMockRule.resetAll();
            stubFor(get(urlEqualTo("/index.html"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "text/html")
                            .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                            .withBody("it <b>works</b> !!")));
            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n" + headerName + ": " + headerValue + "\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }
            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\nHost: localhost\r\n" + headerName + ": " + headerValue + "\r\n\r\n");
                String s = resp.toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
                assertFalse(resp.getHeaderLines().stream().anyMatch(h -> h.contains("X-Cached")));
            }

            EndpointStats epstats = server.getProxyRequestsManager().getEndpointStats(key);
            assertNotNull(epstats);
            assertEquals(0, server.getCache().getCacheSize());
            assertEquals(0, server.getCache().getStats().getHits());
            assertEquals(0, server.getCache().getStats().getMisses());
        }
    }

    private Object[] parametersForTestNoCacheRequest() {
        return new Object[]{
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "private"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "no-cache"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "no-store"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "max-age=0"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "no-cache, no-store"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "max-age  = 0"},
            new Object[]{HttpHeaderNames.CACHE_CONTROL.toString(), "No-CacHe"},
            new Object[]{HttpHeaderNames.PRAGMA.toString(), "no-cache"},
            new Object[]{HttpHeaderNames.PRAGMA.toString(), "No-CacHe"}
        };
    }

    @Test
    public void testNoCacheRequest_cachable() throws Exception {
        TestEndpointMapper mapper = new TestEndpointMapper("localhost", wireMockRule.port(), true, false);
        try (HttpProxyServer server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.newFolder());) {
            server.start();
            int port = server.getLocalPort();
            server.getCache().getStats().resetCacheMetrics();
            server.getCache().clear();
            wireMockRule.resetAll();
            stubFor(get(urlEqualTo("/index.html"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "text/html")
                            .withHeader("Content-Length", "it <b>works</b> !!".length() + "")
                            .withBody("it <b>works</b> !!")));
            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.html").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                String s = client.get("/index.html").toString();
                System.out.println("s:" + s);
                assertTrue(s.contains("it <b>works</b> !!"));
            }
            assertEquals(1, server.getCache().getCacheSize());
            assertEquals(1, server.getCache().getStats().getHits());
            assertEquals(1, server.getCache().getStats().getMisses());
        }
    }
}
