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
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.server.config.SSLCertificateConfiguration;
import org.carapaceproxy.utils.HttpTestUtils;
import org.carapaceproxy.utils.RawBackend;
import org.carapaceproxy.utils.TestEndpointMapper;
import org.carapaceproxy.utils.TestUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import reactor.netty.http.HttpProtocol;

/**
 * Brackets in a request target reach the backend as {@code %5B}/{@code %5D} on every listener.
 */
public class ForwardedTargetTest {

    private static final String TARGET = "/nl/res/1/[ico:v_button]?a[]=1";
    private static final String FORWARDED = "/nl/res/1/%5Bico:v_button%5D?a%5B%5D=1";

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
        try (Socket socket = new Socket("localhost", server.getLocalPort())) {
            send(socket, TARGET);
        }
        assertEquals(FORWARDED, backend.nextTarget(10_000));
    }

    @Test
    public void bracketsOverTlsWithoutAlpn() throws Exception {
        assertBracketsForwardedOverTls(null, "");
    }

    @Test
    public void bracketsOverTlsWithAlpnHttp11() throws Exception {
        assertBracketsForwardedOverTls("http/1.1", "http/1.1");
    }

    private static void send(final Socket socket, final String target) throws Exception {
        socket.setSoTimeout(10_000);
        final OutputStream out = socket.getOutputStream();
        out.write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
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
            send(socket, TARGET);
            assertEquals(FORWARDED, backend.nextTarget(10_000));
        }
    }

    private void startServer() throws Exception {
        server = new HttpProxyServer(new TestEndpointMapper("localhost", backend.port()), tmpDir.newFolder());
        server.addListener(NetworkListenerConfiguration.withoutSsl("localhost", 0, Set.of(HttpProtocol.HTTP11)));
        server.start();
    }
}
