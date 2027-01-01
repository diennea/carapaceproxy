package org.carapaceproxy.listeners;

import static org.carapaceproxy.utils.CertificatesTestUtils.generateSampleChainData;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.carapaceproxy.configstore.CertificateData;
import org.carapaceproxy.configstore.PropertiesConfigurationStore;
import org.carapaceproxy.core.EndpointKey;
import org.carapaceproxy.core.HttpProxyServer;
import org.carapaceproxy.core.ListeningChannel;
import org.carapaceproxy.server.certificates.DynamicCertificateState;
import org.carapaceproxy.server.config.ConfigurationChangeInProgressException;
import org.carapaceproxy.server.mapper.StandardEndpointMapper;
import org.carapaceproxy.utils.RawHttpClient;
import org.carapaceproxy.utils.TestUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ListenerConfigurationTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private EndpointKey plainKey;
    private EndpointKey tlsKey;
    private Map<EndpointKey, ListeningChannel> listeners;
    private ListeningChannel plain;
    private ListeningChannel tls;

    @Test
    public void testListenerKeepAliveConfiguration() throws Exception {
        try (HttpProxyServer server = new HttpProxyServer(StandardEndpointMapper::new, tmpDir.newFolder())) {

            {
                Properties configuration = new Properties();
                configuration.put("listener.1.host", "localhost");
                configuration.put("listener.1.port", "8080");
                configuration.put("listener.1.enabled", "true");

                server.configureAtBoot(new PropertiesConfigurationStore(configuration));
            }
            server.start();

            EndpointKey listenerKey = new EndpointKey("localhost", 8080);

            {
                Map<EndpointKey, ListeningChannel> listeners = server.getListeners().getListeningChannels();

                //check default configuration
                assertTrue(listeners.get(listenerKey).getConfig().keepAlive());
                assertEquals(128, listeners.get(listenerKey).getConfig().soBacklog());
                assertEquals(300, listeners.get(listenerKey).getConfig().keepAliveIdle());
                assertEquals(60, listeners.get(listenerKey).getConfig().keepAliveInterval());
                assertEquals(8, listeners.get(listenerKey).getConfig().keepAliveCount());
                assertEquals(1000, listeners.get(listenerKey).getConfig().maxKeepAliveRequests());
            }
            //disable keepAlive
            {
                Properties configuration = new Properties();
                configuration.put("listener.1.host", "localhost");
                configuration.put("listener.1.port", "8080");
                configuration.put("listener.1.keepalive", "false");
                configuration.put("listener.1.enabled", "true");

                reloadConfiguration(configuration, server);

                Map<EndpointKey, ListeningChannel> listeners = server.getListeners().getListeningChannels();

                assertEquals(1, listeners.size());
                assertFalse(listeners.get(listenerKey).getConfig().keepAlive());
            }

            //customize keepAlive options
            {
                Properties configuration = new Properties();
                // SSL Listener
                configuration.put("listener.1.host", "localhost");
                configuration.put("listener.1.port", "8080");
                configuration.put("listener.1.keepalive", "true");
                configuration.put("listener.1.keepaliveidle", "10");
                configuration.put("listener.1.keepaliveinterval", "5");
                configuration.put("listener.1.keepalivecount", "2");
                configuration.put("listener.1.maxkeepaliverequests", "2");
                configuration.put("listener.1.sobacklog", "10");
                configuration.put("listener.1.enabled", "true");
                reloadConfiguration(configuration, server);

                Map<EndpointKey, ListeningChannel> listeners = server.getListeners().getListeningChannels();

                assertTrue(listeners.get(listenerKey).getConfig().keepAlive());
                assertEquals(10, listeners.get(listenerKey).getConfig().soBacklog());
                assertEquals(10, listeners.get(listenerKey).getConfig().keepAliveIdle());
                assertEquals(5, listeners.get(listenerKey).getConfig().keepAliveInterval());
                assertEquals(2, listeners.get(listenerKey).getConfig().keepAliveCount());
                assertEquals(2, listeners.get(listenerKey).getConfig().maxKeepAliveRequests());
            }

            //negative maxkeepAliverequests
            // value accepted -1, 1, >0
            {
                try {
                    Properties configuration = new Properties();
                    configuration.put("listener.1.host", "localhost");
                    configuration.put("listener.1.port", "8080");
                    configuration.put("listener.1.keepalive", "true");
                    configuration.put("listener.1.maxkeepaliverequests", "-10"); // negative value not valid
                    configuration.put("listener.1.enabled", "true");

                    reloadConfiguration(configuration, server);

                } catch (IllegalArgumentException e) {
                    assertTrue(e.getMessage().contains("maxKeepAliveRequests must be positive or -1"));
                }
            }

            // maxkeepAliverequests = 0
            // value accepted -1, 1, >0
            {
                try {
                    Properties configuration = new Properties();
                    configuration.put("listener.1.host", "localhost");
                    configuration.put("listener.1.port", "8080");
                    configuration.put("listener.1.keepalive", "true");
                    configuration.put("listener.1.maxkeepaliverequests", "0"); //0 is not valid
                    configuration.put("listener.1.enabled", "true");

                    reloadConfiguration(configuration, server);

                } catch (IllegalArgumentException e) {
                    assertTrue(e.getMessage().contains("maxKeepAliveRequests must be positive or -1"));
                }
            }
        }
    }

    @Test
    public void testListenerWaitsForThePortToBeReleased() throws Exception {
        ServerSocket occupant = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int port = occupant.getLocalPort();
        Thread release = new Thread(() -> {
            try {
                Thread.sleep(500); // the first binds fail, a retry within the second succeeds
                occupant.close();
            } catch (InterruptedException | IOException e) {
                throw new RuntimeException(e);
            }
        });
        release.start();
        try (HttpProxyServer server = newServerListeningOn(port)) {
            server.start();
            assertNotNull(server.getListeners().getListeningChannels()
                    .get(new EndpointKey("127.0.0.1", port)));
        } finally {
            release.join();
        }
    }

    @Test
    public void testListenerFailsWhenThePortStaysBusy() throws Exception {
        try (ServerSocket occupant = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             HttpProxyServer server = newServerListeningOn(occupant.getLocalPort())) {
            // the first attempt alone takes 2 seconds: the second of retries is counted after it
            blockEventLoops(server, 2_000);
            long start = System.nanoTime();
            // the failed bind is logged, not thrown: the listener stays down
            server.start();
            assertTrue(System.nanoTime() - start >= 3_000_000_000L);
            assertFalse(server.getListeners().getListeningChannels()
                    .containsKey(new EndpointKey("127.0.0.1", occupant.getLocalPort())));
        }
    }

    @Test
    public void testUnchangedListenersKeepRunning() throws Exception {
        Properties configuration = plainAndTlsListeners();
        try (HttpProxyServer server = startServer(configuration);
             RawHttpClient client = new RawHttpClient("localhost", plainKey.port())) {
            String statusLine = client.get("/").getStatusLine();

            reloadConfiguration(configuration, server);

            assertSame(plain, listeners.get(plainKey));
            assertSame(tls, listeners.get(tlsKey));
            // the connection opened before the apply is still served
            assertEquals(statusLine, client.get("/").getStatusLine());
        }
    }

    @Test
    public void testUnchangedListenersKeepRunningWithAPortOffset() throws Exception {
        int offset = 1000;
        Properties configuration = plainAndTlsListeners();
        // the listeners still bind the free ports: the configured ones are lower by the offset
        configuration.put("listener.offset.port", String.valueOf(offset));
        configuration.put("listener.1.port", String.valueOf(plainKey.port() - offset));
        configuration.put("listener.2.port", String.valueOf(tlsKey.port() - offset));
        try (HttpProxyServer server = startServer(configuration)) {
            assertNotNull(plain);
            assertNotNull(tls);

            reloadConfiguration(configuration, server);
            assertSame(plain, listeners.get(plainKey));
            assertSame(tls, listeners.get(tlsKey));

            configuration.put("listener.1.keepalive", "false");
            reloadConfiguration(configuration, server);
            assertNotNull(listeners.get(plainKey));
            assertNotSame(plain, listeners.get(plainKey));
            assertSame(tls, listeners.get(tlsKey));
            assertEquals(2, listeners.size());
        }
    }

    @Test
    public void testListenerRestartsWhenItsConfigurationChanges() throws Exception {
        Properties configuration = plainAndTlsListeners();
        try (HttpProxyServer server = startServer(configuration)) {
            // the OCSP flag is part of the SSL contexts
            configuration.put("ocsp.enabled", "true");
            reloadConfiguration(configuration, server);
            assertSame(plain, listeners.get(plainKey));
            assertNotSame(tls, listeners.get(tlsKey));

            tls = listeners.get(tlsKey);
            configuration.put("listener.1.keepalive", "false");
            reloadConfiguration(configuration, server);
            assertNotSame(plain, listeners.get(plainKey));
            assertSame(tls, listeners.get(tlsKey));
        }
    }

    @Test
    public void testTlsListenerRestartsWhenACertificateFileChanges() throws Exception {
        Properties configuration = plainAndTlsListeners();
        try (HttpProxyServer server = startServer(configuration)) {
            Files.write(Path.of(configuration.getProperty("certificate.1.file")), generateSampleChainData());
            reloadConfiguration(configuration, server);

            assertSame(plain, listeners.get(plainKey));
            assertNotSame(tls, listeners.get(tlsKey));
        }
    }

    @Test
    public void testTlsListenerRestartsWhenACertificateIsIssued() throws Exception {
        Properties configuration = plainAndTlsListeners();
        configuration.put("certificate.2.hostname", "localhost");
        configuration.put("certificate.2.mode", "manual");
        try (HttpProxyServer server = startServer(configuration)) {
            // a certificate still without data is no reason to restart
            reloadConfiguration(configuration, server);
            assertSame(tls, listeners.get(tlsKey));

            server.getDynamicCertificatesManager().getConfigurationStore().saveCertificate(new CertificateData(
                    "localhost", Base64.getEncoder().encodeToString(generateSampleChainData()), DynamicCertificateState.AVAILABLE));
            server.getDynamicCertificatesManager().setStateOfCertificate("localhost", DynamicCertificateState.AVAILABLE);

            assertSame(plain, listeners.get(plainKey));
            assertNotSame(tls, listeners.get(tlsKey));
        }
    }

    @Test
    public void testListenerKeepsServingWhenItsRestartCannotBePrepared() throws Exception {
        Properties configuration = plainAndTlsListeners();
        try (HttpProxyServer server = startServer(configuration)) {
            Path served = Path.of(configuration.getProperty("certificate.1.file"));

            Files.writeString(served, "not a keystore");
            reloadConfiguration(configuration, server);

            assertSame(tls, listeners.get(tlsKey));
            try (RawHttpClient client = new RawHttpClient("localhost", tlsKey.port(), true)) {
                assertNotNull(client.get("/").getStatusLine());
            }

            // the restart is tried again as soon as it can succeed
            Files.write(served, generateSampleChainData());
            reloadConfiguration(configuration, server);

            assertNotSame(tls, listeners.get(tlsKey));
            assertNotNull(listeners.get(tlsKey));
        }
    }

    @Test
    public void testReloadsRunOneAtATime() throws Exception {
        try (HttpProxyServer server = startServer(plainAndTlsListeners())) {
            // like a certificate renewal, which reloads the listeners from its own thread
            FutureTask<Void> renewal = new FutureTask<>(() -> {
                server.getListeners().reloadCurrentConfiguration();
                return null;
            });

            // stands for an apply that is still restarting the listeners
            synchronized (server.getListeners()) {
                new Thread(renewal).start();
                assertThrows(TimeoutException.class, () -> renewal.get(500, TimeUnit.MILLISECONDS));
            }
            renewal.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testListenerRestartsWhenItsStopTimesOut() throws Exception {
        Properties configuration = plainAndTlsListeners();
        try (HttpProxyServer server = startServer(configuration)) {
            // the stop of the old listener gives up after 2 seconds: the event loops must stay busy for longer than that
            blockEventLoops(server, 4_000);
            configuration.put("listener.1.keepalive", "false");
            long start = System.nanoTime();
            reloadConfiguration(configuration, server);

            // the stop did time out
            assertTrue(System.nanoTime() - start >= 2_000_000_000L);
            assertNotNull(listeners.get(plainKey));
            assertNotSame(plain, listeners.get(plainKey));
            try (RawHttpClient client = new RawHttpClient("localhost", plainKey.port())) {
                assertNotNull(client.get("/").getStatusLine());
            }
        }
    }

    @Test
    public void testReloadAfterStopStartsNoListener() throws Exception {
        try (HttpProxyServer server = startServer(plainAndTlsListeners())) {
            server.getListeners().stop();
            // like a certificate renewal that gets to the listeners while the server shuts down
            server.getListeners().reloadCurrentConfiguration();

            assertTrue(listeners.isEmpty());
        }
    }

    private static void blockEventLoops(HttpProxyServer server, long millis) {
        for (EventExecutor eventLoop : server.getEventLoopGroup()) {
            eventLoop.execute(() -> {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    private Properties plainAndTlsListeners() throws Exception {
        plainKey = new EndpointKey("localhost", TestUtils.getFreePort());
        tlsKey = new EndpointKey("localhost", TestUtils.getFreePort());
        Properties configuration = new Properties();
        configuration.put("certificate.1.hostname", "*");
        configuration.put("certificate.1.file", Files.write(tmpDir.newFile().toPath(), generateSampleChainData()).toString());
        configuration.put("listener.1.host", plainKey.host());
        configuration.put("listener.1.port", String.valueOf(plainKey.port()));
        configuration.put("listener.2.host", tlsKey.host());
        configuration.put("listener.2.port", String.valueOf(tlsKey.port()));
        configuration.put("listener.2.ssl", "true");
        return configuration;
    }

    private HttpProxyServer startServer(Properties configuration) throws Exception {
        HttpProxyServer server = new HttpProxyServer(StandardEndpointMapper::new, tmpDir.newFolder());
        server.configureAtBoot(new PropertiesConfigurationStore(configuration));
        server.start();
        listeners = server.getListeners().getListeningChannels();
        plain = listeners.get(plainKey);
        tls = listeners.get(tlsKey);
        return server;
    }

    private HttpProxyServer newServerListeningOn(int port) throws Exception {
        HttpProxyServer server = new HttpProxyServer(StandardEndpointMapper::new, tmpDir.newFolder());
        Properties configuration = new Properties();
        configuration.put("listener.1.host", "127.0.0.1");
        configuration.put("listener.1.port", String.valueOf(port));
        configuration.put("listener.1.enabled", "true");
        server.configureAtBoot(new PropertiesConfigurationStore(configuration));
        return server;
    }

    private void reloadConfiguration(Properties configuration, final HttpProxyServer server) throws
            ConfigurationChangeInProgressException, InterruptedException {
        PropertiesConfigurationStore config = new PropertiesConfigurationStore(configuration);
        server.applyDynamicConfigurationFromAPI(config);
    }
}
