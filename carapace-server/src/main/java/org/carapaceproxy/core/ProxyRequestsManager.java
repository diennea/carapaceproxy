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

import static org.carapaceproxy.server.mapper.MapResult.REDIRECT_PROTO_HTTP;
import static org.carapaceproxy.server.mapper.MapResult.REDIRECT_PROTO_HTTPS;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelOption;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.socket.nio.NioChannelOption;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.ReadTimeoutException;
import io.prometheus.client.Counter;
import io.prometheus.client.Gauge;
import java.io.IOException;
import java.net.ConnectException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import jdk.net.ExtendedSocketOptions;
import org.apache.http.HttpStatus;
import org.carapaceproxy.EndpointStats;
import org.carapaceproxy.SimpleHTTPResponse;
import org.carapaceproxy.server.backends.BackendHealthStatus;
import org.carapaceproxy.server.cache.ContentsCache;
import org.carapaceproxy.server.config.BackendConfiguration;
import org.carapaceproxy.server.config.ConfigurationNotValidException;
import org.carapaceproxy.server.config.ConnectionPoolConfiguration;
import org.carapaceproxy.server.config.NetworkListenerConfiguration;
import org.carapaceproxy.server.filters.ServerHeaderRequestFilter;
import org.carapaceproxy.server.mapper.CustomHeader;
import org.carapaceproxy.server.mapper.MapResult;
import org.carapaceproxy.utils.HttpUtils;
import org.carapaceproxy.utils.PrometheusUtils;
import org.carapaceproxy.utils.StringUtils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.ByteBufFlux;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientResponse;
import reactor.netty.resources.ConnectionProvider;

/**
 * Manager forwarding {@link ProxyRequest} from clients to proper endpoints.
 *
 * @author paolo.venturi
 */
public class ProxyRequestsManager implements AutoCloseable {

    public static final Gauge PENDING_REQUESTS_GAUGE = PrometheusUtils.createGauge(
            "backends", "pending_requests", "pending requests"
    ).register();

    public static final Counter STUCK_REQUESTS_COUNTER = PrometheusUtils.createCounter(
            "backends", "stuck_requests_total", "stuck requests, this requests will be killed"
    ).register();

    private static final Logger LOGGER = LoggerFactory.getLogger(ProxyRequestsManager.class);
    private static final String DEFAULT_KEY = "*";
    private static final String ALLOWED_METHODS = "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS, TRACE";
    private static final List<HttpProtocol> TLS_PROTOCOLS = List.of(HttpProtocol.H2, HttpProtocol.HTTP11);
    private static final List<HttpProtocol> HTTP11_PROTOCOLS = List.of(HttpProtocol.HTTP11);
    private static final List<HttpProtocol> H2C_PROTOCOLS = List.of(HttpProtocol.H2C, HttpProtocol.HTTP11);
    // constants: the options are part of the pool key, and a new NioChannelOption never equals the previous one
    private static final ChannelOption<Integer> TCP_KEEPIDLE = Epoll.isAvailable()
            ? EpollChannelOption.TCP_KEEPIDLE
            : NioChannelOption.of(ExtendedSocketOptions.TCP_KEEPIDLE);
    private static final ChannelOption<Integer> TCP_KEEPINTVL = Epoll.isAvailable()
            ? EpollChannelOption.TCP_KEEPINTVL
            : NioChannelOption.of(ExtendedSocketOptions.TCP_KEEPINTERVAL);
    private static final ChannelOption<Integer> TCP_KEEPCNT = Epoll.isAvailable()
            ? EpollChannelOption.TCP_KEEPCNT
            : NioChannelOption.of(ExtendedSocketOptions.TCP_KEEPCOUNT);
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss.SSS");

    private final HttpProxyServer parent;
    private final Map<EndpointKey, EndpointStats> endpointsStats = new ConcurrentHashMap<>();
    private final ConnectionsManager connectionsManager = new ConnectionsManager();

    private volatile Map<String, SslContext> clientSslContexts = new ConcurrentHashMap<>();
    /**
     * Backend clients, reused across requests; a client per request would build a new HTTP/2 pool each time.
     * Replaced as a whole on reload, as its keys refer to the connection providers of one configuration.
     */
    private volatile Map<ForwarderKey, HttpClient> forwarders = new ConcurrentHashMap<>();

    /**
     * Everything a backend client is built from.
     *
     * @param endpoint       the backend endpoint
     * @param provider       the connection provider, of the pool chosen for the request
     * @param protocols      the protocols to offer the backend
     * @param sslContext     the client SSL context, or null for a plaintext backend
     * @param compress       whether request compression is enabled
     * @param maxHeaderSize  the max size of the response headers
     */
    private record ForwarderKey(
            EndpointKey endpoint,
            ConnectionProvider provider,
            List<HttpProtocol> protocols,
            SslContext sslContext,
            boolean compress,
            int maxHeaderSize
    ) {
    }

    public ProxyRequestsManager(HttpProxyServer parent) {
        this.parent = parent;
    }

    private static Publisher<Void> writeSimpleResponse(ProxyRequest request, FullHttpResponse response, List<CustomHeader> customHeaders) {
        if (request.isKeepAlive()) {
            if (response.content() != null) {
                response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
            }
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        request.setResponseStatus(response.status());
        request.setResponseHeaders(response.headers().copy());
        addCustomResponseHeaders(request.getResponseHeaders(), customHeaders);
        return request.sendResponseData(Mono.just(response.content()).doFinally(f -> request.setLastActivity(System.currentTimeMillis())));
    }

    private static void applyCustomResponseHeaders(final ProxyRequest request) {
        final MapResult action = Objects.requireNonNull(request.getAction());
        addCustomResponseHeaders(request.getResponseHeaders(), action.getCustomHeaders());
    }

    private static void addCustomResponseHeaders(final HttpHeaders responseHeaders, final List<CustomHeader> customHeaders) {
        if (customHeaders == null || customHeaders.isEmpty()) {
            return;
        }
        customHeaders.forEach(customHeader -> {
            if (CustomHeader.HeaderMode.SET.equals(customHeader.getMode())
                    || CustomHeader.HeaderMode.REMOVE.equals(customHeader.getMode())) {
                responseHeaders.remove(customHeader.getName());
            }
            if (CustomHeader.HeaderMode.SET.equals(customHeader.getMode())
                    || CustomHeader.HeaderMode.ADD.equals(customHeader.getMode())) {
                responseHeaders.add(customHeader.getName(), customHeader.getValue());
            }
        });
    }

    private static FullHttpResponse localResponse(final ProxyRequest request) {
        if (HttpMethod.CONNECT.equals(request.getMethod())) {
            LOGGER.debug("CONNECT is not implemented: {} from {}", request.getRequest().uri(), request.getRemoteAddress());
            return new DefaultFullHttpResponse(request.getHttpProtocol(), HttpResponseStatus.NOT_IMPLEMENTED);
        }
        if (HttpMethod.OPTIONS.equals(request.getMethod()) && "*".equals(request.getRequest().uri())) {
            final FullHttpResponse response = new DefaultFullHttpResponse(request.getHttpProtocol(), HttpResponseStatus.OK);
            response.headers().set(HttpHeaderNames.ALLOW, ALLOWED_METHODS);
            return response;
        }
        return null;
    }

    private static boolean rejectAsUnsupportedTarget(final ProxyRequest request) {
        if (!request.hasSupportedTargetForm()) {
            LOGGER.info("Refused request target, not in a form supported over {}: {} {} from {}", request.getHttpProtocol(),
                    request.getMethod(), loggableTarget(request), request.getRemoteAddress());
            return true;
        }
        if (hasInvalidEscapeOrControlCharacterInPath(request.getRequest().uri())) {
            LOGGER.info("Refused request target, with an invalid percent-encoding or a control character in the path: {} {} from {}",
                    request.getMethod(), loggableTarget(request), request.getRemoteAddress());
            return true;
        }
        return false;
    }

    private static boolean hasInvalidEscapeOrControlCharacterInPath(final String target) {
        // the query is left to the backend
        final int queryStart = target.indexOf('?');
        final int pathEnd = queryStart < 0 ? target.length() : queryStart;
        for (int i = 0; i < pathEnd; i++) {
            final char c = target.charAt(i);
            if (c < ' ' || c == 0x7F) {
                return true;
            }
            if (c == '%' && (i + 2 >= pathEnd || !isHexDigit(target.charAt(i + 1)) || !isHexDigit(target.charAt(i + 2)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isHexDigit(final char c) {
        // ASCII only, unlike Character.digit
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f');
    }

    private static String loggableTarget(final ProxyRequest request) {
        // the query stays out of the log, as it may carry secrets such as tokens,
        // and control characters are escaped, so that they cannot garble or forge log lines
        final String target = request.getRequest().uri();
        final int queryStart = target.indexOf('?');
        final String shown = queryStart < 0 ? target : target.substring(0, queryStart) + "?...";
        final StringBuilder escaped = new StringBuilder(shown.length());
        for (int i = 0; i < shown.length(); i++) {
            final char c = shown.charAt(i);
            if (c < ' ' || c == 0x7F) {
                escaped.append(String.format("\\x%02X", (int) c));
            } else {
                escaped.append(c);
            }
        }
        return escaped.toString();
    }

    private static boolean rejectAsSmuggling(ProxyRequest request) {
        if (request.getHttpProtocol().majorVersion() >= 2) {
            return false; // HTTP/2 framing is not vulnerable
        }
        final HttpHeaders headers = request.getRequestHeaders();
        if (headers.get(HttpHeaderNames.CONTENT_LENGTH) != null && headers.get(HttpHeaderNames.TRANSFER_ENCODING) != null) {
            LOGGER.warn("Potential CL.TE request smuggling attack: both Content-Length and Transfer-Encoding present. Request: {}", request.getUri());
            return true;
        }
        return false;
    }

    private static void cleanRequestFromCacheValidators(ProxyRequest request) {
        HttpHeaders headers = request.getRequestHeaders();
        headers.remove(HttpHeaderNames.IF_MATCH);
        headers.remove(HttpHeaderNames.IF_MODIFIED_SINCE);
        headers.remove(HttpHeaderNames.IF_NONE_MATCH);
        headers.remove(HttpHeaderNames.IF_RANGE);
        headers.remove(HttpHeaderNames.IF_UNMODIFIED_SINCE);
        headers.remove(HttpHeaderNames.ETAG);
        // Connection is a hop-by-hop header and must not influence cache validation (RFC 7234 §4.3.4).
        // Only Connection is removed here (on the live headers object); full hop-by-hop stripping is
        // performed later in forward() on a copy of the headers, so that getClientProtocols() can still
        // read Transfer-Encoding via mayHaveBody() before the copy is made.
        headers.remove(HttpHeaderNames.CONNECTION);
    }

    public EndpointStats getEndpointStats(final EndpointKey key) {
        return endpointsStats.get(key);
    }

    public void reloadConfiguration(RuntimeServerConfiguration newConfiguration, Collection<BackendConfiguration> newEndpoints) throws ConfigurationNotValidException {
        final Map<String, SslContext> newContexts = new ConcurrentHashMap<>();
        try {
            for (final BackendConfiguration backend : newEndpoints) {
                final String path = backend.caCertificatePath();
                if (!StringUtils.isBlank(path)) {
                    if (newContexts.containsKey(path)) {
                        LOGGER.debug("SSL context for backend {} was already prepared from {}", backend.id(), path);
                        continue;
                    }
                    final SslContext cached = clientSslContexts.get(path);
                    if (cached != null) {
                        newContexts.put(path, cached);
                        LOGGER.debug("SSL context for backend {} was already loaded from {}", backend.id(), path);
                    } else {
                        final SslContext sslContext = parent.getTrustStoreManager()
                                .buildClientSslContextForCaFile(path, backend.caCertificatePassword());
                        newContexts.put(path, sslContext);
                        LOGGER.debug("Cached SSL context for backend {} from {}", backend.id(), path);
                    }
                }
            }
            final SslContext defaultCtx = parent.getTrustStoreManager().buildDefaultClientSslContext();
            newContexts.put(DEFAULT_KEY, defaultCtx);
        } catch (IOException | GeneralSecurityException exception) {
            throw new ConfigurationNotValidException(exception);
        }
        this.clientSslContexts = newContexts;
        connectionsManager.reloadConfiguration(newConfiguration, newEndpoints);
        this.forwarders = new ConcurrentHashMap<>();
    }

    @Override
    public void close() {
        clientSslContexts.clear();
        connectionsManager.close();
    }

    /**
     * Process a request received by the HttpServer of a {@link NetworkListenerConfiguration}.
     *
     * @param request the request of a to-be-proxied resource
     * @return a publisher that models the non-blocking request handling result
     */
    public Publisher<Void> processRequest(ProxyRequest request) {
        request.setStartTs(System.currentTimeMillis());
        request.setLastActivity(request.getStartTs());
        request.getRequestHeaders().set(HttpHeaderNames.SERVER, ServerHeaderRequestFilter.DEFAULT_SERVER);

        // CONNECT and a server-wide OPTIONS are answered here, without request filters, mapper or backend.
        final FullHttpResponse local = localResponse(request);
        final MapResult action;
        if (local != null) {
            action = MapResult.builder().action(MapResult.Action.STATIC).errorCode(local.status().code()).build();
        } else if (rejectAsUnsupportedTarget(request) || rejectAsSmuggling(request)) {
            // the raw target and the raw inbound headers are checked before any request filter or the mapper,
            // so a filter that mutates them cannot get around the checks
            action = MapResult.badRequest();
        } else {
            parent.getFilters().forEach(filter -> filter.apply(request));
            action = parent.getMapper().map(request);
        }
        request.setAction(action);

        if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("{} Mapped {} to {}, userid {}", this, request.getUri(), action, request.getUserId());
        }

        final Publisher<Void> result = local != null ? writeSimpleResponse(request, local, List.of()) : switch (action.getAction()) {
            case NOTFOUND -> serveNotFoundMessage(request);
            case INTERNAL_ERROR -> serveInternalErrorMessage(request);
            case SERVICE_UNAVAILABLE -> serveServiceUnavailable(request);
            case MAINTENANCE_MODE -> serveMaintenanceMessage(request);
            case BAD_REQUEST -> serveBadRequestMessage(request);
            case STATIC, ACME_CHALLENGE -> serveStaticMessage(request);
            case REDIRECT -> serveRedirect(request);
            case PROXY -> forward(request, false, action.getHealthStatus());
            case CACHE -> serveFromCache(request, action.getHealthStatus()); // cached content
            default -> throw new IllegalStateException("Action " + action.getAction() + " not supported");
        };
        // Log on terminal signal so response status, backend timing, and cache info are populated.
        return Mono.from(result).doFinally(sig -> parent.getRequestsLogger().logRequest(request));
    }

    private Publisher<Void> serveNotFoundMessage(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }

        final MapResult action = Objects.requireNonNull(request.getAction());
        SimpleHTTPResponse res = parent.getMapper().mapPageNotFound(action.getRouteId());
        int code = res.errorCode();
        String resource = res.resource();
        List<CustomHeader> customHeaders = res.customHeaders();
        if (resource == null) {
            resource = StaticContentsManager.DEFAULT_NOT_FOUND;
        }
        if (code <= 0) {
            code = HttpStatus.SC_NOT_FOUND;
        }
        FullHttpResponse response = parent
                .getStaticContentsManager()
                .buildResponse(code, resource, request.getHttpProtocol());
        return writeSimpleResponse(request, response, customHeaders);
    }

    private Publisher<Void> serveInternalErrorMessage(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }

        final MapResult action = Objects.requireNonNull(request.getAction());
        SimpleHTTPResponse res = parent.getMapper().mapInternalError(action.getRouteId());
        int code = res.errorCode();
        String resource = res.resource();
        List<CustomHeader> customHeaders = res.customHeaders();
        if (resource == null) {
            resource = StaticContentsManager.DEFAULT_INTERNAL_SERVER_ERROR;
        }
        if (code <= 0) {
            code = HttpStatus.SC_INTERNAL_SERVER_ERROR;
        }
        FullHttpResponse response = parent
                .getStaticContentsManager()
                .buildResponse(code, resource, request.getHttpProtocol());
        return writeSimpleResponse(request, response, customHeaders);
    }

    private Publisher<Void> serveMaintenanceMessage(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }

        final MapResult action = Objects.requireNonNull(request.getAction());
        SimpleHTTPResponse res = parent.getMapper().mapMaintenanceMode(action.getRouteId());
        int code = res.errorCode();
        String resource = res.resource();
        List<CustomHeader> customHeaders = res.customHeaders();
        if (resource == null) {
            resource = StaticContentsManager.DEFAULT_MAINTENANCE_MODE_ERROR;
        }
        if (code <= 0) {
            code = HttpStatus.SC_INTERNAL_SERVER_ERROR;
        }
        FullHttpResponse response = parent
                .getStaticContentsManager()
                .buildResponse(code, resource, request.getHttpProtocol());
        return writeSimpleResponse(request, response, customHeaders);
    }

    private Publisher<Void> serveBadRequestMessage(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }

        SimpleHTTPResponse res = parent.getMapper().mapBadRequest();
        int code = res.errorCode();
        String resource = res.resource();
        List<CustomHeader> customHeaders = res.customHeaders();
        if (resource == null) {
            resource = StaticContentsManager.DEFAULT_BAD_REQUEST;
        }
        if (code <= 0) {
            code = HttpStatus.SC_BAD_REQUEST;
        }
        FullHttpResponse response = parent
                .getStaticContentsManager()
                .buildResponse(code, resource, request.getHttpProtocol());
        return writeSimpleResponse(request, response, customHeaders);
    }

    private Publisher<Void> serveStaticMessage(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }
        final MapResult action = Objects.requireNonNull(request.getAction());
        FullHttpResponse response = parent
                .getStaticContentsManager()
                .buildResponse(action.getErrorCode(), action.getResource(), request.getHttpProtocol());
        return writeSimpleResponse(request, response, action.getCustomHeaders());
    }

    private Publisher<Void> serveRedirect(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }

        MapResult action = Objects.requireNonNull(request.getAction());
        DefaultFullHttpResponse response = new DefaultFullHttpResponse(
                request.getHttpProtocol(),
                // redirect: 3XX
                HttpResponseStatus.valueOf(action.getErrorCode() < 0 ? HttpStatus.SC_MOVED_TEMPORARILY : action.getErrorCode())
        );
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");

        String location = action.getRedirectLocation();
        final String hostname = request.getRequestHostname();
        String host = null;
        String port = null;
        if (hostname != null) {
            host = hostname.split(":")[0];
            port = hostname.contains(":") ? hostname.replaceFirst(".*:", ":") : "";
        }
        String path = request.getUri();
        if (location == null || location.isEmpty()) {
            if (!StringUtils.isBlank(action.getHost())) {
                host = action.getHost();
            }
            if (action.getPort() > 0) {
                port = ":" + action.getPort();
            } else if (REDIRECT_PROTO_HTTPS.equals(action.getRedirectProto())) {
                port = ""; // default https port
            }
            if (!StringUtils.isBlank(action.getRedirectPath())) {
                path = action.getRedirectPath();
            }
            location = Objects.requireNonNull(host) + Objects.requireNonNull(port) + path; // - custom redirection
        } else if (location.startsWith("/")) {
            location = host + port + location; // - relative redirection
        } // else: implicit absolute redirection

        // - redirect to https
        location = (REDIRECT_PROTO_HTTPS.equals(action.getRedirectProto()) ? REDIRECT_PROTO_HTTPS : REDIRECT_PROTO_HTTP)
                + "://" + location.replaceFirst("http.?://", "");
        response.headers().set(HttpHeaderNames.LOCATION, location);

        return writeSimpleResponse(request, response, request.getAction().getCustomHeaders());
    }

    /**
     * Forward a requested received by the {@link Listeners} to the corresponding backend endpoint.
     *
     * @param request      the unpacked incoming request to forward to the corresponding backend endpoint
     * @param cache        whether the request is cacheable or not
     * @param healthStatus the health status of the chosen backend; it should be notified when connection starts and ends
     * @return a {@link Flux} forwarding the returned {@link Publisher} sequence
     */
    public Publisher<Void> forward(final ProxyRequest request, final boolean cache, final BackendHealthStatus healthStatus) {
        Objects.requireNonNull(request.getAction());
        final EndpointKey key = EndpointKey.make(request.getAction().getHost(), request.getAction().getPort());
        final EndpointStats endpointStats = endpointsStats.computeIfAbsent(key, EndpointStats::new);

        final String hostName = request.getRequestHostname();
        final ConnectionPoolConfiguration connectionConfig = connectionsManager.findConnectionPool(hostName);
        final String connectionId = connectionConfig.getId();
        final ConnectionProvider connectionProvider = connectionsManager.getConnectionProvider(connectionConfig);
        LOGGER.debug("Using connection {} for domain {}", connectionId, hostName);
        if (LOGGER.isDebugEnabled()) {
            final Map<String, HttpProxyServer.ConnectionPoolStats> stats = parent.getConnectionPoolsStats().get(key);
            if (stats != null) {
                LOGGER.debug("Connection {} stats: {}", connectionId, stats.get(connectionId));
            }
            LOGGER.debug("Max connections for {}: {}", connectionId, connectionProvider.maxConnectionsPerHost());
        }
        final BackendConfiguration backend = parent.getBackendConfiguration(key);
        final RuntimeServerConfiguration configuration = parent.getCurrentConfiguration();
        final ForwarderKey forwarderKey = new ForwarderKey(
                key,
                connectionProvider,
                getClientProtocols(backend.ssl(), request),
                backend.ssl() ? getClientSslContext(backend) : null,
                configuration.isRequestCompressionEnabled(),
                configuration.getMaxHeaderSize()
        );
        // the cached client must not capture the request: only what the key determines
        final HttpClient forwarder = forwarders.computeIfAbsent(forwarderKey, k -> getClient(k)
                .followRedirect(false) // the client is the one that should follow the redirect, not the proxy
                .runOn(parent.getEventLoopGroup())
                .compress(k.compress())
                .responseTimeout(Duration.ofMillis(connectionConfig.getStuckRequestTimeout()))
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectionConfig.getConnectTimeout())
                // Enables TCP keepalive: TCP starts sending keepalive probes when a connection is idle for some time.
                .option(ChannelOption.SO_KEEPALIVE, connectionConfig.isKeepAlive())
                .option(TCP_KEEPIDLE, connectionConfig.getKeepaliveIdle())
                .option(TCP_KEEPINTVL, connectionConfig.getKeepaliveInterval())
                .option(TCP_KEEPCNT, connectionConfig.getKeepaliveCount())
                .httpResponseDecoder(option -> option.maxHeaderSize(k.maxHeaderSize()))
                .doOnRequest((req, conn) -> {
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug(
                                "Start sending request for  Using client id {}_{} Uri {} Timestamp {} Backend {}:{}",
                                key,
                                connectionId,
                                req.resourceUrl(),
                                DATE_TIME_FORMATTER.format(LocalDateTime.now()),
                                key.host(),
                                key.port()
                        );
                    }
                    endpointStats.getTotalRequests().incrementAndGet();
                    endpointStats.getLastActivity().set(System.currentTimeMillis());
                }).doAfterRequest((req, conn) -> {
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug(
                                "Finished sending request for  Using client id {}_{} Uri {} Timestamp {} Backend {}:{}",
                                key,
                                connectionId,
                                req.resourceUrl(),
                                DATE_TIME_FORMATTER.format(LocalDateTime.now()),
                                key.host(),
                                key.port()
                        );
                    }
                }).doAfterResponseSuccess((resp, conn) -> {
                    endpointStats.getLastActivity().set(System.currentTimeMillis());
                }));

        AtomicBoolean cacheable = new AtomicBoolean(cache);
        final ContentsCache.ContentReceiver cacheReceiver = cacheable.get() ? parent.getCache().createCacheReceiver(request) : null;
        if (cacheReceiver != null) { // cacheable
            // https://tools.ietf.org/html/rfc7234#section-4.3.4
            cleanRequestFromCacheValidators(request);
        } else {
            cacheable.set(false);
        }

        PENDING_REQUESTS_GAUGE.inc();
        healthStatus.incrementConnections();
        return forwarder.request(request.getMethod())
                .uri(request.getUri())
                .send((req, out) -> {
                    final HttpHeaders copy = request.getRequestHeaders().copy();
                    // Strip hop-by-hop headers before forwarding to the backend (RFC 2616 §13.5.1, RFC 7230 §6.1).
                    // This also ensures compliance with HTTP/2 which prohibits connection-specific headers (RFC 9113 §8.2.2).
                    HttpUtils.stripHopByHopHeaders(copy);
                    // HTTP2-Settings is connection-specific and must not be forwarded (RFC 7540 §3.2)
                    copy.remove(Http2CodecUtil.HTTP_UPGRADE_SETTINGS_HEADER);
                    req.headers(copy);
                    // netty overrides the value, we need to force it
                    req.header(HttpHeaderNames.HOST, request.getRequestHostname());
                    return out.send(request.getRequestData()); // client request body
                })
                .response((resp, flux) -> { // endpoint response
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug(
                                "Receive response from backend for {} Using client id {}_{} uri{} timestamp {} Backend: {}",
                                request.getRemoteAddress(),
                                key,
                                connectionId,
                                request.getUri(),
                                DATE_TIME_FORMATTER.format(LocalDateTime.now()),
                                request.getAction().getHost()
                        );
                    }

                    request.setResponseStatus(resp.status());
                    final HttpHeaders responseHeaders = resp.responseHeaders().copy();
                    HttpUtils.stripHopByHopHeaders(responseHeaders);
                    request.setResponseHeaders(responseHeaders);
                    if (cacheable.get() && parent.getCache().isCacheable(resp) && Objects.requireNonNull(cacheReceiver).receivedFromRemote(resp)) {
                        addCachedResponseHeaders(request);
                    } else {
                        cacheable.set(false);
                    }
                    applyCustomResponseHeaders(request);

                    if (aggregateChunksForLegacyHttp(request)) {
                        return request.sendResponseData(flux.aggregate().retain().map(ByteBuf::asByteBuf)
                                .doOnNext(data -> {
                                    request.setLastActivity(System.currentTimeMillis());
                                    endpointStats.getLastActivity().set(System.currentTimeMillis());
                                    if (cacheable.get()) {
                                        Objects.requireNonNull(cacheReceiver).receivedFromRemote(data, parent.getCachePoolAllocator());
                                    }
                                }).doOnSuccess(data -> {
                                    if (cacheable.get()) {
                                        parent.getCache().cacheContent(cacheReceiver);
                                    }
                                }));
                    }

                    return request.sendResponseData(flux.retain().doOnNext(data -> { // response data
                        request.setLastActivity(System.currentTimeMillis());
                        endpointStats.getLastActivity().set(System.currentTimeMillis());
                        if (cacheable.get()) {
                            Objects.requireNonNull(cacheReceiver).receivedFromRemote(data, parent.getCachePoolAllocator());
                        }
                    }).doOnComplete(() -> {
                        if (LOGGER.isDebugEnabled()) {
                            LOGGER.debug(
                                    "Send all response to client {} Using client id {}_{} for uri {} timestamp {} Backend: {}",
                                    request.getRemoteAddress(),
                                    key,
                                    connectionId,
                                    request.getUri(),
                                    DATE_TIME_FORMATTER.format(LocalDateTime.now()),
                                    request.getAction().getHost()
                            );
                        }
                        if (cacheable.get()) {
                            parent.getCache().cacheContent(cacheReceiver);
                        }
                    }));
                }).onErrorResume(err -> { // custom endpoint request/response error handling
                    final EndpointKey endpoint = EndpointKey.make(request.getAction().getHost(), request.getAction().getPort());
                    if (err instanceof ReadTimeoutException) {
                        STUCK_REQUESTS_COUNTER.inc();
                        LOGGER.error("Read timeout error occurred for endpoint {}; request: {}", endpoint, request);
                        if (parent.getCurrentConfiguration().isBackendsUnreachableOnStuckRequests()) {
                            parent.getBackendHealthManager().reportBackendUnreachable(
                                    endpoint, System.currentTimeMillis(), "Error: " + err
                            );
                        }
                        return serveInternalErrorMessage(request);
                    }

                    LOGGER.error("Error proxying request for endpoint {}; request: {}", endpoint, request, err);
                    if (err instanceof ConnectException) {
                        parent.getBackendHealthManager().reportBackendUnreachable(
                                endpoint, System.currentTimeMillis(), "Error: " + err
                        );
                    }
                    return serveServiceUnavailable(request);
                })
                // decrement once per request: success and error callbacks can both fire (headers ok, body fails)
                .doFinally(signal -> {
                    PENDING_REQUESTS_GAUGE.dec();
                    healthStatus.decrementConnections();
                });
    }

    /**
     * Creates an HTTP client for connecting to a backend endpoint.
     * <p>
     * This method ensures that the same HTTP protocol version is used for both client-to-proxy
     * and proxy-to-backend communications, while ensuring compatibility with the SSL settings.
     * For example, HTTP/2 over TLS (H2) is used for HTTPS connections, while HTTP/2 cleartext (H2C)
     * is used for HTTP connections.
     *
     * @param key what the client is built from
     * @return a configured HttpClient
     */
    private static HttpClient getClient(final ForwarderKey key) {
        final HttpClient httpClient = HttpClient.create(key.provider())
                .host(key.endpoint().host())
                .port(key.endpoint().port())
                .protocol(key.protocols().toArray(HttpProtocol[]::new));
        if (key.sslContext() != null) {
            return httpClient.secure(spec -> spec.sslContext(key.sslContext()));
        }
        return httpClient;
    }

    /**
     * Choose the client SSL context for a secure backend.
     *
     * @param backend the backend
     * @return the context built from the backend CA certificate, or the default one
     */
    private SslContext getClientSslContext(final BackendConfiguration backend) {
        final String caCertificatePath = backend.caCertificatePath();
        return clientSslContexts.getOrDefault(
                StringUtils.isBlank(caCertificatePath) ? DEFAULT_KEY : caCertificatePath, clientSslContexts.get(DEFAULT_KEY));
    }

    /**
     * Choose the protocols to offer a backend.
     *
     * @param secure  whether the backend uses TLS
     * @param request the request to forward
     * @return the protocols, as shared constants usable in a cache key
     */
    private static List<HttpProtocol> getClientProtocols(final boolean secure, final ProxyRequest request) {
        if (secure) {
            // ALPN handles negotiation safely
            return TLS_PROTOCOLS;
        }
        if (HttpUtils.mayHaveBody(request.getRequestHeaders())) {
            // H2C uses "Upgrade" header; RFC 7540 forbids "Upgrade: h2c" if the request has a body.
            return HTTP11_PROTOCOLS;
        }
        return H2C_PROTOCOLS;
    }

    private boolean aggregateChunksForLegacyHttp(ProxyRequest request) {
        return parent.getCurrentConfiguration().isHttp10BackwardCompatibilityEnabled()
                && request.getRequest().version() == HttpVersion.HTTP_1_0;
    }

    private Publisher<Void> serveServiceUnavailable(ProxyRequest request) {
        if (request.getResponse().hasSentHeaders()) {
            return Mono.empty();
        }

        final MapResult action = Objects.requireNonNull(request.getAction());
        SimpleHTTPResponse res = parent.getMapper().mapServiceUnavailableError(action.getRouteId());
        int code = res.errorCode();
        String resource = res.resource();
        List<CustomHeader> customHeaders = res.customHeaders();
        if (resource == null) {
            resource = StaticContentsManager.DEFAULT_SERVICE_UNAVAILABLE_ERROR;
        }
        if (code <= 0) {
            code = HttpStatus.SC_SERVICE_UNAVAILABLE;
        }
        FullHttpResponse response = parent
                .getStaticContentsManager()
                .buildResponse(code, resource, request.getHttpProtocol());
        return writeSimpleResponse(request, response, customHeaders);
    }

    private void addCachedResponseHeaders(ProxyRequest request) {
        HttpHeaders headers = request.getResponseHeaders();
        if (!headers.contains(HttpHeaderNames.EXPIRES)) {
            headers.add(HttpHeaderNames.EXPIRES, HttpUtils.formatDateHeader(new Date(parent.getCache().computeDefaultExpireDate())));
        }
    }

    private Publisher<Void> serveFromCache(ProxyRequest request, final BackendHealthStatus healthStatus) {
        ContentsCache.ContentSender cacheSender = parent.getCache().getCacheSender(request);
        if (cacheSender == null) {
            // content non cached, forwarding and caching...
            return forward(request, true, healthStatus);
        }
        request.setServedFromCache(true);

        ContentsCache.CachedContent content = cacheSender.getCached();
        HttpClientResponse response = content.getResponse();

        // content modified
        if (content.modifiedSince(request)) {
            request.setResponseStatus(response.status());
            HttpHeaders headers = response.responseHeaders().copy();
            headers.remove(HttpHeaderNames.EXPIRES);
            headers.remove(HttpHeaderNames.ACCEPT_RANGES);
            headers.remove(HttpHeaderNames.ETAG);
            headers.add("X-Cached", "yes; ts=" + content.getCreationTs());
            headers.add(HttpHeaderNames.EXPIRES, HttpUtils.formatDateHeader(new Date(content.getExpiresTs())));
            request.setResponseHeaders(headers);
            applyCustomResponseHeaders(request);
            // If the request is http 1.0, we make sure to send without chunked
            if (aggregateChunksForLegacyHttp(request)) {
                return request.sendResponseData(Mono.from(ByteBufFlux.fromIterable(content.getChunks())));
            }
            // body
            return request.sendResponseData(Flux.fromIterable(content.getChunks()).doOnNext(data -> { // response data
                request.setLastActivity(System.currentTimeMillis());
            }));
        }

        // content not modified
        request.setResponseStatus(HttpResponseStatus.NOT_MODIFIED);
        HttpHeaders headers = new DefaultHttpHeaders();
        headers.set(HttpHeaderNames.LAST_MODIFIED, HttpUtils.formatDateHeader(new Date(content.getLastModified())));
        headers.set(HttpHeaderNames.EXPIRES, HttpUtils.formatDateHeader(new Date(content.getExpiresTs())));
        headers.add("X-Cached", "yes; ts=" + content.getCreationTs());
        request.setResponseHeaders(headers);
        return request.send();
    }

    public ConnectionsManager getConnectionsManager() {
        return connectionsManager;
    }
}
