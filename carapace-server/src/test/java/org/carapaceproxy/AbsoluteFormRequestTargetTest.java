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
package org.carapaceproxy;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.util.List;
import java.util.stream.Collectors;
import org.carapaceproxy.core.HttpProxyServer;
import org.carapaceproxy.core.ProxyRequestsManager;
import org.carapaceproxy.utils.RawHttpClient;
import org.carapaceproxy.utils.TestEndpointMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

/**
 * Which request targets reach the backend, and as what: the backend comes from the mapper, whatever the request target names.
 */
public class AbsoluteFormRequestTargetTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private WireMockServer backend;
    private WireMockServer other;
    private HttpProxyServer server;
    private String otherAuthority;

    @Before
    public void setUp() throws Exception {
        backend = new WireMockServer(options().dynamicPort());
        other = new WireMockServer(options().dynamicPort());
        backend.start();
        other.start();
        backend.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("backend")));
        other.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("other")));
        otherAuthority = "localhost:" + other.port();

        final TestEndpointMapper mapper = new TestEndpointMapper("localhost", backend.port());
        server = HttpProxyServer.buildForTests("localhost", 0, mapper, tmpDir.getRoot());
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
        backend.stop();
        other.stop();
    }

    @Test
    public void absoluteFormKeepsOnlyPathAndQuery() throws Exception {
        // the path stays as the client encoded it
        assertForwardedAs("/%61", "http://" + otherAuthority + "/%61");
        assertForwardedAs("/%61", "HTTP://" + otherAuthority + "/%61");
        // a Latin-1 line terminator in the path does not end the target
        assertEquals("backend", send("GET", "http://" + otherAuthority + "/a\u0085").getBodyString());
        assertForwardedAs("/", "http://" + otherAuthority);
        assertForwardedAs("/a", "http://user@" + otherAuthority + "/a");
        assertForwardedAs("/?x=1", "http://" + otherAuthority + "?x=1");
        assertForwardedAs("/a?u=http://" + otherAuthority + "/b", "http://" + otherAuthority + "/a?u=http://" + otherAuthority + "/b");
    }

    @Test
    public void originFormIsForwardedUnchanged() throws Exception {
        assertForwardedAs("/a?u=http://" + otherAuthority + "/b", "/a?u=http://" + otherAuthority + "/b");
        assertForwardedAs("//" + otherAuthority + "/a", "//" + otherAuthority + "/a");
        // characters that a URI does not allow in the path are forwarded too
        assertForwardedAs("/a|b", "/a|b");
    }

    @Test
    public void otherFormsAreRefused() throws Exception {
        assertAnsweredHere(400, "GET", otherAuthority + "/a");
        assertAnsweredHere(400, "GET", "?x=1");
        // an absolute form needs a valid scheme and a host
        assertAnsweredHere(400, "GET", "http:///a");
        assertAnsweredHere(400, "GET", "http://:80/a");
        assertAnsweredHere(400, "GET", "http://user@/a");
        assertAnsweredHere(400, "GET", "http://" + otherAuthority + "#f/a");
        assertAnsweredHere(400, "GET", "1http://" + otherAuthority + "/a");
    }

    @Test
    public void invalidEscapesInThePathAndControlCharactersAreRefused() throws Exception {
        // the body shows that the proxy answered, not the HTTP/1.1 decoder
        for (final String target : List.of("/a%zz", "/a%", "/a%4", "/a%\u00e9", "http://" + otherAuthority + "/a%zz",
                "/a\u0000b", "/a\u0001b", "/a\u007Fb", "/a?x=\u0000", "/a?x=\u0001", "/a?x=\u007F", "/a?x=1&y=\u001F")) {
            assertTrue(target, assertAnsweredHere(400, "GET", target).getBodyString().contains("Bad request"));
        }
    }

    @Test
    public void refusedTargetsAreLoggedWithoutSecrets() throws Exception {
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        final Logger logger = (Logger) LoggerFactory.getLogger(ProxyRequestsManager.class);
        appender.start();
        logger.addAppender(appender);
        try {
            assertAnsweredHere(400, "GET", "http://user:secret@" + otherAuthority + "/a%zz?token=secret");
            assertAnsweredHere(400, "GET", "/a\u0001b");
            assertAnsweredHere(400, "GET", "a\u0085");
            assertAnsweredHere(400, "GET", "/a?token=secret\u0001");
        } finally {
            logger.detachAppender(appender);
        }
        final String logged = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
        assertTrue(logged, logged.contains("GET http://...@" + otherAuthority + "/a%zz?... from"));
        assertTrue(logged, logged.contains("GET /a\\x01b from"));
        assertTrue(logged, logged.contains("\\x85 from"));
        assertTrue(logged, logged.contains("control character in the query: GET /a?... from"));
        assertFalse(logged, logged.contains("secret"));
        assertFalse(logged, logged.contains("\u0001"));
    }

    @Test
    public void serverWideOptionsIsAnsweredHere() throws Exception {
        final RawHttpClient.HttpResponse response = assertAnsweredHere(200, "OPTIONS", "*");
        assertTrue(response.getHeaderLines().toString(), response.getHeaderLines().stream()
                .anyMatch(line -> line.toLowerCase().startsWith("allow: get, head, ")));
        assertTrue(response.getHeaderLines().toString(), response.getHeaderLines().stream()
                .anyMatch(line -> line.toLowerCase().startsWith("content-length: 0")));
    }

    @Test
    public void serverWideOptionsWithConflictingFramingIsRefused() throws Exception {
        // the framing headers are checked before the local answers
        backend.resetRequests();
        try (RawHttpClient client = new RawHttpClient("localhost", server.getLocalPort())) {
            final RawHttpClient.HttpResponse response = client.executeRequest("OPTIONS * HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Length: 0\r\nTransfer-Encoding: gzip\r\nConnection: close\r\n\r\n");
            assertTrue(response.getStatusLine(), response.getStatusLine().contains(" 400 "));
        }
        backend.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void connectIsNotImplemented() throws Exception {
        assertAnsweredHere(501, "CONNECT", otherAuthority);
    }

    private void assertForwardedAs(final String expected, final String target) throws Exception {
        backend.resetRequests();
        assertEquals("backend", send("GET", target).getBodyString());
        backend.verify(1, anyRequestedFor(urlEqualTo(expected)));
        other.verify(0, anyRequestedFor(anyUrl()));
    }

    private RawHttpClient.HttpResponse assertAnsweredHere(final int status, final String method, final String target) throws Exception {
        backend.resetRequests();
        final RawHttpClient.HttpResponse response = send(method, target);
        assertTrue(response.getStatusLine(), response.getStatusLine().contains(" " + status + " "));
        backend.verify(0, anyRequestedFor(anyUrl()));
        other.verify(0, anyRequestedFor(anyUrl()));
        return response;
    }

    private RawHttpClient.HttpResponse send(final String method, final String target) throws Exception {
        try (RawHttpClient client = new RawHttpClient("localhost", server.getLocalPort())) {
            return client.executeRequest(method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
        }
    }
}
