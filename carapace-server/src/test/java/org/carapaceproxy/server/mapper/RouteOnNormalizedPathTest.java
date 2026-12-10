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
package org.carapaceproxy.server.mapper;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.carapaceproxy.core.StaticContentsManager.CLASSPATH_RESOURCE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Properties;
import org.carapaceproxy.configstore.PropertiesConfigurationStore;
import org.carapaceproxy.core.HttpProxyServer;
import org.carapaceproxy.utils.RawHttpClient;
import org.carapaceproxy.utils.TestUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

/**
 * A route on {@code request.uri} sees the path as a backend reads it, while the request is forwarded as received.
 */
public class RouteOnNormalizedPathTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private WireMockServer backend;
    private HttpProxyServer server;
    private File accessLog;
    private ListAppender<ILoggingEvent> logAppender;

    /**
     * Start a backend and a proxy with a route that answers 403 on {@code /admin} and proxies anything else.
     *
     * @throws Exception if the proxy does not start
     */
    @Before
    public void setUp() throws Exception {
        backend = new WireMockServer(options().dynamicPort());
        backend.start();
        backend.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("backend")));
        accessLog = new File(tmpDir.getRoot(), "access.log");

        final Properties configuration = new Properties();
        configuration.put("healthmanager.tolerant", "true");
        configuration.put("accesslog.path", accessLog.getAbsolutePath());
        configuration.put("backend.1.id", "foo");
        configuration.put("backend.1.host", "localhost");
        configuration.put("backend.1.port", String.valueOf(backend.port()));
        configuration.put("backend.1.enabled", "true");
        configuration.put("director.1.id", "*");
        configuration.put("director.1.backends", "*");
        configuration.put("director.1.enabled", "true");
        configuration.put("listener.1.host", "localhost");
        configuration.put("listener.1.port", String.valueOf(TestUtils.getFreePort()));
        configuration.put("listener.1.ssl", "false");
        configuration.put("listener.1.enabled", "true");
        configuration.put("action.1.id", "deny");
        configuration.put("action.1.enabled", "true");
        configuration.put("action.1.type", "static");
        configuration.put("action.1.file", CLASSPATH_RESOURCE + "/test-static-page.html");
        configuration.put("action.1.code", "403");
        configuration.put("route.1.id", "deny-admin");
        configuration.put("route.1.enabled", "true");
        configuration.put("route.1.match", "request.uri ~ \"/admin.*\"");
        configuration.put("route.1.action", "deny");
        configuration.put("route.10.id", "default");
        configuration.put("route.10.enabled", "true");
        configuration.put("route.10.match", "all");
        configuration.put("route.10.action", "proxy-all");

        logAppender = new ListAppender<>();
        logAppender.start();
        rootLogger().addAppender(logAppender);

        server = new HttpProxyServer(StandardEndpointMapper::new, tmpDir.newFolder());
        server.configureAtBoot(new PropertiesConfigurationStore(configuration));
        server.start();
    }

    /**
     * Stop the proxy, if a test has not closed it already, and the backend.
     *
     * @throws Exception if the proxy does not close
     */
    @After
    public void tearDown() throws Exception {
        rootLogger().detachAppender(logAppender);
        if (server != null) {
            server.close();
        }
        backend.stop();
    }

    @Test
    public void routeMatchesTheDecodedNormalizedPath() throws Exception {
        // one case per rule: RequestPathTest covers the rules in detail
        assertAnsweredHere(403, "/admin");
        assertAnsweredHere(403, "/%61dmin");
        assertAnsweredHere(403, "/x/../admin");
        assertAnsweredHere(403, "/x/..;/admin");
        assertAnsweredHere(403, "//admin");
        assertAnsweredHere(403, "/admin%0A");
    }

    @Test
    public void ambiguousEncodingsInThePathAreRefused() throws Exception {
        assertAnsweredHere(400, "/x/..%2fadmin");
        assertAnsweredHere(400, "/a%2Fb");
        assertAnsweredHere(400, "/a%5Cb");
        assertAnsweredHere(400, "/a%00");
        assertAnsweredHere(400, "/a\\b");
        assertAnsweredHere(400, "/admin#/../../public");
        assertAnsweredHere(400, "/admin\u0000/../../public");
        assertAnsweredHere(400, "http://localhost/a%2Fb");
        assertTrue(logAppender.list.toString(), logAppender.list.stream().noneMatch(event -> event.getLevel() == Level.ERROR));
    }

    @Test
    public void requestIsForwardedAndLoggedAsReceived() throws Exception {
        assertForwardedAs("/%61", "/%61");
        assertForwardedAs("/x/./a", "/x/./a");
        assertForwardedAs("/a?x=%2F", "/a?x=%2F");
        assertForwardedAs("/a;b", "/a;b");
        // closing the server flushes the access log
        server.close();
        server = null;
        final String log = Files.readString(accessLog.toPath(), StandardCharsets.UTF_8);
        assertTrue(log, log.contains(" /%61]"));
        assertTrue(log, log.contains(" /x/./a]"));
    }

    /**
     * Send a request and check that the backend received it with the given target.
     *
     * @param expected the target the backend has to receive
     * @param target   the target to send
     * @throws Exception if the request fails
     */
    private void assertForwardedAs(final String expected, final String target) throws Exception {
        backend.resetRequests();
        assertEquals("backend", send(target).getBodyString());
        backend.verify(1, anyRequestedFor(urlEqualTo(expected)));
    }

    /**
     * Send a request and check that the proxy answered it without calling the backend.
     *
     * @param status the expected status
     * @param target the target to send
     * @throws Exception if the request fails
     */
    private void assertAnsweredHere(final int status, final String target) throws Exception {
        backend.resetRequests();
        final RawHttpClient.HttpResponse response = send(target);
        assertTrue(target + " " + response.getStatusLine(), response.getStatusLine().contains(" " + status + " "));
        backend.verify(0, anyRequestedFor(anyUrl()));
    }

    /**
     * Send a GET with the given target over a new HTTP/1.1 connection.
     *
     * @param target the raw request target
     * @return the response
     * @throws Exception if the request fails
     */
    private RawHttpClient.HttpResponse send(final String target) throws Exception {
        try (RawHttpClient client = new RawHttpClient("localhost", server.getLocalPort())) {
            return client.executeRequest("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
        }
    }

    /**
     * Get the root logger, to catch any ERROR logged while serving the requests.
     *
     * @return the Logback root logger
     */
    private static Logger rootLogger() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }
}
