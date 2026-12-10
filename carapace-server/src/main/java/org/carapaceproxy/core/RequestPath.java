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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;

/**
 * The path of a request target as a backend reads it, for the route matcher.
 * The request is still forwarded, cached and logged as received.
 */
final class RequestPath {

    private static final HexFormat UPPERCASE_HEX = HexFormat.of().withUpperCase();

    /**
     * Static helpers only.
     */
    private RequestPath() {
    }

    /**
     * Read the path of a request target as a servlet container does, keeping the query as received:
     * drop the parameters of each segment ({@code ;...}), decode each segment once as UTF-8, skip empty
     * and {@code .} segments and let {@code ..} remove the previous one, never above the root.
     * Invalid percent triplets, the encodings refused by {@link #isAmbiguousForRoutes(String)} and the
     * characters listed in {@link #staysEncoded(char)} stay encoded.
     *
     * @param pathAndQuery a request target in origin form
     * @return the normalized path, followed by the query if any
     */
    static String forMatching(final String pathAndQuery) {
        final int pathEnd = pathEnd(pathAndQuery);
        if (isPlain(pathAndQuery, pathEnd)) {
            return pathAndQuery;
        }
        final String path = pathAndQuery.substring(0, pathEnd);
        // splitting before decoding is safe, as an encoded slash is never decoded
        final String[] rawSegments = path.split("/", -1);
        final Deque<String> segments = new ArrayDeque<>();
        boolean trailingSlash = false;
        for (int i = 1; i < rawSegments.length; i++) {
            final int parameters = rawSegments[i].indexOf(';');
            final String segment = decode(parameters < 0 ? rawSegments[i] : rawSegments[i].substring(0, parameters));
            switch (segment) {
                case "", "." -> trailingSlash = true;
                case ".." -> {
                    segments.pollLast();
                    trailingSlash = true;
                }
                default -> {
                    segments.addLast(segment);
                    trailingSlash = false;
                }
            }
        }
        final String normalized = "/" + String.join("/", segments);
        return (trailingSlash && !segments.isEmpty() ? normalized + "/" : normalized) + pathAndQuery.substring(pathEnd);
    }

    /**
     * Tell whether the path of a request target encodes a slash, a backslash or a NUL byte,
     * or has a raw backslash, {@code #} or control character.
     * Backends read these differently, some stop the path there, so a route cannot see the path as every backend does.
     *
     * @param pathAndQuery a request target in origin form
     * @return true if the path, not the query, contains {@code %2F}, {@code %5C} or {@code %00} in any case,
     *         a backslash, a {@code #} or a control character
     */
    static boolean isAmbiguousForRoutes(final String pathAndQuery) {
        final int end = pathEnd(pathAndQuery);
        for (int i = 0; i < end; i++) {
            final char c = pathAndQuery.charAt(i);
            if (c == '\\' || c == '#' || isControl(c) || c == '%' && i + 2 < end && isSeparatorOrNul(hex(pathAndQuery, i + 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Find where the path of a request target ends.
     *
     * @param pathAndQuery a request target in origin form
     * @return the index of the first {@code ?}, or the length of the target if it has no query
     */
    private static int pathEnd(final String pathAndQuery) {
        final int queryStart = pathAndQuery.indexOf('?');
        return queryStart < 0 ? pathAndQuery.length() : queryStart;
    }

    /**
     * Tell whether a path is already in the form {@link #forMatching(String)} returns.
     *
     * @param pathAndQuery a request target in origin form
     * @param end          the index where its path ends
     * @return true if the path is printable ASCII and has no percent triplet, parameter, {@code #}, dot segment
     *         or empty segment except a trailing one
     */
    private static boolean isPlain(final String pathAndQuery, final int end) {
        for (int i = 0; i < end; i++) {
            final char c = pathAndQuery.charAt(i);
            if (c == '%' || c == ';' || c == '#' || c > 0x7F || isControl(c)) {
                return false;
            }
            if (c == '/' && i + 1 < end && (pathAndQuery.charAt(i + 1) == '/' || isDotSegment(pathAndQuery, i + 1, end))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tell whether a segment is {@code .} or {@code ..}; a name that only starts with a dot, such as {@code .well-known}, is not.
     *
     * @param pathAndQuery a request target in origin form
     * @param start        the index where the segment starts
     * @param end          the index where the path ends
     * @return true for a dot segment
     */
    private static boolean isDotSegment(final String pathAndQuery, final int start, final int end) {
        int i = start;
        while (i < end && i < start + 2 && pathAndQuery.charAt(i) == '.') {
            i++;
        }
        return i > start && (i == end || pathAndQuery.charAt(i) == '/');
    }

    /**
     * Tell whether a decoded octet is a separator or a terminator for some backend.
     *
     * @param octet the decoded octet, or -1
     * @return true for a slash, a backslash or a NUL byte
     */
    private static boolean isSeparatorOrNul(final int octet) {
        return octet == '/' || octet == '\\' || octet == 0;
    }

    /**
     * Tell whether a raw character is an ASCII control character.
     *
     * @param c the character
     * @return true for 0x00 to 0x1F and for 0x7F
     */
    private static boolean isControl(final char c) {
        return c < 0x20 || c == 0x7F;
    }

    /**
     * Tell whether a decoded character has to stay encoded for the route matcher.
     *
     * @param c the decoded character
     * @return true for {@code ?} and {@code #}, which would look like the start of the query or of a fragment,
     *         and for the line terminators, which the {@code .} of a route regex does not match
     */
    private static boolean staysEncoded(final char c) {
        return c == '?' || c == '#' || c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029';
    }

    /**
     * Percent-decode a path segment and read it as UTF-8, together with its raw non-ASCII bytes.
     *
     * @param segment the raw segment, without parameters
     * @return the decoded segment; malformed UTF-8 becomes U+FFFD
     */
    private static String decode(final String segment) {
        final ByteArrayOutputStream octets = new ByteArrayOutputStream(segment.length());
        int i = 0;
        while (i < segment.length()) {
            final char c = segment.charAt(i);
            final int octet = c == '%' && i + 2 < segment.length() ? hex(segment, i + 1) : -1;
            if (octet >= 0 && !isSeparatorOrNul(octet)) {
                octets.write(octet);
                i += 3;
            } else if (c <= 0xFF) {
                // Netty hands raw request-line bytes over as ISO-8859-1 characters
                octets.write(c);
                i++;
            } else {
                octets.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
                i++;
            }
        }
        return encode(octets.toString(StandardCharsets.UTF_8));
    }

    /**
     * Percent-encode the characters of a decoded segment that have to stay encoded.
     *
     * @param decoded the decoded segment
     * @return the segment with those characters as uppercase percent triplets of their UTF-8 bytes
     */
    private static String encode(final String decoded) {
        final StringBuilder encoded = new StringBuilder(decoded.length());
        for (int i = 0; i < decoded.length(); i++) {
            final char c = decoded.charAt(i);
            if (!staysEncoded(c)) {
                encoded.append(c);
                continue;
            }
            for (final byte octet : String.valueOf(c).getBytes(StandardCharsets.UTF_8)) {
                encoded.append('%').append(UPPERCASE_HEX.toHexDigits(octet));
            }
        }
        return encoded.toString();
    }

    /**
     * Read two ASCII hex digits.
     *
     * @param text  the text to read
     * @param start the index of the first digit
     * @return the octet, or -1 if either character is not an ASCII hex digit
     */
    private static int hex(final String text, final int start) {
        final int high = hexDigit(text.charAt(start));
        final int low = hexDigit(text.charAt(start + 1));
        return high < 0 || low < 0 ? -1 : high << 4 | low;
    }

    /**
     * Read one ASCII hex digit.
     *
     * @param c the character to read
     * @return its value, or -1 if it is not an ASCII hex digit
     */
    private static int hexDigit(final char c) {
        return HexFormat.isHexDigit(c) ? HexFormat.fromHexDigit(c) : -1;
    }
}
