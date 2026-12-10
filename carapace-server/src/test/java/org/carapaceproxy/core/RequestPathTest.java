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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/**
 * The path of a request target as the route matcher sees it.
 */
public class RequestPathTest {

    @Test
    public void decodesThePath() {
        assertEquals("/admin", RequestPath.forMatching("/%61dmin"));
        assertEquals("/admin", RequestPath.forMatching("/%61%64%6D%69%6E"));
        assertEquals("/a b", RequestPath.forMatching("/a%20b"));
        assertEquals("/a+b", RequestPath.forMatching("/a+b"));
        assertEquals("/\u00E8", RequestPath.forMatching("/%C3%A8"));
        // decoded once, as a backend does
        assertEquals("/%61dmin", RequestPath.forMatching("/%2561dmin"));
        // the brackets that UriCleanerHandler encodes
        assertEquals("/a[0]", RequestPath.forMatching("/a%5B0%5D"));
    }

    @Test
    public void keepsWhatCannotBeDecoded() {
        assertEquals("/%zzadmin", RequestPath.forMatching("/%zzadmin"));
        assertEquals("/a%", RequestPath.forMatching("/a%"));
        assertEquals("/a%6", RequestPath.forMatching("/a%6"));
        assertEquals("/a\uFFFD", RequestPath.forMatching("/a%FF"));
        assertEquals("/%\uFF11\uFF12", RequestPath.forMatching("/%\uFF11\uFF12"));
        // separators stay encoded: these requests are refused before the mapper
        assertEquals("/a%2Fb", RequestPath.forMatching("/a%2Fb"));
        assertEquals("/a%5cb", RequestPath.forMatching("/a%5cb"));
        assertEquals("/a%00", RequestPath.forMatching("/a%00"));
    }

    @Test
    public void keepsLineTerminatorsAndQueryDelimitersEncoded() {
        // a route regex does not match a line terminator with "."
        assertEquals("/admin%0A", RequestPath.forMatching("/admin%0A"));
        assertEquals("/admin/%0D", RequestPath.forMatching("/admin/%0d"));
        assertEquals("/a%C2%85", RequestPath.forMatching("/a%C2%85"));
        assertEquals("/a%E2%80%A8", RequestPath.forMatching("/a%E2%80%A8"));
        assertEquals("/a%E2%80%A9", RequestPath.forMatching("/a%e2%80%a9"));
        // a decoded "?" or "#" would look like the start of the query or of a fragment
        assertEquals("/admin%3Fdebug=1?x=1", RequestPath.forMatching("/admin%3Fdebug=1?x=1"));
        assertEquals("/%3F", RequestPath.forMatching("/%3f"));
        assertEquals("/a%23b", RequestPath.forMatching("/a%23b"));
        assertEquals("/a%23b", RequestPath.forMatching("/a#b"));
        assertEquals("/a%23b", RequestPath.forMatching("/a#b;x"));
    }

    @Test
    public void readsRawBytesAsUtf8() {
        // Netty hands raw request-line bytes over as ISO-8859-1 characters
        assertEquals("/caf\u00E9", RequestPath.forMatching("/caf\u00C3\u00A9"));
        assertEquals(RequestPath.forMatching("/caf%C3%A9"), RequestPath.forMatching("/caf\u00C3\u00A9"));
        assertEquals("/a%E2%80%A8", RequestPath.forMatching("/a\u00E2\u0080\u00A8"));
    }

    @Test
    public void resolvesDotSegments() {
        assertEquals("/admin", RequestPath.forMatching("/x/../admin"));
        assertEquals("/x/admin", RequestPath.forMatching("/x/./admin"));
        assertEquals("/admin", RequestPath.forMatching("/./admin"));
        assertEquals("/admin", RequestPath.forMatching("/../admin"));
        assertEquals("/admin", RequestPath.forMatching("/x/y/../../admin"));
        assertEquals("/", RequestPath.forMatching("/.."));
        assertEquals("/", RequestPath.forMatching("/x/.."));
        assertEquals("/admin/", RequestPath.forMatching("/admin/."));
        assertEquals("/x/", RequestPath.forMatching("/x/y/.."));
        // encoded dots are resolved too
        assertEquals("/admin", RequestPath.forMatching("/x/%2e%2e/admin"));
        assertEquals("/admin", RequestPath.forMatching("/x/.%2E/admin"));
        assertEquals("/admin", RequestPath.forMatching("/%2e/admin"));
        // dots inside a segment are not dot segments
        assertEquals("/a..b/c", RequestPath.forMatching("/a..b/c"));
        assertEquals("/x/.../admin", RequestPath.forMatching("/x/.../admin"));
        assertEquals("/.well-known/a", RequestPath.forMatching("/.well-known/a"));
        assertEquals("/..a/b", RequestPath.forMatching("/..a/b"));
    }

    @Test
    public void dropsPathParametersAndRepeatedSlashes() {
        assertEquals("/admin", RequestPath.forMatching("/x/..;/admin"));
        assertEquals("/admin", RequestPath.forMatching("/x/..;a=b/admin"));
        assertEquals("/admin", RequestPath.forMatching("/admin;x"));
        assertEquals("/admin", RequestPath.forMatching("/;x/admin"));
        assertEquals("/a/b", RequestPath.forMatching("/a;jsessionid=1/b;c=d"));
        // an encoded semicolon is not a parameter
        assertEquals("/a;b", RequestPath.forMatching("/a%3Bb"));
        assertEquals("/admin", RequestPath.forMatching("//admin"));
        assertEquals("/admin/", RequestPath.forMatching("/admin///"));
        assertEquals("/admin", RequestPath.forMatching("/x//../admin"));
        assertEquals("/a?x=;y//z", RequestPath.forMatching("/a?x=;y//z"));
    }

    @Test
    public void keepsTheQuery() {
        assertEquals("/a?x=%61", RequestPath.forMatching("/a?x=%61"));
        assertEquals("/admin?x=/../y", RequestPath.forMatching("/x/../admin?x=/../y"));
        assertEquals("/a?", RequestPath.forMatching("/a?"));
        assertEquals("/a?x=%2F", RequestPath.forMatching("/%61?x=%2F"));
    }

    @Test
    public void findsAmbiguousEncodings() {
        assertTrue(RequestPath.isAmbiguousForRoutes("/x/..%2fadmin"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a%2Fb"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a%5Cb"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a%5cb"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a%00"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/a/b"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/%61dmin"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/a%252Fb"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/a%2"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a\\b"));
        // some backends stop the path at these characters, before any dot segment
        assertTrue(RequestPath.isAmbiguousForRoutes("/a#b"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/admin#/../../public"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a\u0000b"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a\tb"));
        assertTrue(RequestPath.isAmbiguousForRoutes("/a\u007Fb"));
        // only the path counts
        assertFalse(RequestPath.isAmbiguousForRoutes("/a?x=%2F%5C%00"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/a?x=\\"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/a?x=#"));
        assertFalse(RequestPath.isAmbiguousForRoutes("/a?x=\t"));
    }
}
