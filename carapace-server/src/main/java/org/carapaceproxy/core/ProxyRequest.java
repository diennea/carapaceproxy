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
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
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
    /**
     * An absolute-form request target: a scheme (RFC 3986, section 3.1), an optional userinfo, a non-empty host (RFC 9110, section 4.2.1);
     * the group is the path and the query. The userinfo is possessive, so that {@code http://user@:80/} cannot read {@code user@} as the host;
     * DOTALL keeps any character in the path, as {@code .} would otherwise stop at a Latin-1 line terminator such as {@code \u0085}.
     */
    private static final Pattern ABSOLUTE_FORM = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://(?:[^/?#]*@)?+[^:/?#][^/?#]*((?:[/?].*)?)$", Pattern.DOTALL);
    private static final HexFormat UPPERCASE_HEX = HexFormat.of().withUpperCase();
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
    private String uri;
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
            // Match on the same path that is forwarded to the backend
            // (see getUri()). Using the raw request.uri() here would let an
            // absolute-form request target (scheme://authority/path) bypass a
            // path-anchored route/ACL: the matcher would see "http://host/path"
            // while the backend receives just "/path".
            case PROPERTY_URI -> getUri();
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
     * Get the path and the query of the request target, as the client sent them, except for brackets, which are percent-encoded:
     * the backend comes from the mapper, never from the target.
     *
     * @return the path and query, always starting with {@code /}
     */
    public String getUri() {
        if (uri == null) {
            // brackets are not allowed raw in a request target and some backends refuse them
            uri = pathAndQuery(request.uri()).replace("[", "%5B").replace("]", "%5D");
        }
        return uri;
    }

    /**
     * Tell whether the request target is in a form that can be forwarded: origin form ({@code /path}) or absolute form ({@code scheme://authority/path}).
     * Over HTTP/2 only the origin form is supported, as {@code :path} cannot carry anything else.
     *
     * @return false for any other form, such as {@code *} or a bare authority
     */
    boolean hasSupportedTargetForm() {
        final String target = request.uri();
        return target.startsWith("/") || (getHttpProtocol().majorVersion() < 2 && ABSOLUTE_FORM.matcher(target).matches());
    }

    boolean hasMalformedPath() {
        // only the percent-encoding of the query is left to the backend
        final String pathAndQuery = getUri();
        final int pathEnd = queryStart(pathAndQuery);
        for (int i = 0; i < pathEnd; i++) {
            final char c = pathAndQuery.charAt(i);
            if (isControlCharacter(c)) {
                return true;
            }
            if (c == '%' && (i + 2 >= pathEnd || !HexFormat.isHexDigit(pathAndQuery.charAt(i + 1)) || !HexFormat.isHexDigit(pathAndQuery.charAt(i + 2)))) {
                return true;
            }
        }
        return false;
    }

    boolean hasControlCharacterInQuery() {
        final String pathAndQuery = getUri();
        for (int i = queryStart(pathAndQuery); i < pathAndQuery.length(); i++) {
            if (isControlCharacter(pathAndQuery.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isControlCharacter(final char c) {
        // C1 controls (0x80-0x9F) are let through: the request line is decoded one byte per char,
        // so they are the continuation bytes of UTF-8 characters, such as the 0x85 that ends U+0105
        return c < ' ' || c == 0x7F;
    }

    String loggableTarget() {
        // the query and the userinfo stay out of the log, as they may carry secrets such as tokens or passwords
        final String target = request.uri();
        final int queryStart = queryStart(target);
        String shown = queryStart == target.length() ? target : target.substring(0, queryStart) + "?...";
        if (!shown.startsWith("/")) {
            final int schemeEnd = shown.indexOf("://");
            final int authorityStart = schemeEnd < 0 ? 0 : schemeEnd + 3;
            final int pathStart = shown.indexOf('/', authorityStart);
            final int userinfoEnd = shown.lastIndexOf('@', pathStart < 0 ? shown.length() : pathStart);
            if (userinfoEnd >= authorityStart) {
                shown = shown.substring(0, authorityStart) + "...@" + shown.substring(userinfoEnd + 1);
            }
        }
        return escapeControlCharacters(shown);
    }

    static String escapeControlCharacters(final String text) {
        // control characters written raw could garble or forge log lines
        final StringBuilder escaped = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (Character.isISOControl(c)) {
                UPPERCASE_HEX.toHexDigits(escaped.append("\\x"), (byte) c);
            } else {
                escaped.append(c);
            }
        }
        return escaped.toString();
    }

    private static int queryStart(final String target) {
        final int queryStart = target.indexOf('?');
        return queryStart < 0 ? target.length() : queryStart;
    }

    private static String pathAndQuery(final String target) {
        if (target.startsWith("/")) {
            return target;
        }
        final Matcher absoluteForm = ABSOLUTE_FORM.matcher(target);
        final String group = absoluteForm.matches() ? absoluteForm.group(1) : "";
        return group.startsWith("/") ? group : "/" + group;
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
        queryString = parseQueryString(getUri());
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
