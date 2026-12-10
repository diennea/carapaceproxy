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

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpScheme;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.AsciiString;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Setter;
import lombok.ToString;
import org.carapaceproxy.server.filters.UrlEncodedQueryString;
import org.carapaceproxy.server.mapper.MapResult;
import org.carapaceproxy.server.mapper.requestmatcher.MatchingContext;
import org.carapaceproxy.utils.StringUtils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.netty.ByteBufFlux;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

/**
 * A proxy request
 *
 * @author paolo.venturi
 */
@Data
public class ProxyRequest implements MatchingContext {

    // All properties name have been converted to lowercase during parsing
    public static final String PROPERTY_URI = "request.uri";
    public static final String PROPERTY_METHOD = "request.method";
    public static final String PROPERTY_CONTENT_TYPE = "request.content-type";
    public static final String PROPERTY_HEADERS = "request.headers.";
    public static final String PROPERTY_LISTENER_HOST_PORT = "listener.hostport";
    public static final String PROPERTY_LISTENER_IPADDRESS = "listener.ipaddress";
    private static final Pattern NETTY_HTTP_1_VERSION_PATTERN = Pattern.compile("(\\S+)/(\\d+)\\.(\\d+)");
    private static final int HEADERS_SUBSTRING_INDEX = PROPERTY_HEADERS.length();
    private static final AtomicLong REQUESTS_ID_GENERATOR = new AtomicLong();
    private static final Logger LOG = LoggerFactory.getLogger(ProxyRequest.class);

    private final long id = REQUESTS_ID_GENERATOR.incrementAndGet();
    private final HttpServerRequest request;
    private final HttpServerResponse response;
    private final EndpointKey listener;
    private final HttpVersion httpProtocol;
    private final String sslProtocol;
    private final String cipherSuite;
    private MapResult action;
    private String userId;
    private String sessionId;
    private long startTs;
    private long backendStartTs = 0;
    private volatile long lastActivity;
    // read-only: matchingUri is derived from it
    @Setter(AccessLevel.NONE)
    private String uri;
    // request.uri is read once per route: compute it once per request
    @Setter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private String matchingUri;
    private UrlEncodedQueryString queryString;
    private boolean servedFromCache;

    public ProxyRequest(
            final HttpServerRequest request, final HttpServerResponse response, final EndpointKey listener
    ) {
        this.request = request;
        this.response = response;
        this.listener = listener;
        final var protocol = request.protocol();
        if (NETTY_HTTP_1_VERSION_PATTERN.matcher(protocol).matches()) {
            this.httpProtocol = HttpVersion.valueOf(protocol);
        } else if (!protocol.contains(".")) {
            this.httpProtocol = HttpVersion.valueOf(protocol + ".0");
        } else {
            throw new IllegalArgumentException("Unsupported request protocol: " + protocol);
        }
        final SslHandler handler = getSslHandler();
        if (handler != null) {
            this.sslProtocol = handler.engine().getSession().getProtocol();
            this.cipherSuite = handler.engine().getSession().getCipherSuite();
        } else {
            this.sslProtocol = null;
            this.cipherSuite = null;
        }
    }

    public static UrlEncodedQueryString parseQueryString(final String uri) {
        int pos = uri.indexOf('?');
        return pos < 0 || pos == uri.length() - 1
                ? UrlEncodedQueryString.create()
                : UrlEncodedQueryString.parse(uri.substring(pos + 1));
    }

    private SslHandler getSslHandler() {
        final AtomicReference<SslHandler> sslHandlerRef = new AtomicReference<>();
        request.withConnection(conn -> sslHandlerRef.set(getSslHandler(conn.channel())));
        return sslHandlerRef.get();
    }

    private static SslHandler getSslHandler(final Channel channel) {
        if (channel == null) {
            return null;
        }
        final SslHandler sslHandler = channel.pipeline().get(SslHandler.class);
        if (sslHandler == null) {
            /*
             * Parent traversal is needed because in some Netty setups (i.e., for HTTP/2)
             * the SSL/TLS handler may be attached higher in the pipeline hierarchy.
             */
            return getSslHandler(channel.parent());
        }
        return sslHandler;
    }

    @Override
    public String getProperty(String name) {
        if (name.startsWith(PROPERTY_HEADERS)) {
            // In case of multiple headers with the same name, the first one is returned.
            return request.requestHeaders().get(name.substring(HEADERS_SUBSTRING_INDEX), "");
        }
        return switch (name) {
            // The path as the backend reads it: decoded, without dot segments, and without the
            // scheme and authority of an absolute-form target. The request is forwarded as received.
            case PROPERTY_URI -> getMatchingUri();
            case PROPERTY_METHOD -> request.method().name();
            case PROPERTY_CONTENT_TYPE -> request.requestHeaders().get(HttpHeaderNames.CONTENT_TYPE, "");
            case PROPERTY_LISTENER_IPADDRESS -> getLocalAddress().getAddress().getHostAddress();
            case PROPERTY_LISTENER_HOST_PORT -> listener.host() + ":" + listener.port();
            default -> throw new IllegalArgumentException("Property name " + name + " does not exists.");
        };
    }

    @Override
    public boolean isSecure() {
        return HttpScheme.HTTPS.name().contentEqualsIgnoreCase(request.scheme());
    }

    public InetSocketAddress getLocalAddress() {
        return Objects.requireNonNull(request.hostAddress());
    }

    public InetSocketAddress getRemoteAddress() {
        return Objects.requireNonNull(request.remoteAddress());
    }

    /**
     * @return the uri path (starting from /) + query params
     */
    public String getUri() {
        if (uri == null) {
            uri = pathAndQuery(request.uri());
        }
        return uri;
    }

    /**
     * The request target as a servlet container reads it, which is what routes match as {@code request.uri}:
     * the path without parameters, repeated slashes and dot segments, decoded once, followed by the query as received.
     * The request is still forwarded, cached and logged as {@link #getUri()}.
     *
     * @return the normalized path and query, always starting with {@code /}
     */
    public String getMatchingUri() {
        if (matchingUri == null) {
            matchingUri = RequestPath.forMatching(getUri());
        }
        return matchingUri;
    }

    /**
     * Tell whether the request target is in origin form ({@code /path}) or in absolute form ({@code scheme://authority/path}).
     *
     * @return false for any other form, such as {@code *} or a bare authority
     */
    public boolean isOriginOrAbsoluteForm() {
        final String target = request.uri();
        return target.startsWith("/") || authorityStart(target) > 0;
    }

    /**
     * Keep only the path and the query of a request target: the backend comes from the mapper, never from the target.
     *
     * @param target the raw request target
     * @return the path and query, always starting with {@code /}
     */
    private static String pathAndQuery(final String target) {
        if (target.startsWith("/")) {
            return target;
        }
        final int pathStart = indexOfPathOrQuery(target, authorityStart(target));
        if (pathStart < 0) {
            return "/";
        }
        return target.charAt(pathStart) == '?' ? "/" + target.substring(pathStart) : target.substring(pathStart);
    }

    /**
     * Find where the authority of an absolute-form request target starts.
     *
     * @param target the raw request target
     * @return the index after {@code scheme://}, or 0 if the target has no valid scheme or an empty host
     */
    private static int authorityStart(final String target) {
        final int schemeEnd = target.indexOf("://");
        if (schemeEnd <= 0 || !isScheme(target, schemeEnd)) {
            return 0;
        }
        final int start = schemeEnd + 3;
        final int pathStart = indexOfPathOrQuery(target, start);
        final int end = pathStart < 0 ? target.length() : pathStart;
        // an empty host is invalid (RFC 9110, section 4.2.1); the host follows the userinfo and precedes the port
        final int hostStart = Math.max(start, target.lastIndexOf('@', end - 1) + 1);
        return hostStart < end && target.charAt(hostStart) != ':' ? start : 0;
    }

    /**
     * Tell whether a request target starts with a scheme (RFC 3986, section 3.1).
     *
     * @param target the raw request target
     * @param end    the index where the scheme would end
     * @return true if the characters before {@code end} are a letter followed by letters, digits, {@code +}, {@code -} or {@code .}
     */
    private static boolean isScheme(final String target, final int end) {
        for (int i = 0; i < end; i++) {
            final char c = target.charAt(i);
            final boolean letter = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
            final boolean digitOrSign = c >= '0' && c <= '9' || c == '+' || c == '-' || c == '.';
            if (!letter && (i == 0 || !digitOrSign)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Find where the path or the query of a request target starts.
     *
     * @param uri  the request target
     * @param from the index to search from
     * @return the index of the first {@code /} or {@code ?}, or -1 if there is none
     */
    private static int indexOfPathOrQuery(final String uri, final int from) {
        for (int i = from; i < uri.length(); i++) {
            if (uri.charAt(i) == '/' || uri.charAt(i) == '?') {
                return i;
            }
        }
        return -1;
    }

    public String getScheme() {
        return request.scheme();
    }

    /**
     * Get the currently defined hostname, including port if provided.
     * It leverages {@code :authority} pseudo-header over HTTP/2 and {@code HOST} header over HTTP/1.1 and older.
     * <br>
     * It doesn't use {@link HttpServerRequest#hostName()},
     * nor it considers {@code X-Forwarded-Host}/{@code Forwarded} headers.
     *
     * @return the hostname and possibly the port of the request;
     * it may be null over HTTP/1.1 if no {@code HOST} header is provided
     */
    public String getRequestHostname() {
        final String virtualHostName = request.hostName();
        final HttpHeaders httpHeaders = request.requestHeaders();
        // The Host request header specifies the host and port number of the server to which the request is being sent.
        // If no port is included, the default port for the service requested is implied
        // Host: <host>:<port>
        final String headerHostName = httpHeaders.get(HttpHeaderNames.HOST);
        final String protocol = request.protocol().toUpperCase();
        if (StringUtils.isBlank(headerHostName)) {
            if (HttpVersion.valueOf(protocol).majorVersion() == 2) {
                // RFC 3986 section 3.2 states that :authority may include port if provided, just like HTTP/1.1 HOST header
                // authority = [ userinfo "@" ] host [ ":" port ]
                final AsciiString authorityHeaderName = Http2Headers.PseudoHeaderName.AUTHORITY.value();
                final String authority = httpHeaders.get(authorityHeaderName);
                if (!StringUtils.isBlank(authority)) {
                    // Reactor Netty usually strips pseudo-headers from the request, filling "traditional" ones...
                    LOG.warn("Unexpected fallback to authority header; available headers are {}", httpHeaders);
                    return authority;
                }
            }
            LOG.warn(
                    "Received request over protocol {}, but {} header was not set (using null). Netty recognized host {}. Available headers are {}.",
                    protocol,
                    HttpHeaderNames.HOST,
                    virtualHostName,
                    httpHeaders
            );
            return null;
        }
        return headerHostName;
    }

    public UrlEncodedQueryString getQueryString() {
        if (queryString != null) {
            return queryString;
        }
        queryString = parseQueryString(request.uri());
        return queryString;
    }

    public HttpHeaders getRequestHeaders() {
        return request.requestHeaders();
    }

    public HttpHeaders getResponseHeaders() {
        return response.responseHeaders();
    }

    public void setResponseHeaders(HttpHeaders headers) {
        response.headers(headers);
    }

    public HttpMethod getMethod() {
        return request.method();
    }

    public ByteBufFlux getRequestData() {
        return request.receive().retain();
    }

    public Publisher<Void> send() {
        return response.send();
    }

    public Publisher<Void> sendResponseData(Publisher<? extends ByteBuf> data) {
        return response.send(data);
    }

    public void setResponseStatus(HttpResponseStatus status) {
        response.status(status);
    }

    public boolean isKeepAlive() {
        return request.isKeepAlive();
    }

}
