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

import static reactor.netty.ConnectionObserver.State.CONNECTED;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelOption;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.socket.nio.NioChannelOption;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleStateHandler;
import io.prometheus.client.Gauge;
import java.io.File;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import jdk.net.ExtendedSocketOptions;
import org.carapaceproxy.server.config.ConfigurationNotValidException;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.utils.PrometheusUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.netty.ChannelBindException;
import reactor.netty.DisposableServer;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.server.HttpServer;
import reactor.netty.tcp.SslProvider;

/**
 * Collection of listeners waiting for incoming clients requests on the configured HTTP ports.
 * <br>
 * While the {@link RuntimeServerConfiguration} is actually <i>mutable</i>, this class won't watch it for updates;
 * the caller should instead
 * request a {@link #reloadConfiguration(RuntimeServerConfiguration) reload of the configuration} manually.
 *
 * @author enrico.olivelli
 */
public class Listeners {

    public static final String OCSP_CERTIFICATE_CHAIN = "ocsp-certificate";

    private static final Logger LOG = LoggerFactory.getLogger(Listeners.class);

    private static final Gauge CURRENT_CONNECTED_CLIENTS_GAUGE = PrometheusUtils.createGauge(
            "clients", "current_connected", "currently connected clients"
    ).register();

    private final HttpProxyServer parent;
    private final ConcurrentMap<String, SslContext> sslContexts = new ConcurrentHashMap<>();
    private final ConcurrentMap<EndpointKey, ListeningChannel> listeningChannels = new ConcurrentHashMap<>();
    private final File basePath;
    private boolean started;
    private RuntimeServerConfiguration currentConfiguration;

    public Listeners(HttpProxyServer parent) {
        this.parent = parent;
        this.currentConfiguration = parent.getCurrentConfiguration();
        this.basePath = parent.getBasePath();
    }

    public RuntimeServerConfiguration getCurrentConfiguration() {
        return currentConfiguration;
    }

    public int getLocalPort() {
        for (final ListeningChannel listeningChannel : listeningChannels.values()) {
            final int port = listeningChannel.getChannelPort();
            if (port > 0) {
                return port;
            }
        }
        return -1;
    }

    public Map<EndpointKey, ListeningChannel> getListeningChannels() {
        return listeningChannels;
    }

    public synchronized void start() throws InterruptedException, ConfigurationNotValidException {
        started = true;
        reloadConfiguration(currentConfiguration);
    }

    /**
     * Apply a new configuration and refresh the listeners according to it.
     *
     * @param newConfiguration the configuration
     * @throws InterruptedException if it is interrupted while starting or stopping a listener
     * @see #reloadCurrentConfiguration()
     */
    synchronized void reloadConfiguration(final RuntimeServerConfiguration newConfiguration) throws InterruptedException, ConfigurationNotValidException {
        if (!started) {
            this.currentConfiguration = newConfiguration;
            return;
        }
        // Clear cached ssl contexts
        sslContexts.clear();
        // taken before any keystore is loaded: data changing meanwhile shows up as a difference at the next reload
        final Map<String, String> keystoreDigests = ListeningChannel.keystoreDigests(newConfiguration, parent);

        // stop dropped listeners, start new one
        final List<EndpointKey> listenersToStop = new ArrayList<>();
        final List<EndpointKey> listenersToRestart = new ArrayList<>();
        for (final Map.Entry<EndpointKey, ListeningChannel> channel : listeningChannels.entrySet()) {
            final EndpointKey hostPort = channel.getKey();
            final ListeningChannel listener = channel.getValue();
            // with a port offset the running listeners are kept by the port they bound, the configuration by the configured one
            final EndpointKey configuredKey = listener.getConfig().getKey();
            final NetworkListenerConfiguration newConfigurationForListener = newConfiguration.getListener(configuredKey);
            if (newConfigurationForListener == null) {
                LOG.info("listener: {} is to be shut down", hostPort);
                listenersToStop.add(hostPort);
                continue;
            }
            // compared with what the listener was built from, not with the last configuration applied, which can fail before it gets here
            final RuntimeServerConfiguration builtFrom = listener.getServerConfiguration();
            final boolean configurationChanged = !newConfigurationForListener.equals(listener.getConfig())
                    || !newConfiguration.getCertificates().equals(builtFrom.getCertificates())
                    || newConfiguration.getResponseCompressionThreshold() != builtFrom.getResponseCompressionThreshold()
                    || newConfiguration.getMaxHeaderSize() != builtFrom.getMaxHeaderSize()
                    || newConfigurationForListener.ssl() && newConfiguration.isOcspEnabled() != builtFrom.isOcspEnabled();
            // the data of a certificate can change while the configuration does not: an upload, a renewal, a restore
            final boolean certificateDataChanged = newConfigurationForListener.ssl()
                    && !keystoreDigests.equals(listener.getKeystoreDigests());
            if (configurationChanged || certificateDataChanged) {
                LOG.info("listener: {} is to be restarted (configuration changed: {}, certificate data changed: {})",
                        hostPort, configurationChanged, certificateDataChanged);
                listenersToRestart.add(configuredKey);
            }
        }
        final List<EndpointKey> listenersToStart = new ArrayList<>();
        for (final NetworkListenerConfiguration config : newConfiguration.getListeners()) {
            final EndpointKey key = config.getKey();
            if (listeningChannels.values().stream().noneMatch(listener -> listener.getConfig().getKey().equals(key))) {
                LOG.info("listener: {} is to be started", key);
                listenersToStart.add(key);
            }
        }

        // apply new configuration, this has to be done before rebooting listeners
        currentConfiguration = newConfiguration;

        // Per-listener try/catch isolates failures (e.g. disposeChannel timeouts, bad cert in bootListener)
        // so one listener cannot cascade into halting the whole reload. InterruptedException still aborts.
        try {
            for (final EndpointKey hostPort : listenersToStop) {
                LOG.info("Stopping {}", hostPort);
                try {
                    stopListener(hostPort);
                } catch (final RuntimeException ex) {
                    LOG.error("Failed to stop listener {}", hostPort, ex);
                }
            }

            for (final EndpointKey hostPort : listenersToRestart) {
                LOG.info("Restart {}", hostPort);
                try {
                    final var newConfigurationForListener = currentConfiguration.getListener(hostPort);
                    bootListener(newConfigurationForListener, keystoreDigests);
                } catch (final ConfigurationNotValidException | RuntimeException ex) {
                    LOG.error("Failed to restart listener {}", hostPort, ex);
                }
            }

            for (final EndpointKey hostPort : listenersToStart) {
                LOG.info("Starting {}", hostPort);
                try {
                    final var newConfigurationForListener = currentConfiguration.getListener(hostPort);
                    bootListener(newConfigurationForListener, keystoreDigests);
                } catch (final ConfigurationNotValidException | RuntimeException ex) {
                    LOG.error("Failed to start listener {}", hostPort, ex);
                }
            }
        } catch (final InterruptedException stopMe) {
            Thread.currentThread().interrupt();
            throw stopMe;
        }

        // the OCSP manager keeps its certificates across reloads: forget the ones no running listener staples
        parent.getOcspStaplingManager().retainCertificates(listeningChannels.values().stream()
                .flatMap(listener -> listener.getStapledCertificates().stream())
                .collect(Collectors.toSet()));
    }

    private void stopListener(EndpointKey hostPort) throws InterruptedException {
        final var channel = listeningChannels.remove(hostPort);
        if (channel != null) {
            channel.disposeChannel();
        }
    }

    private void bootListener(final NetworkListenerConfiguration config, final Map<String, String> keystoreDigests) throws InterruptedException, ConfigurationNotValidException {
        final ListeningChannel listeningChannel = new ListeningChannel(basePath, currentConfiguration, parent, sslContexts, config, keystoreDigests);
        final EndpointKey hostPort = listeningChannel.getHostPort();
        LOG.info("Starting listener at {}:{} ssl:{}", hostPort.host(), hostPort.port(), config.ssl());

        // Listener setup
        HttpServer httpServer = HttpServer.create()
                .host(hostPort.host())
                .port(hostPort.port())
                .protocol(config.protocols().toArray(HttpProtocol[]::new));
        if (config.ssl()) {
            httpServer = httpServer.secure(sslContextSpec -> {
                final SslContext defaultSslContext = listeningChannel.getDefaultSslContext();
                final SslProvider.Builder builder = sslContextSpec.sslContext(defaultSslContext);
                if (listeningChannel.isOcspEnabled()) {
                    builder.handlerConfigurator(new OcspSslHandler(defaultSslContext, parent.getOcspStaplingManager()));
                }
                listeningChannel.apply(builder);
            });
        }
        httpServer = httpServer
                // reactor-netty's server metrics handler resolves the request path via resolvePath() -> ops.fullPath(),
                // and ResponseTimeHandlerContext later calls path.substring(1); an empty fullPath() (e.g. an
                // undecodable request) throws on the event loop. Map a null/empty path to "/" to prevent that crash.
                // reactor-netty 1.2.6: https://github.com/reactor/reactor-netty/blob/b6e72c423245595c39ef00faa818e0109c96b57b/reactor-netty-http/src/main/java/reactor/netty/http/server/MicrometerHttpServerMetricsHandler.java#L199
                .metrics(true, uri -> uri == null || uri.isEmpty() ? "/" : uri)
                .forwarded(ForwardedStrategy.of(config.forwardedStrategy(), config.trustedIps()))
                .option(ChannelOption.SO_BACKLOG, config.soBacklog())
                .childOption(ChannelOption.SO_KEEPALIVE, config.keepAlive())
                .runOn(parent.getEventLoopGroup())
                .childOption(Epoll.isAvailable()
                        ? EpollChannelOption.TCP_KEEPIDLE
                        : NioChannelOption.of(ExtendedSocketOptions.TCP_KEEPIDLE), config.keepAliveIdle())
                .childOption(Epoll.isAvailable()
                        ? EpollChannelOption.TCP_KEEPINTVL
                        : NioChannelOption.of(ExtendedSocketOptions.TCP_KEEPINTERVAL), config.keepAliveInterval())
                .childOption(Epoll.isAvailable()
                        ? EpollChannelOption.TCP_KEEPCNT
                        : NioChannelOption.of(ExtendedSocketOptions.TCP_KEEPCOUNT), config.keepAliveCount())
                .maxKeepAliveRequests(config.maxKeepAliveRequests())
                .doOnChannelInit((observer, channel, remoteAddress) -> {
                    final ChannelHandler idle = new IdleStateHandler(0, 0, currentConfiguration.getClientsIdleTimeoutSeconds());
                    channel.pipeline().addFirst("idleStateHandler", idle);
                })
                .doOnConnection(conn -> {
                    CURRENT_CONNECTED_CLIENTS_GAUGE.inc();
                    conn.channel().closeFuture().addListener(e -> CURRENT_CONNECTED_CLIENTS_GAUGE.dec());
                    listeningChannel.trackConnection(conn.channel());
                })
                .childObserve((connection, state) -> {
                    if (state == CONNECTED) {
                        UriCleanerHandler.INSTANCE.addToPipeline(connection.channel());
                    }
                })
                .httpRequestDecoder(option -> option.maxHeaderSize(currentConfiguration.getMaxHeaderSize()))
                .handle((request, response) -> { // Custom request-response handling
                    if (LOG.isDebugEnabled()) {
                        LOG.debug(
                                "Receive request {} From {} Timestamp {}",
                                request.uri(),
                                request.remoteAddress(),
                                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss.SSS"))
                        );
                    }

                    final ListeningChannel channel = listeningChannels.get(hostPort);
                    if (channel != null) {
                        channel.incRequests();
                    }
                    final ProxyRequest proxyRequest = new ProxyRequest(request, response, hostPort);
                    return parent.getProxyRequestsManager().processRequest(proxyRequest);
                });

        // response compression
        if (currentConfiguration.getResponseCompressionThreshold() >= 0) {
            LOG.debug(
                    "Response compression enabled with min size = {} bytes for listener {}", currentConfiguration.getResponseCompressionThreshold(), hostPort);
            httpServer = httpServer.compress(currentConfiguration.getResponseCompressionThreshold());
        } else {
            LOG.debug("Response compression disabled for listener {}", hostPort);
        }

        // Initialization of event loop groups, native transport libraries and the native libraries for the security
        httpServer.warmup().block();

        // the SSL contexts take long to build: the listener this one replaces closes its port only now that they are ready
        try {
            stopListener(hostPort);
        } catch (final RuntimeException ex) {
            // the old listener is closing anyway, and the new one is ready: leaving the port closed helps nobody
            LOG.warn("Listener {} did not stop cleanly, starting the new one anyway", hostPort, ex);
        }

        // Listener startup
        // with the NIO transport the JDK frees the old port only after closeFuture completes, on the selector thread
        DisposableServer channel;
        // the retry time starts at the first failure: the first attempt alone can take longer, when the event loops are busy
        for (long deadline = 0; ; ) {
            try {
                channel = httpServer.bindNow(); // blocking
                break;
            } catch (ChannelBindException e) {
                if (deadline == 0) {
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                }
                if (System.nanoTime() >= deadline) {
                    throw e;
                }
                Thread.sleep(10);
            }
        }
        listeningChannel.setChannel(channel);
        listeningChannels.put(hostPort, listeningChannel);
        LOG.info("started listener at {}: {}", hostPort, channel);
    }

    public synchronized void stop() {
        // a reload that comes later must not bind the ports again
        started = false;
        for (var key : listeningChannels.keySet()) {
            try {
                stopListener(key);
            } catch (InterruptedException ex) {
                LOG.error("Interrupted while stopping a listener", ex);
                Thread.currentThread().interrupt();
            } catch (RuntimeException ex) {
                LOG.error("Failed to stop listener {}", key, ex);
            }
        }
    }

    /**
     * Re-apply the current configuration; it should be invoked after editing it.
     *
     * @throws InterruptedException if it is interrupted while starting or stopping a listener
     */
    public synchronized void reloadCurrentConfiguration() throws InterruptedException, ConfigurationNotValidException {
        reloadConfiguration(this.currentConfiguration);
    }

}
