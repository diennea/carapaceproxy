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
package org.carapaceproxy.backends;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.netty.handler.codec.http.HttpHeaderNames;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.carapaceproxy.api.ConnectionPoolsResource;
import org.carapaceproxy.api.UseAdminServer;
import org.carapaceproxy.core.ConnectionsManager;
import org.carapaceproxy.core.EndpointKey;
import org.carapaceproxy.core.HttpProxyServer;
import org.carapaceproxy.core.ProxyRequest;
import org.carapaceproxy.server.config.ConnectionPoolConfiguration;
import org.carapaceproxy.utils.HttpTestUtils;
import org.carapaceproxy.utils.RawHttpClient;
import org.carapaceproxy.utils.TestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.resources.ConnectionProvider;

public class ConnectionPoolIT extends UseAdminServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @RegisterExtension
    public WireMockExtension wireMockRule = WireMockExtension.newInstance().failOnUnmatchedRequests(true).configureStaticDsl(true).options(WireMockConfiguration.options().port(0)).build();

    private void configureAndStartServer() throws Exception {
        HttpTestUtils.overrideJvmWideHttpsVerifier();

        stubFor(get(urlEqualTo("/index.html"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/html")
                        .withHeader("Content-Length", String.valueOf("it <b>works</b> !!".length()))
                        .withBody("it <b>works</b> !!")));

        final Properties config = new Properties(HTTP_ADMIN_SERVER_CONFIG);
        config.put("config.type", "database");
        config.put("db.jdbc.url", "jdbc:herddb:localhost");
        config.put("db.server.base.dir", newFolder(tmpDir, "junit").getAbsolutePath());
        config.put("aws.accesskey", "accesskey");
        config.put("aws.secretkey", "secretkey");
        config.put("healthmanager.tolerant", "true");
        startServer(config);

        // Default certificate
        String defaultCertificate = TestUtils.deployResource("ia.p12", tmpDir);
        config.put("certificate.1.hostname", "*");
        config.put("certificate.1.file", defaultCertificate);
        config.put("certificate.1.password", "changeit");

        // Listeners
        config.put("listener.1.host", "localhost");
        config.put("listener.1.port", "8086");
        config.put("listener.1.enabled", "true");
        config.put("listener.1.defaultcertificate", "*");

        // Backends
        config.put("backend.1.id", "localhost");
        config.put("backend.1.enabled", "true");
        config.put("backend.1.host", "localhost");
        config.put("backend.1.port", String.valueOf(wireMockRule.getPort()));

        config.put("backend.2.id", "localhost2");
        config.put("backend.2.enabled", "true");
        config.put("backend.2.host", "localhost2");
        config.put("backend.2.port", String.valueOf(wireMockRule.getPort()));

        // Default director
        config.put("director.1.id", "*");
        config.put("director.1.backends", "localhost");
        config.put("director.1.enabled", "true");

        // Default route
        config.put("route.100.id", "default");
        config.put("route.100.enabled", "true");
        config.put("route.100.match", "all");
        config.put("route.100.action", "proxy-all");

        // Default connection pool properties
        config.put("connectionsmanager.maxconnectionsperendpoint", "10");
        config.put("connectionsmanager.borrowtimeout", "5000");
        config.put("connectionsmanager.connecttimeout", "10000");
        config.put("connectionsmanager.stuckrequesttimeout", "15000");
        config.put("connectionsmanager.idletimeout", "20000");
        config.put("connectionsmanager.disposetimeout", "50000");
        config.put("connectionsmanager.keepaliveidle", "500");
        config.put("connectionsmanager.keepaliveinterval", "50");
        config.put("connectionsmanager.keepalivecount", "5");

        // Custom connection pool (with defaults)
        config.put("connectionpool.1.id", "localhost");
        config.put("connectionpool.1.domain", "localhost");
        config.put("connectionpool.1.enabled", "true");

        // Custom connection pool (disabled)
        config.put("connectionpool.2.id", "localhost2");
        config.put("connectionpool.2.domain", "localhost2");
        config.put("connectionpool.2.enabled", "false");

        // Custom connection pool
        config.put("connectionpool.3.id", "localhosts");
        config.put("connectionpool.3.domain", "localhost[0-9]");
        config.put("connectionpool.3.maxconnectionsperendpoint", "20");
        config.put("connectionpool.3.borrowtimeout", "21000");
        config.put("connectionpool.3.connecttimeout", "22000");
        config.put("connectionpool.3.stuckrequesttimeout", "23000");
        config.put("connectionpool.3.idletimeout", "24000");
        config.put("connectionpool.3.disposetimeout", "25000");
        config.put("connectionpool.3.keepaliveidle", "250");
        config.put("connectionpool.3.keepaliveinterval", "25");
        config.put("connectionpool.3.keepalivecount", "2");
        config.put("connectionpool.3.enabled", "true");

        changeDynamicConfiguration(config);
    }

    @Test
    public void testAcquiresWaitForBorrowTimeoutWhenPoolIsBusy() throws Exception {
        stubFor(post(urlEqualTo("/slow.html")).willReturn(aResponse()
                .withStatus(200)
                .withFixedDelay(1_000)
                .withBody("ok")));

        final Properties config = new Properties(HTTP_ADMIN_SERVER_CONFIG);
        startServer(config);
        config.put("listener.1.host", "localhost");
        config.put("listener.1.port", "8086");
        config.put("listener.1.enabled", "true");
        config.put("backend.1.id", "localhost");
        config.put("backend.1.enabled", "true");
        config.put("backend.1.host", "localhost");
        config.put("backend.1.port", String.valueOf(wireMockRule.getPort()));
        config.put("director.1.id", "*");
        config.put("director.1.backends", "localhost");
        config.put("director.1.enabled", "true");
        config.put("route.100.id", "default");
        config.put("route.100.enabled", "true");
        config.put("route.100.match", "all");
        config.put("route.100.action", "proxy-all");
        // one connection: past the default queue of 2 * maxConnections, acquires used to be rejected at once
        config.put("connectionsmanager.maxconnectionsperendpoint", "1");
        config.put("connectionsmanager.borrowtimeout", "30000");
        changeDynamicConfiguration(config);

        // a body keeps the request on HTTP/1.1, whose pool is shared across requests
        final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        final HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8086/slow.html"))
                .POST(HttpRequest.BodyPublishers.ofString("body"))
                .build();
        final List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            responses.add(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
        }
        for (final CompletableFuture<HttpResponse<String>> response : responses) {
            assertEquals(200, response.get(30, TimeUnit.SECONDS).statusCode());
        }
    }

    @Test
    public void hostHeaderTest() throws Exception {
        configureAndStartServer();
        int port = server.getLocalPort();
        String hostname = "localhost";
        String path = "/index.html";

        //No Http header host
        String response = sendRequest(false, hostname, port, path, null);
        assertThat(response, containsString("Bad request"));

        //Add Http header host
        String response2 = sendRequest(true, hostname, port, path, "localhost");
        assertThat(response2, containsString("it <b>works</b> !!"));

        //Empty header host
        String response3 = sendRequest(true, hostname, port, path, "");
        assertThat(response3, containsString("Bad request"));

        //Empty header host
        String response4 = sendRequest(true, hostname, port, path, " ");
        assertThat(response4, containsString("Bad request"));

        //Header host with special character
        String response5 = sendRequest(true, hostname, port, path, "local%&&host");
        assertThat(response5, containsString("Bad request"));

        //Header host with multiple domain
        String response6 = sendRequest(true, hostname, port, path, "localhost1,localhost2");
        assertThat(response6, containsString("Bad request"));

        //Ip address as host header
        String response7 = sendRequest(true, hostname, port, path, "127.0.0.1");
        assertThat(response7, containsString("it <b>works</b> !!"));

        //Invalid ip address
        String response8 = sendRequest(true, hostname, port, path, "256.0.0.0");
        assertThat(response8, containsString("Bad request"));

        //Ip address as host header with port
        String response9 = sendRequest(true, hostname, port, path, "127.0.0.1:8080");
        assertThat(response9, containsString("it <b>works</b> !!"));

        //Hostname as host header with port
        String response10 = sendRequest(true, hostname, port, path, "localhost:8080");
        assertThat(response10, containsString("it <b>works</b> !!"));

        //Hostname as host header with port
        String response11 = sendRequest(true, hostname, port, path, "localhost:8080&");
        assertThat(response11, containsString("Bad Request"));

        //Invalid hostname
        String response12 = sendRequest(true, hostname, port, path, "::::8080::9999");
        assertThat(response12, containsString("Bad Request"));

        //Add Http header host
        String response13 = sendRequest(true, hostname, port, path, "localhost3");
        assertThat(response13, containsString("it <b>works</b> !!"));
    }

    public String sendRequest(boolean addHeaderHost, String hostname, int port, String path, String headerHost) throws IOException {

        Socket socket = new Socket(hostname, port);
        OutputStreamWriter out = new OutputStreamWriter(socket.getOutputStream());
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
        StringBuilder sb = new StringBuilder();

        // Send the HTTP request without the Host header
        out.write("GET " + path + " HTTP/1.1\r\n");
        out.write("Connection: close\r\n");
        if (addHeaderHost) {
            out.write("Host: " + headerHost + "\r\n");
        }
        out.write("\r\n");
        out.flush();

        // Read the response from the server
        String line;
        while ((line = in.readLine()) != null) {
            sb.append(line);
        }

        // Close the socket and streams
        in.close();
        out.close();
        socket.close();

        return sb.toString();
    }

    @Test
    public void test() throws Exception {
        configureAndStartServer();
        int port = server.getLocalPort();

        // default pool
        ConnectionPoolConfiguration defaultPool = new ConnectionPoolConfiguration(
                "*", "*", 10, 5_000, 10_000, 15_000, 20_000, 100_000, 50_000, 500, 50, 5, true,true
        );
        {
            ConnectionProvider provider = server.getProxyRequestsManager().getConnectionsManager().getConnectionProvider(defaultPool);
            assertThat(provider, not(nullValue()));
            Map<SocketAddress, Integer> maxConnectionsPerHost = provider.maxConnectionsPerHost();
            assertThat(maxConnectionsPerHost, is(notNullValue(Map.class)));
            assertThat(maxConnectionsPerHost.size(), is(2));
            assertTrue(maxConnectionsPerHost.values().stream().allMatch(e -> e == 10));
        }

        // pool with defaults
        ConnectionPoolConfiguration poolWithDefaults = new ConnectionPoolConfiguration(
                "localhost", "localhost", 10, 5_000, 10_000, 15_000, 20_000, 100_000, 50_000, 500, 50, 5, true, true
        );
        {
            ConnectionProvider provider = server.getProxyRequestsManager().getConnectionsManager().getConnectionProvider(poolWithDefaults);
            assertThat(provider, not(nullValue()));
            Map<SocketAddress, Integer> maxConnectionsPerHost = provider.maxConnectionsPerHost();
            assertThat(maxConnectionsPerHost, is(notNullValue(Map.class)));
            assertThat(maxConnectionsPerHost.size(), is(2));
            assertTrue(maxConnectionsPerHost.values().stream().allMatch(e -> e == 10));
        }

        // custom pool
        ConnectionPoolConfiguration customPool = new ConnectionPoolConfiguration(
                "localhosts", "localhost[0-9]", 20, 21_000, 22_000, 23_000, 24_000, 100_000, 25_000, 250, 25, 2, true,true
        );
        {
            ConnectionProvider provider = server.getProxyRequestsManager().getConnectionsManager().getConnectionProvider(customPool);
            assertThat(provider, not(nullValue()));
            Map<SocketAddress, Integer> maxConnectionsPerHost = provider.maxConnectionsPerHost();
            assertThat(maxConnectionsPerHost, is(notNullValue(Map.class)));
            assertThat(maxConnectionsPerHost.size(), is(2));
            assertTrue(maxConnectionsPerHost.values().stream().allMatch(e -> e == 20));
        }

        // connection pool selection
        ConnectionsManager connectionsManager = server.getProxyRequestsManager().getConnectionsManager();

        // default provider
        {
            HttpServerRequest request = mock(HttpServerRequest.class);
            ProxyRequest proxyRequest = mock(ProxyRequest.class);
            when(proxyRequest.getRequest()).thenReturn(request);
            when(proxyRequest.getRequestHostname()).thenReturn("localhostx");

            final String hostName = proxyRequest.getRequestHostname();
            final ConnectionPoolConfiguration configuration = connectionsManager.findConnectionPool(hostName);
            final ConnectionProvider provider = connectionsManager.getConnectionProvider(configuration);
            assertThat(configuration, is(defaultPool));
            Map<SocketAddress, Integer> maxConnectionsPerHost = provider.maxConnectionsPerHost();
            assertThat(maxConnectionsPerHost, is(notNullValue(Map.class)));
            assertThat(maxConnectionsPerHost.size(), is(2));
            assertTrue(maxConnectionsPerHost.values().stream().allMatch(e -> e == 10));

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\n" + HttpHeaderNames.HOST + ": localhostx" + "\r\n\r\n");
                assertEquals("it <b>works</b> !!", resp.getBodyString());
            }
            Map<String, HttpProxyServer.ConnectionPoolStats> stats = server.getConnectionPoolsStats().get(EndpointKey.make("localhost", wireMockRule.getPort()));
            assertThat(stats.get("*").getTotalConnections(), is(1));
            assertThat(stats.get("localhost"), is(nullValue()));
            assertThat(stats.get("localhosts"), is(nullValue()));
        }

        // provider with defaults
        {
            HttpServerRequest request = mock(HttpServerRequest.class);
            ProxyRequest proxyRequest = mock(ProxyRequest.class);
            when(proxyRequest.getRequest()).thenReturn(request);
            when(proxyRequest.getRequestHostname()).thenReturn("localhost");

            final String hostName = proxyRequest.getRequestHostname();
            final ConnectionPoolConfiguration configuration = connectionsManager.findConnectionPool(hostName);
            final ConnectionProvider provider = connectionsManager.getConnectionProvider(configuration);
            assertThat(configuration, is(poolWithDefaults));
            Map<SocketAddress, Integer> maxConnectionsPerHost = provider.maxConnectionsPerHost();
            assertThat(maxConnectionsPerHost, is(notNullValue(Map.class)));
            assertThat(maxConnectionsPerHost.size(), is(2));
            assertTrue(maxConnectionsPerHost.values().stream().allMatch(e -> e == 10));

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\n" + HttpHeaderNames.HOST + ": localhost" + "\r\n\r\n");
                assertEquals("it <b>works</b> !!", resp.getBodyString());
            }
            Map<String, HttpProxyServer.ConnectionPoolStats> stats = server.getConnectionPoolsStats().get(EndpointKey.make("localhost", wireMockRule.getPort()));
            assertThat(stats.get("*").getTotalConnections(), is(1));
            assertThat(stats.get("localhost").getTotalConnections(), is(1));
            assertThat(stats.get("localhosts"), is(nullValue()));
        }

        // custom provider
        {
            HttpServerRequest request = mock(HttpServerRequest.class);
            ProxyRequest proxyRequest = mock(ProxyRequest.class);
            when(proxyRequest.getRequest()).thenReturn(request);
            when(proxyRequest.getRequestHostname()).thenReturn("localhost3");

            final String hostName = proxyRequest.getRequestHostname();
            final ConnectionPoolConfiguration configuration = connectionsManager.findConnectionPool(hostName);
            final ConnectionProvider provider = connectionsManager.getConnectionProvider(configuration);
            assertThat(configuration, is(customPool));
            Map<SocketAddress, Integer> maxConnectionsPerHost = provider.maxConnectionsPerHost();
            assertThat(maxConnectionsPerHost, is(notNullValue(Map.class)));
            assertThat(maxConnectionsPerHost.size(), is(2));
            assertTrue(maxConnectionsPerHost.values().stream().allMatch(e -> e == 20));

            try (RawHttpClient client = new RawHttpClient("localhost", port)) {
                RawHttpClient.HttpResponse resp = client.executeRequest("GET /index.html HTTP/1.1\r\n" + HttpHeaderNames.HOST + ": localhost3" + "\r\n\r\n");
                assertEquals("it <b>works</b> !!", resp.getBodyString());
            }
            Map<String, HttpProxyServer.ConnectionPoolStats> stats = server.getConnectionPoolsStats().get(EndpointKey.make("localhost", wireMockRule.getPort()));
            assertThat(stats.get("*").getTotalConnections(), is(1));
            assertThat(stats.get("localhost").getTotalConnections(), is(1));
            assertThat(stats.get("localhosts").getTotalConnections(), is(1));
        }
    }

    @Test
    public void testAPIResource() throws Exception {
        configureAndStartServer();
        int port = server.getLocalPort();

        try (RawHttpClient client = new RawHttpClient("localhost", port)) {
            String s1 = client.get("/index.html").getBodyString();
            assertEquals("it <b>works</b> !!", s1);
        }

        try (RawHttpClient client = new RawHttpClient("localhost", 8761)) {
            RawHttpClient.HttpResponse response = client.get("/api/connectionpools", credentials);
            TypeReference<HashMap<String, ConnectionPoolsResource.ConnectionPoolBean>> typeRef = new TypeReference<HashMap<String, ConnectionPoolsResource.ConnectionPoolBean>>() {
            };
            Map<String, ConnectionPoolsResource.ConnectionPoolBean> pools = MAPPER.readValue(response.getBodyString(), typeRef);
            assertThat(pools.size(), is(4));

            // default pool
            assertThat(pools.get("*"), is(new ConnectionPoolsResource.ConnectionPoolBean(
                    "*", "*", 10, 5_000, 10_000, 15_000, 20_000, 100_000, 50_000, 500, 50, 5, true,true, 0
            )));

            // pool with defaults
            assertThat(pools.get("localhost"), is(new ConnectionPoolsResource.ConnectionPoolBean(
                    "localhost", "localhost", 10, 5_000, 10_000, 15_000, 20_000, 100_000,50_000, 500, 50, 5, true,true, 1
            )));

            // disabled custom pool
            assertThat(pools.get("localhost2"), is(new ConnectionPoolsResource.ConnectionPoolBean(
                    "localhost2", "localhost2", 10, 5_000, 10_000, 15_000, 20_000, 100_000, 50_000, 500, 50, 5, true, false, 0
            )));

            // custom pool
            assertThat(pools.get("localhosts"), is(new ConnectionPoolsResource.ConnectionPoolBean(
                    "localhosts", "localhost[0-9]", 20, 21_000, 22_000, 23_000, 24_000, 100_000, 25_000, 250, 25, 2, true, true, 0
            )));
        }
    }

    private static File newFolder(File root, String... subDirs) throws IOException {
        String subFolder = String.join("/", subDirs) + "-" + System.nanoTime();
        File result = new File(root, subFolder);
        if (!result.mkdirs()) {
            throw new IOException("Couldn't create folders " + root);
        }
        return result;
    }
}
